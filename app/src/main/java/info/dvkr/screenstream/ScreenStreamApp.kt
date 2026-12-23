package info.dvkr.screenstream

import androidx.work.Configuration
import com.serenegiant.utils.UVCUtils
import info.dvkr.screenstream.common.CommonKoinModule
import info.dvkr.screenstream.identity.InstallIdStore
import info.dvkr.screenstream.localrecording.RecordingNotifier
import info.dvkr.screenstream.recording.RecordingKoinModule
import info.dvkr.screenstream.remote.RemoteStopController
import info.dvkr.screenstream.remote.ServerRecordingController
import info.dvkr.screenstream.remote.ServerRecordingNotifier
import info.dvkr.screenstream.rtsp.RtspKoinModule
import info.dvkr.screenstream.update.AppUpdateController
import info.dvkr.screenstream.upload.UploadController
import info.dvkr.screenstream.webrtc.WebRtcKoinModule
import org.koin.core.context.GlobalContext
import org.koin.core.module.Module

public class ScreenStreamApp : BaseApp(), Configuration.Provider {

    override val streamingModules: Array<Module> = arrayOf(CommonKoinModule, RecordingKoinModule, WebRtcKoinModule, RtspKoinModule, AppKoinModule)

    // WorkManager starts on demand with this (its startup initializer is removed in the manifest), after Koin is up.
    override val workManagerConfiguration: Configuration = Configuration.Builder().build()

    override fun onCreate() {
        super.onCreate()
        // The install id is created on the first launch (spec 5.1).
        GlobalContext.get().get<InstallIdStore>().prefetch()
        // The USB grabber library (UVCAndroid) looks the Application up through this; without it, it falls back
        // to reflection on ActivityThread.
        UVCUtils.init(this)
        // Start listening for the server's remote stop-stream command. Safe to
        // construct here: Koin is already started by BaseApp.onCreate().
        GlobalContext.get().get<RemoteStopController>().start()
        // Resets the server recording switch when the pairing changes; it reads nothing at process start.
        GlobalContext.get().get<ServerRecordingController>().start()
        // A change made elsewhere is signalled whichever screen (or none) is open.
        GlobalContext.get().get<ServerRecordingNotifier>().start()
        // Watches the streaming state that gates the update DOWNLOAD (a check is allowed while
        // streaming, a multi-megabyte download plus install prompt is not). App-scoped for the same
        // reason as above: a download and a pending install must outlive the Activity.
        GlobalContext.get().get<AppUpdateController>().start()
        // From process start: a notification left by a killed process is cleared, and the stop action must work
        // whichever screen (or none) is open.
        GlobalContext.get().get<RecordingNotifier>().start()
        // Queues finished recordings in the automatic modes and keeps the upload work in line with the queue, also in a
        // process WorkManager starts for that work.
        GlobalContext.get().get<UploadController>().start()
    }
}
