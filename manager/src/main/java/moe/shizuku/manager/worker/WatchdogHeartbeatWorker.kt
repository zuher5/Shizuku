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
import moe.shizuku.manager.service.WatchdogManager
import moe.shizuku.manager.service.WatchdogService
import rikka.shizuku.Shizuku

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
 *   1. Revives the WatchdogService if it has been killed.
 *   2. Asks the watchdog to re-check the server if the binder is dead.
 *
 * The work is registered from [WatchdogService.onCreate] and cancelled from
 * [WatchdogService.onDestroy] only when the service is intentionally stopped
 * (watchdog disabled or user requested stop).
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

        fun enqueue(context: Context) {
            val request = PeriodicWorkRequestBuilder<WatchdogHeartbeatWorker>(
                INTERVAL_MINUTES, TimeUnit.MINUTES
            )
                // No network/battery constraints: the whole point is to run
                // even under adverse conditions.
                .setConstraints(Constraints.NONE)
                .build()

            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                UNIQUE_WORK_NAME,
                // KEEP: an existing enqueue from the previous WatchdogService
                // lifecycle is fine; we do not want to reset the scheduling
                // window on every start.
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        fun cancel(context: Context) {
            WorkManager.getInstance(context).cancelUniqueWork(UNIQUE_WORK_NAME)
        }
    }

    override suspend fun doWork(): Result {
        if (!WatchdogManager.shouldRunService()) {
            // Watchdog disabled or user stopped: cancel self so we do not
            // keep firing after the work is no longer wanted.
            cancel(applicationContext)
            return Result.success()
        }

        // Revive the foreground service if it was killed.
        if (!WatchdogService.isRunning()) {
            logi("WatchdogHeartbeat: service not running, restarting")
            WatchdogService.start(applicationContext)
        }

        // If the binder is still dead after the service is up, ask the watchdog
        // to attempt a recovery.  This catches the case where the service was
        // alive but ran out of attempts during a long doze; a fresh window (a
        // new wake) is exactly the right moment to try again.
        if (!Shizuku.pingBinder()) {
            logi("WatchdogHeartbeat: binder dead, triggering recovery")
            WatchdogManager.onDeviceAwake(applicationContext, "periodic heartbeat")
        }

        return Result.success()
    }
}
