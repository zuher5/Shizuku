package moe.shizuku.manager.starter

import android.content.Context
import com.topjohnwu.superuser.Shell
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import moe.shizuku.manager.service.WatchdogManager
import moe.shizuku.manager.utils.ShizukuStateMachine

/** Bounded, asynchronous root startup shared by boot, manual start and recovery. */
object RootStarter {
    suspend fun start(context: Context) {
        WatchdogManager.init(context)
        withTimeout(30_000L) {
            val shell = suspendCancellableCoroutine<Shell> { continuation ->
                Shell.getShell(null) { result ->
                    if (continuation.isActive) continuation.resume(result)
                }
            }
            check(shell.isRoot) { "Root permission is unavailable" }
            currentCoroutineContext().ensureActive()
            check(!WatchdogManager.isUserStopRequested()) { "Server stopped by user" }
            if (withContext(Dispatchers.IO) { WatchdogManager.checkHealth().healthy }) {
                WatchdogManager.onServerRecovered()
                ShizukuStateMachine.set(ShizukuStateMachine.State.RUNNING)
                return@withTimeout
            }
            ShizukuStateMachine.onStartRequested()
            suspendCancellableCoroutine<Unit> { continuation ->
                shell.newJob().add(Starter.internalCommand).submit(null) { result ->
                    if (continuation.isActive) {
                        if (result.isSuccess) continuation.resume(Unit)
                        else continuation.resumeWithException(IllegalStateException("Root starter failed"))
                    }
                }
            }
        }
    }
}
