package info.dvkr.screenstream

import android.content.Context
import info.dvkr.screenstream.auth.AuthRedirectUris
import info.dvkr.screenstream.auth.AuthSession
import info.dvkr.screenstream.auth.AuthStore
import info.dvkr.screenstream.auth.AuthorizedCalls
import info.dvkr.screenstream.auth.OidcClient
import info.dvkr.screenstream.auth.keystoreSettingsSecrets
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.settings.SettingsSecretsFactory
import info.dvkr.screenstream.common.stop.StreamStopListener
import info.dvkr.screenstream.identity.AppHeaders
import info.dvkr.screenstream.identity.AppIdentity
import info.dvkr.screenstream.identity.InstallIdStore
import info.dvkr.screenstream.localrecording.RecordingFolderRequest
import info.dvkr.screenstream.localrecording.RecordingNotifier
import info.dvkr.screenstream.overlay.OverlayAutoStart
import info.dvkr.screenstream.pairing.PairingApi
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.pairing.PairingSettingsImpl
import info.dvkr.screenstream.pairing.PairingViewModel
import info.dvkr.screenstream.pairing.pairedServer
import info.dvkr.screenstream.remote.RemoteStopController
import info.dvkr.screenstream.remote.ServerRecordingController
import info.dvkr.screenstream.remote.ServerRecordingNotifier
import info.dvkr.screenstream.remote.StopReporter
import info.dvkr.screenstream.ui.preview.UsbGrabberPreviewViewModel
import info.dvkr.screenstream.ui.recordings.RecordingsScreenRequest
import info.dvkr.screenstream.ui.recordings.RecordingsViewModel
import info.dvkr.screenstream.ui.tabs.preview.PreviewTabRequest
import info.dvkr.screenstream.ui.tabs.preview.PreviewTabViewModel
import info.dvkr.screenstream.ui.tabs.preview.ViewsViewModel
import info.dvkr.screenstream.ui.viewer.ViewEditorViewModel
import info.dvkr.screenstream.update.AppUpdateApi
import info.dvkr.screenstream.update.AppUpdateController
import info.dvkr.screenstream.upload.UploadApi
import info.dvkr.screenstream.upload.UploadController
import info.dvkr.screenstream.upload.UploadNotifier
import info.dvkr.screenstream.upload.UploadRunner
import info.dvkr.screenstream.upload.UploadScheduler
import info.dvkr.screenstream.upload.UploadStore
import info.dvkr.screenstream.viewer.PreviewPhase
import info.dvkr.screenstream.viewer.StreamPreviewController
import info.dvkr.screenstream.viewer.StreamPreviewService
import info.dvkr.screenstream.viewer.StreamPreviewWindowRules
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.WhepHttpSignaling
import info.dvkr.screenstream.viewer.grid.SinglePreview
import info.dvkr.screenstream.viewer.grid.ViewGridController
import info.dvkr.screenstream.viewer.moveToWindow
import info.dvkr.screenstream.viewer.views.ViewEditorRequest
import info.dvkr.screenstream.whep.WhepPlayer
import info.dvkr.screenstream.whep.grid.WhepGridPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.bind
import org.koin.dsl.module

