package moe.shizuku.manager

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.appcompat.app.AppCompatDelegate
import com.topjohnwu.superuser.Shell
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.service.WatchdogManager
import moe.shizuku.manager.service.WatchdogService
import moe.shizuku.manager.worker.AdbNetworkObserver
import moe.shizuku.manager.worker.WatchdogHeartbeatWorker
import org.lsposed.hiddenapibypass.HiddenApiBypass
import rikka.core.util.BuildUtils.atLeast30
import rikka.material.app.LocaleDelegate

class ShizukuApplication : Application() {

    companion object {

        init {
            logd("ShizukuApplication", "init")

            Shell.setDefaultBuilder(Shell.Builder.create().setFlags(Shell.FLAG_REDIRECT_STDERR))
            if (Build.VERSION.SDK_INT >= 28) {
                HiddenApiBypass.setHiddenApiExemptions("")
            }
            if (atLeast30) {
                System.loadLibrary("adb")
            }
        }

        lateinit var application: ShizukuApplication
            private set

        lateinit var appContext: Context
            private set

    }

    private fun init(context: Context) {
        ShizukuSettings.initialize(context)
        LocaleDelegate.defaultLocale = ShizukuSettings.getLocale()
        AppCompatDelegate.setDefaultNightMode(ShizukuSettings.getNightMode())

        // Always install the persisted-stop and late-binder guards, including
        // when the watchdog preference is disabled.
        WatchdogManager.init(context)
        if (WatchdogManager.shouldRunService()) {
            // Enroll before starting: Android may reject a background FGS start
            // without ever creating the service that normally enrolls this work.
            WatchdogHeartbeatWorker.enqueue(context)
            WatchdogService.start(context)
        } else {
            WatchdogHeartbeatWorker.cancel(context)
        }
    }

    override fun onCreate() {
        super.onCreate()
        application = this
        appContext = applicationContext
        init(this)

        // Safety net for the "booted on cellular" case: restarts the worker
        // when an unmetered network becomes available.
        AdbNetworkObserver.register(this)
    }

}
