package info.dvkr.screenstream.localrecording

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.elvishew.xlog.XLog
import info.dvkr.screenstream.common.getLog
import info.dvkr.screenstream.common.module.StreamingModuleManager
import org.koin.core.context.GlobalContext

/** "Stop recording" in the recording notification. */
public class RecordingStopReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val module = runCatching { GlobalContext.get().get<StreamingModuleManager>().activeModuleStateFlow.value }
            .onFailure { XLog.e(getLog("onReceive", "Koin not available: ${it.message}"), it) }
            .getOrNull()
        XLog.d(getLog("onReceive", "module: ${module?.id}"))
        module?.stopRecording("Notification")
    }
}