public val AppKoinModule: Module = module {
    single { ServerUrlPolicy(allowHttp = BuildConfig.DEBUG) }
    single { keystoreSettingsSecrets() }
    single { InstallIdStore.create(context = get()) }
    single {
        val pairing: PairingSettings = get()
        AppHeaders(fixed = AppIdentity.current().headers(), pairedServer = { pairing.data.value.pairedServer() }, installId = get<InstallIdStore>()::get)
    }
    single {
        PairingSettingsImpl(context = get(), secrets = get<SettingsSecretsFactory>().forStore(PairingSettingsImpl.FILE_NAME))
    } bind (PairingSettings::class)
    single { PairingApi(appHeaders = get(), serverUrlPolicy = get()) }
    single { ViewerApi(appHeaders = get(), serverUrlPolicy = get()) }
    single { AuthStore.create(get()) }
    single { OidcClient(policy = get()) }
    single { AuthRedirectUris(BuildConfig.APPLICATION_ID) }
    single {
        AuthSession(
            store = get(),
            oidc = get(),
            viewerApi = get(),
            uris = get(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            policy = get()
        )
    } bind AuthorizedCalls::class
    single {
        val context: Context = get()
        val authSession: AuthSession = get()
        val viewerApi: ViewerApi = get()
        val serverUrlPolicy: ServerUrlPolicy = get()
        StreamPreviewController(
            playback = { id -> authSession.authorized { server, accessToken -> viewerApi.playback(server, accessToken, id) } },
            streams = { authSession.authorized { server, accessToken -> viewerApi.streams(server, accessToken) } },
            loggedIn = authSession.loggedIn,
            newPlayer = { WhepPlayer(context) },
            host = StreamPreviewService.Host(context),
            whepClients = lazy { WhepHttpSignaling.newClients(serverUrlPolicy = serverUrlPolicy) }
        )
    }
    single {
        val context: Context = get()
        val authSession: AuthSession = get()
        val viewerApi: ViewerApi = get()
        val preview: StreamPreviewController = get()
        val serverUrlPolicy: ServerUrlPolicy = get()
        ViewGridController(
            readView = { id -> authSession.authorized { server, accessToken -> viewerApi.view(server, accessToken, id) } },
            playback = { id -> authSession.authorized { server, accessToken -> viewerApi.playback(server, accessToken, id) } },
            thumbnail = { id -> authSession.authorized { server, accessToken -> viewerApi.thumbnail(server, accessToken, id) } },
            loggedIn = authSession.loggedIn,
            singlePreview = combine(preview.ui, preview.fullScreen) { ui, fullScreen ->
                val open = ui?.takeIf { it.phase !is PreviewPhase.Closed }
                // Its full screen covers the grid in the same input that moves its stream out of the window.
                SinglePreview(
                    open?.streamId, StreamPreviewWindowRules.opens(ui, fullScreen), open?.videoWidth ?: 0, open?.videoHeight ?: 0,
                    fullScreen = fullScreen && ui != null
                )
            }.distinctUntilChanged(),
            // "Window" of an enlarged tile, with the overlay permission held: straight into the window, as from the preview's full screen.
            openSingle = { stream ->
                preview.open(stream)
                preview.moveToWindow { StreamPreviewService.showWindow(context) }
            },
            singleSound = preview.ui.map { it?.audioEnabled == true }.distinctUntilChanged(),
            muteSingle = { preview.setAudioEnabled(false) },
            newPlayer = { WhepGridPlayer(context) },
            whepClients = lazy { WhepHttpSignaling.newClients(serverUrlPolicy = serverUrlPolicy) }
        )
    }
    single { UploadStore(context = get()) }
    single { UploadApi(appHeaders = get(), serverUrlPolicy = get()) }
    single { UploadScheduler(context = get()) }
    single { UploadNotifier(get(), get()) }
    single {
        UploadController(
            context = get(),
            appSettings = get(),
            pairingSettings = get(),
            pairingApi = get(),
            recordingController = get(),
            streamingModulesManager = get(),
            store = get(),
            scheduler = get(),
            uploadApi = get(),
            notifier = get()
        )
    }
    single {
        UploadRunner(
            context = get(),
            pairingSettings = get(),
            appSettings = get(),
            store = get(),
            uploadApi = get(),
            controller = get(),
            notifier = get()
        )
    }
    single { OverlayAutoStart() }
    single { RecordingFolderRequest() }
    single { RecordingsScreenRequest() }
    single { PreviewTabRequest() }
    single { ViewEditorRequest() }
    single {
        RecordingNotifier(context = get(), recordingController = get(), streamingModulesManager = get(), notificationHelper = get())
    }
    single { ServerRecordingController(pairingSettings = get(), pairingApi = get(), streamingModulesManager = get()) }
    single { ServerRecordingNotifier(context = get(), serverRecording = get(), notificationHelper = get()) }
    single {
        RemoteStopController(
            streamingModulesManager = get(),
            pairingSettings = get(),
            pairingApi = get(),
            serverRecording = get(),
            appSettings = get(),
            recordingController = get()
        )
    }
    single { StopReporter(pairingSettings = get(), pairingApi = get()) } bind (StreamStopListener::class)
    single { AppUpdateApi(appHeaders = get(), serverUrlPolicy = get()) }
    single {
        AppUpdateController(
            context = get(),
            appSettings = get(),
            pairingSettings = get(),
            streamingModulesManager = get(),
            recordingController = get(),
            appUpdateApi = get()
        )
    }
    viewModelOf(::PairingViewModel)
    viewModelOf(::UsbGrabberPreviewViewModel)
    viewModelOf(::RecordingsViewModel)
    viewModelOf(::PreviewTabViewModel)
    viewModelOf(::ViewsViewModel)
    viewModelOf(::ViewEditorViewModel)
}
