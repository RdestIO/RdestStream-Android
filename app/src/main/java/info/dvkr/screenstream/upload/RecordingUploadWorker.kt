package info.dvkr.screenstream.upload

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import org.koin.core.context.GlobalContext

/** The upload work. Koin is resolved per run, not in the constructor. */
internal class RecordingUploadWorker(appContext: Context, params: WorkerParameters) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val runner = runCatching { GlobalContext.get().get<UploadRunner>() }.getOrElse { cause ->
            // XLog is set up in the same Application.onCreate as Koin, so it may be missing too. A FAILED work would be
            // enqueued again at once by the next plan; retry() waits out the backoff.
            runCatching { XLog.e(getLog("doWork", "No runner: ${cause.message}"), cause) }
            return Result.retry()
        }
        return runner.run(this)
    }
}
