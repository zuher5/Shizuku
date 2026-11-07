package moe.shizuku.manager.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import moe.shizuku.manager.MainActivity
import moe.shizuku.manager.R
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.ktx.logi
import moe.shizuku.manager.ktx.logw
import moe.shizuku.manager.utils.SettingsPage
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.worker.WatchdogHeartbeatWorker

/**
 * Foreground service that watches the Shizuku server.
 *
 * It reacts to a crashed server and, in addition, polls the Binder health so
 * a hung (zombie) server is detected even when the binder never dies.
 */
class WatchdogService : Service() {

    private val serviceJob = SupervisorJob()
    // IO dispatcher: not frozen by the VM during doze the way Default can be.
    private val serviceScope = CoroutineScope(Dispatchers.IO + serviceJob)
    private var healthCheckJob: Job? = null

    private val healthCheckIntervalMs = 30_000L

    private val stateListener: (ShizukuStateMachine.State) -> Unit = { state ->
        if (state == ShizukuStateMachine.State.CRASHED) {
            logw("WatchdogService: observed CRASHED state")
            showCrashNotification()
            serviceScope.launch {
                handleCrashState()
            }
        }
    }

    /**
     * Dynamic awake receiver.  ACTION_SCREEN_ON cannot be received via manifest
     * on Android 8+, so while this service is running we listen for screen on
     * and doze exit directly.
     */
    private val awakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                Intent.ACTION_SCREEN_ON -> {
                    WatchdogManager.onDeviceAwake(context.applicationContext, "screen on (dynamic)")
                }
                "android.os.action.DEVICE_IDLE_MODE_CHANGED" -> {
                    val pm = context.getSystemService(PowerManager::class.java)
                    if (pm?.isDeviceIdleMode == false) {
                        WatchdogManager.onDeviceAwake(context.applicationContext, "exited doze (dynamic)")
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        isRunning.set(true)
        WatchdogManager.init(applicationContext)
        ShizukuStateMachine.addListener(stateListener)

        val awakeFilter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction("android.os.action.DEVICE_IDLE_MODE_CHANGED")
        }
        val receiverFlags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.RECEIVER_EXPORTED
        } else {
            ContextCompat.RECEIVER_NOT_EXPORTED
        }
        try {
            ContextCompat.registerReceiver(this, awakeReceiver, awakeFilter, receiverFlags)
        } catch (e: Exception) {
            logw("WatchdogService: failed to register dynamic awake receiver: ${e.message}")
        }

