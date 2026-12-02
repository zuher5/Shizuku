package moe.shizuku.manager.worker

import android.content.Context
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.CoroutineWorker
import java.util.concurrent.TimeUnit
import moe.shizuku.manager.ktx.logi
import moe.shizuku.manager.ktx.logw
import moe.shizuku.manager.service.WatchdogManager
import moe.shizuku.manager.service.WatchdogService

/**
 * Periodic safety net for the watchdog service.
 *
 * A foreground service with START_STICKY is not enough: OEM battery managers
 * (MIUI, OneUI, Realme, etc.) kill foreground services while the screen is off
 * and do not always honour the sticky restart.  WorkManager is backed by
 * JobScheduler and survives those kills more reliably.
 *
 * This worker runs at most once every [INTERVAL_MINUTES] minutes.  It does
 * two things:
 *   1. Retries starting/promoting WatchdogService, including after rejection.
 *   2. Asks the watchdog to check server health and recover when needed.
 *
 * Application startup and preference changes enroll work before trying to
 * launch the service. Explicit disable/stop paths cancel it; a stale invocation
 * remains a no-op when the watchdog is no longer wanted.
 */
class WatchdogHeartbeatWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    companion object {
        const val UNIQUE_WORK_NAME = "watchdog_heartbeat"

        /**
         * WorkManager's minimum periodic interval is 15 minutes; we use that
         * as-is.  Any tighter value is silently clamped by the platform anyway.
         */
        private const val INTERVAL_MINUTES = 15L

        @JvmStatic
        fun enqueue(context: Context) {
            val request = PeriodicWorkRequestBuilder<WatchdogHeartbeatWorker>(
                INTERVAL_MINUTES, TimeUnit.MINUTES
            )
                // No network/battery constraints: the whole point is to run
                // even under adverse conditions.
                .setConstraints(Constraints.NONE)
                .build()

            try {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    UNIQUE_WORK_NAME,
                    // Preserve the scheduling window across process/service starts.
                    ExistingPeriodicWorkPolicy.KEEP,
                    request
                )
            } catch (e: IllegalStateException) {
                // WorkManager is unavailable during direct boot. A later
                // unlocked process/service start will retry enrollment.
                logw("WatchdogHeartbeat: could not enroll work: ${e.message}")
            }
        }

        @JvmStatic
        fun cancel(context: Context) {
            try {
                WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
            } catch (e: IllegalStateException) {
                logw("WatchdogHeartbeat: could not cancel work: ${e.message}")
            }
        }
    }

    override suspend fun doWork(): Result {
        if (!WatchdogManager.shouldRunService()) {
            // Explicit stop/disable paths own cancellation. Cancelling this
            // invocation here can overwrite its successful no-op result.
            return Result.success()
        }

        // Retry promotion even when an earlier rejected promotion left the
        // service marked running without its foreground notification.
        logi("WatchdogHeartbeat: retrying watchdog service start")
        WatchdogService.start(applicationContext)

        // The manager owns asynchronous, bounded health checks and recovery.
        WatchdogManager.onDeviceAwake(applicationContext, "periodic heartbeat")

        return Result.success()
    }
}
