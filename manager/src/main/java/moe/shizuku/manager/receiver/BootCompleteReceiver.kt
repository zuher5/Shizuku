package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import moe.shizuku.manager.AppConstants
import moe.shizuku.manager.ShizukuSettings
import moe.shizuku.manager.adb.AdbArm
import moe.shizuku.manager.service.WatchdogManager
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.utils.ShizukuStateMachine
import moe.shizuku.manager.worker.WatchdogHeartbeatWorker

class BootCompleteReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED &&
            intent.action != Intent.ACTION_LOCKED_BOOT_COMPLETED
        ) return

        val startOnBoot = ShizukuSettings.getStartOnBoot(context)
        if (startOnBoot) {
            // Boot-start is an explicit start on the next reboot, including
            // when a binder has already arrived before this broadcast.
            WatchdogManager.clearUserStopRequest()
        }

        if (WatchdogManager.shouldRunService()) {
            WatchdogHeartbeatWorker.enqueue(context.applicationContext)
            WatchdogService.start(context)
        }

        if (!startOnBoot || ShizukuStateMachine.isRunning()) return

        // Arm adbd before the start attempt, so wireless debugging is already
        // available when the worker looks for it. Both writes are idempotent.
        if (ShizukuSettings.getLastLaunchMode() == ShizukuSettings.LaunchMethod.ADB) {
            AdbArm.arm(context)
        }

        // ShizukuReceiverStarter owns the root/ADB branch and the permission
        // checks, so it stays the single entry point for a boot start.
        ShizukuReceiverStarter.start(context)

        Log.i(AppConstants.TAG, "Boot start requested")
    }
}