        // Enroll the periodic safety net.  WorkManager survives OEM process
        // killers more reliably than a foreground service alone.
        WatchdogHeartbeatWorker.enqueue(applicationContext)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_SERVICE) {
            logi("WatchdogService: stop requested by user action")
            // Only the watchdog is turned off; the server keeps running and a
            // later manual start is not affected.
            ShizukuSettings.setWatchdog(applicationContext, false)
            stopSelf()
            return START_NOT_STICKY
        }

        if (!WatchdogManager.shouldRunService()) {
            stopSelf()
            return START_NOT_STICKY
        }

        isRunning.set(true)
        startAsForeground()
        startHealthCheckLoop()

        return START_STICKY
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(awakeReceiver) }
        ShizukuStateMachine.removeListener(stateListener)
        stopHealthCheckLoop()
        serviceJob.cancel()
        isRunning.set(false)
        // Cancel the heartbeat only when the watchdog is intentionally stopped
        // (disabled or user-requested).  If the OS killed us and START_STICKY
        // did not fire in time, the heartbeat is what brings us back.
        if (!WatchdogManager.shouldRunService()) {
            WatchdogHeartbeatWorker.cancel(applicationContext)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private suspend fun handleCrashState() {
        if (!WatchdogManager.shouldRunService()) {
            logd("WatchdogService: watchdog disabled, skipping crash restart")
            return
        }
        if (WatchdogManager.isExpectingDeathActive()) {
            logd("WatchdogService: death expected, skipping crash restart")
            return
        }
        if (WatchdogManager.isUserStopRequested()) {
            logi("WatchdogService: stop was user-initiated, skipping crash restart")
            return
        }
        if (ShizukuSettings.getLastLaunchMode() == ShizukuSettings.LaunchMethod.UNKNOWN) {
            logd("WatchdogService: server never started (UNKNOWN mode), skipping crash restart")
            return
        }

        // The same path as the binder-dead listener, so the grace period for
        // the native supervisor applies and only one restart is issued.
        withContext(Dispatchers.IO) {
            WatchdogManager.onServiceDied(applicationContext)
        }
    }

    private fun startHealthCheckLoop() {
        healthCheckJob?.cancel()
        if (!WatchdogManager.isEnabled()) return

        healthCheckJob = serviceScope.launch {
            var consecutiveFailures = 0
            logi("Watchdog: health check loop started")
            while (isActive) {
                delay(healthCheckIntervalMs)
                if (!WatchdogManager.isEnabled()) break

                if (WatchdogManager.isRestartInProgress()) {
                    logd("Watchdog: restart in progress, skipping periodic health check")
                    continue
                }

                if (WatchdogManager.isExpectingDeathActive() || WatchdogManager.isStarterActive) {
                    logd("Watchdog: death expected or starter active, skipping periodic health check")
                    consecutiveFailures = 0
                    continue
                }

                val result = WatchdogManager.checkHealth()
                if (result.healthy) {
                    if (consecutiveFailures > 0) {
                        logi("Watchdog: health check passed (${result.reason})")
                    }
                    consecutiveFailures = 0
                } else {
                    consecutiveFailures++
                    logw("Watchdog: health check failed [$consecutiveFailures/$FAILURES_TO_RESTART]: ${result.reason}")
                    if (consecutiveFailures >= FAILURES_TO_RESTART) {
                        consecutiveFailures = 0
                        handleUnhealthy(result)
                        if (!isActive) break
                    }
                }
            }
            logi("Watchdog: health check loop stopped")
        }
    }

    private suspend fun handleUnhealthy(result: WatchdogPolicy.HealthResult) {
        if (!WatchdogManager.shouldRunService()) return
        if (WatchdogManager.isExpectingDeathActive()) return
        if (WatchdogManager.isUserStopRequested()) return
        if (ShizukuSettings.getLastLaunchMode() == ShizukuSettings.LaunchMethod.UNKNOWN) return

        withContext(Dispatchers.IO) {
            if (result.binderAlive) {
                // Unhealthy but the binder proxy still answers: a zombie server.
                // Stop it cleanly first, so the restart does not race a hung
                // process that is still holding the port.
                logw("Watchdog: zombie binder detected (${result.reason}), stopping the server first")
                WatchdogManager.requestStopServer(applicationContext, userInitiated = false)
                ShizukuStateMachine.awaitStopped(3_000L)
            } else {
                logw("Watchdog: binder dead (${result.reason}), attempting restart")
            }
            WatchdogManager.attemptRestart(applicationContext)
        }
    }

    private fun stopHealthCheckLoop() {
        healthCheckJob?.cancel()
        healthCheckJob = null
    }

    private fun showCrashNotification() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CRASH_CHANNEL_ID,
            "Crash Reports",
            NotificationManager.IMPORTANCE_DEFAULT
        )
        nm.createNotificationChannel(channel)

        val learnMoreIntent = Intent(Intent.ACTION_VIEW).apply {
            data = Uri.parse("https://github.com/thedjchi/Shizuku/wiki#shizuku-keeps-stopping-randomly")
        }
        val learnMorePendingIntent = PendingIntent.getActivity(
            this, 0, learnMoreIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val disableIntent = SettingsPage.Notifications.NotificationChannel.buildIntent(applicationContext)
        val disablePendingIntent = PendingIntent.getActivity(
            this, 0, disableIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val notification = NotificationCompat.Builder(this, CRASH_CHANNEL_ID)
            .setContentTitle(getString(R.string.watchdog_shizuku_crashed_title))
            .setContentText(getString(R.string.watchdog_shizuku_crashed_text))
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentIntent(learnMorePendingIntent)
            .setAutoCancel(true)
            .addAction(0, getString(R.string.watchdog_shizuku_crashed_action_turn_off_alerts), disablePendingIntent)
            .build()

        nm.notify(NOTIFICATION_ID_CRASH, notification)
    }

    private fun startAsForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                startForeground(
                    NOTIFICATION_ID_WATCHDOG,
                    buildNotification(),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                )
            } else {
                startForeground(
                    NOTIFICATION_ID_WATCHDOG,
                    buildNotification()
                )
            }
        } catch (e: Throwable) {
            logw("WatchdogService: startForeground failed: ${e.message}")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                e is android.app.ForegroundServiceStartNotAllowedException
            ) {
                // The device is in a doze/idle window where foreground services
                // are not allowed.  Do NOT stop: the binder-dead listener and
                // the health check loop are still valuable without the
                // foreground notification.  The periodic heartbeat worker will
                // promote us back to foreground once the window opens.
                logw("WatchdogService: running without foreground notification until doze ends")
                // Ensure the heartbeat is scheduled so we recover promptly.
                WatchdogHeartbeatWorker.enqueue(applicationContext)
            } else {
                // Unknown error — degrade gracefully but keep the service alive
                // so binder events are still received.
                logw("WatchdogService: could not post foreground notification, continuing without it")
            }
        }
    }

    private fun buildNotification(): Notification {
        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            NotificationManager.IMPORTANCE_LOW
        )
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)

        val launchIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            )
        }
        val launchPendingIntent = PendingIntent.getActivity(
            this, 0, launchIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, WatchdogService::class.java).apply {
            action = ACTION_STOP_SERVICE
        }
        val stopPendingIntent = PendingIntent.getService(
            this, 1, stopIntent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.watchdog_running))
            .setSmallIcon(R.drawable.ic_system_icon)
            .setContentIntent(launchPendingIntent)
            .addAction(
                R.drawable.ic_close_24,
                getString(R.string.watchdog_turn_off),
                stopPendingIntent
            )
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    companion object {
        const val ACTION_STOP_SERVICE = "moe.shizuku.manager.action.STOP_WATCHDOG_SERVICE"
        private const val CHANNEL_ID = "shizuku_watchdog"
        private const val CHANNEL_NAME = "Watchdog"
        private const val NOTIFICATION_ID_WATCHDOG = 1001
        private const val NOTIFICATION_ID_CRASH = 1002
        private const val FAILURES_TO_RESTART = 2

        const val CRASH_CHANNEL_ID = "crash_reports"

        private val isRunning = AtomicBoolean(false)

        @JvmStatic
        fun start(context: Context) {
            try {
                val intent = Intent(context, WatchdogService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    context.startForegroundService(intent)
                } else {
                    context.startService(intent)
                }
            } catch (e: Exception) {
                logw("Failed to start WatchdogService: ${e.message}")
            }
        }

        @JvmStatic
        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, WatchdogService::class.java))
            } catch (e: Exception) {
                logw("Failed to stop WatchdogService: ${e.message}")
            }
        }

        @JvmStatic
        fun isRunning(): Boolean = isRunning.get()
    }
}
