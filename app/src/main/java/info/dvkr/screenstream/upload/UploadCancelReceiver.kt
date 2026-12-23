package info.dvkr.screenstream.upload

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.koin.core.context.GlobalContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Waits at most [timeout] for [work], then calls [finish], also when the wait itself is stopped. The timeout ends the
 * wait only, never [work]. `false` when [work] was still running.
 */
internal suspend fun finishAfter(work: Job, timeout: Duration, finish: () -> Unit): Boolean = try {
    withTimeoutOrNull(timeout) { work.join() } != null
} finally {
    finish()
}

/** "Cancel" in the upload progress notification: the paired stream's whole queue. */
public class UploadCancelReceiver : BroadcastReceiver() {

    private companion object {
        /** Inside the 10 s a receiver has before an ANR. */
        val CANCEL_TIMEOUT = 8.seconds
    }

    override fun onReceive(context: Context, intent: Intent) {
        XLog.d(getLog("onReceive"))
        // A process started only for this tap lives on until the pending result is finished.
        val pendingResult = runCatching { goAsync() }
            .onFailure { XLog.w(getLog("onReceive", "goAsync failed: ${it.message}"), it) }
            .getOrNull()
        runCatching {
            val cancel = GlobalContext.get().get<UploadController>().cancelAll()
            CoroutineScope(SupervisorJob() + Dispatchers.Default).launch {
                val done = finishAfter(cancel, CANCEL_TIMEOUT) {
                    runCatching { pendingResult?.finish() }
                        .onFailure { XLog.w(this@UploadCancelReceiver.getLog("onReceive", "finish failed: ${it.message}"), it) }
                }
                if (done.not()) XLog.w(this@UploadCancelReceiver.getLog("onReceive", "The queue was not cleared within $CANCEL_TIMEOUT"))
            }
        }.onFailure {
            XLog.e(getLog("onReceive", "Failed: ${it.message}"), it)
            runCatching { pendingResult?.finish() }
        }
    }
}
