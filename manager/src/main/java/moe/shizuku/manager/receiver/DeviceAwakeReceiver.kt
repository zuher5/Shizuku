package moe.shizuku.manager.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import moe.shizuku.manager.ktx.logi
import moe.shizuku.manager.service.WatchdogManager
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.worker.WatchdogHeartbeatWorker

/**
 * Gives the watchdog another chance when the device comes back to life.
 *
 * A phone left alone over a long doze comes back with wireless debugging off
 * and Wi-Fi dropped, which is why recovery runs out of attempts while nobody is
 * looking. Once the user is present again - which is the moment the device can
 * actually start anything - the attempt ladder starts over. Without this, an
 * exhausted watchdog stays silent until the app is opened by hand.
 *
 * The manifest cold-starts this receiver after app updates and, where Android
 * permits, when the user unlocks. The watchdog service dynamically registers
 * the wake/power events:
 * - `USER_PRESENT`: device unlocked by the user.
 * - `SCREEN_ON`: screen lit up (catches cases where no lock screen is set).
 * - `DEVICE_IDLE_MODE_CHANGED`: best signal for exiting Doze; fired even when
 *   the screen stays off, so it catches the long-idle case.
 * - `POWER_SAVE_MODE_CHANGED`: power saving was disabled.
 *
 * Update handling restores the heartbeat and service before requesting a check.
 */
class DeviceAwakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val reason = when (intent.action) {
            Intent.ACTION_USER_PRESENT -> "device unlocked"
            Intent.ACTION_SCREEN_ON -> "screen on"
            Intent.ACTION_MY_PACKAGE_REPLACED -> "app updated"
            "android.os.action.DEVICE_IDLE_MODE_CHANGED" -> {
                // Only act when the device is *exiting* idle mode (Doze ended).
                val pm = context.getSystemService(PowerManager::class.java)
                if (pm?.isDeviceIdleMode == false) "exited doze" else return
            }
            "android.os.action.POWER_SAVE_MODE_CHANGED" -> {
                val pm = context.getSystemService(PowerManager::class.java)
                if (pm?.isPowerSaveMode == false) "power save disabled" else return
            }
            else -> return
        }

        val appContext = context.applicationContext

        if (!WatchdogManager.shouldRunService()) return

        // Updates restore the safety net without changing the preference or
        // clearing a persisted user stop. Enroll before attempting the FGS.
        WatchdogHeartbeatWorker.enqueue(appContext)
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED || !WatchdogService.isRunning()) {
            logi("DeviceAwakeReceiver: %s, restarting the watchdog service", reason)
            WatchdogService.start(appContext)
        }

        WatchdogManager.onDeviceAwake(appContext, reason)
    }
}
