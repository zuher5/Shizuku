package moe.shizuku.manager.service

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import moe.shizuku.manager.ktx.logd
import moe.shizuku.manager.utils.ShizukuStateMachine
import rikka.shizuku.Shizuku

/** Owns a complete native start, including the wait for its server binder. */
object ServerStartCoordinator {

    private val mutex = Mutex()

    /** Recovery may replace an unresponsive Binder, but a responsive server always wins. */
    suspend fun run(context: Context, forceRestart: Boolean = false, block: suspend () -> Unit) {
        mutex.withLock {
            WatchdogManager.init(context.applicationContext)
            currentCoroutineContext().ensureActive()
            WatchdogManager.isStarterActive = true
            try {
                if (WatchdogManager.isUserStopRequested()) {
                    throw CancellationException("Server start cancelled by user stop")
                }
                // A queued ordinary start may be redundant by the time it owns
                // the lock. Check health with the watchdog's bounded check;
                // local binder liveness alone cannot rule out a frozen server.
                if (Shizuku.getBinder()?.isBinderAlive == true) {
                    val healthy = withContext(Dispatchers.IO) { WatchdogManager.checkHealth().healthy }
                    // A delayed forced-recovery request must not replace a server
                    // that the supervisor has already brought back.
                    if (healthy) {
                        WatchdogManager.onServerRecovered()
                        if (forceRestart) logd("Start coordinator: suppressing stale recovery; server is healthy")
                        ShizukuStateMachine.set(ShizukuStateMachine.State.RUNNING)
                        return@withLock
                    }
                }
                // A stop can arrive while queued or during the health check.
                currentCoroutineContext().ensureActive()
                if (WatchdogManager.isUserStopRequested()) {
                    throw CancellationException("Server start cancelled by user stop")
                }
                block()
            } finally {
                try {
                    // Cancellation bypasses CoroutineExceptionHandler. Reconcile
                    // here as well, without changing watchdog recovery admission.
                    if (ShizukuStateMachine.get() == ShizukuStateMachine.State.STARTING) {
                        // A remaining live binder may still be the frozen server
                        // we tried to replace. Only its received callback can
                        // confirm that startup succeeded and reset recovery.
                        val finalHealth = withContext(NonCancellable + Dispatchers.IO) {
                            WatchdogManager.verifyHealth()
                        }
                        ShizukuStateMachine.set(
                            when {
                                finalHealth.healthy -> ShizukuStateMachine.State.RUNNING
                                Shizuku.getBinder()?.isBinderAlive == true -> ShizukuStateMachine.State.CRASHED
                                else -> ShizukuStateMachine.State.STOPPED
                            }
                        )
                    }
                } finally {
                    WatchdogManager.isStarterActive = false
                }
            }
        }
    }
}
