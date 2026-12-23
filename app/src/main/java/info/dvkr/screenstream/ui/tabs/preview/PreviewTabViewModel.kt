package info.dvkr.screenstream.ui.tabs.preview

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import info.dvkr.screenstream.auth.AuthMessage
import info.dvkr.screenstream.auth.AuthSession
import info.dvkr.screenstream.auth.AuthState
import info.dvkr.screenstream.auth.BeginLogin
import info.dvkr.screenstream.auth.InsecureServerException
import info.dvkr.screenstream.auth.LoginServer
import info.dvkr.screenstream.auth.RedirectKey
import info.dvkr.screenstream.auth.ServerAddress
import info.dvkr.screenstream.common.net.ServerUrlPolicy
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.pairing.PairingSettings
import info.dvkr.screenstream.pairing.pairedServer
import info.dvkr.screenstream.viewer.CloseMessage
import info.dvkr.screenstream.viewer.ListState
import info.dvkr.screenstream.viewer.StreamFilter
import info.dvkr.screenstream.viewer.StreamListPoller
import info.dvkr.screenstream.viewer.StreamPreviewController
import info.dvkr.screenstream.viewer.StreamRow
import info.dvkr.screenstream.viewer.StreamRows
import info.dvkr.screenstream.viewer.TeamChoice
import info.dvkr.screenstream.viewer.ViewerApi
import info.dvkr.screenstream.viewer.ViewerStream
import info.dvkr.screenstream.viewer.views.PreviewSegment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.Locale

internal class PreviewTabViewModel(
    private val authSession: AuthSession,
    private val viewerApi: ViewerApi,
    private val pairingSettings: PairingSettings,
    private val controller: StreamPreviewController,
    private val appSettings: AppSettings,
    private val serverUrlPolicy: ServerUrlPolicy
) : ViewModel() {

    // The address entered on the login card, kept in memory only: it is never written to the pairing.
    private val entered = MutableStateFlow<String?>(null)

    private val loginServer: StateFlow<String?> = combine(entered, pairingSettings.loaded, pairingSettings.data) { entered, loaded, data ->
        LoginServer.of(entered, loaded, data)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The login card's address field starts with this: the entered or the paired server, empty while there is none. */
    val loginAddress: StateFlow<String> = loginServer.map { it.orEmpty() }.stateIn(viewModelScope, SharingStarted.Eagerly, "")

    /** The support of one login server, so a late answer for a previous one counts for nothing. */
    private val support = MutableStateFlow<Pair<String, ServerSupport>?>(null)
    private val configChecks = MutableStateFlow(0)
    private val shown = MutableStateFlow(false)

    // A failure of the login start that the session does not report.
    private val startFailed = MutableStateFlow(false)

    private val launches = BrowserLaunches()

    private val unpaired: StateFlow<Boolean> = combine(pairingSettings.loaded, pairingSettings.data) { loaded, data -> loaded && data.pairedServer() == null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    val header: StateFlow<PreviewHeader> = combine(authSession.state, loginServer, support, startFailed, unpaired) { auth, server, support, startFailed, unpaired ->
        val header = PreviewHeader.of(auth, server, support?.takeIf { it.first == server }?.second ?: ServerSupport.UNKNOWN, unpaired)
        if (startFailed && header is PreviewHeader.Login && header.message == null) header.copy(message = AuthMessage.LOGIN_FAILED) else header
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PreviewHeader.Loading)

    /** True from the login button until the browser has covered the tab or the attempt has ended without it. */
    val starting: StateFlow<Boolean> = launches.loginStarting

    /** An address for the tab to open in the browser from the activity that shows it. */
    val browserLaunch: StateFlow<BrowserLaunch?> = launches.launch

    val noBrowser: StateFlow<Boolean> = launches.noBrowser

    private val streamList = StreamListPoller(viewModelScope, authSession.loggedIn, fetch = ::readStreams)

    val list: StateFlow<ListState> = streamList.state

    /** A pull to refresh is under way. */
    val refreshing: StateFlow<Boolean> = streamList.refreshing

    private val mutableFilter = MutableStateFlow(StreamFilter())

    /** The list's filter, in memory only: an app start and a logout clear it. */
    val filter: StateFlow<StreamFilter> = mutableFilter.asStateFlow()

    /** Why the last stream preview closed, shown above the list until dismissed. */
    val closeMessage: StateFlow<CloseMessage?> = controller.closeMessage

    /** Null until the settings are read. */
    val segment: StateFlow<PreviewSegment?> = combine(appSettings.loaded, appSettings.data) { loaded, data ->
        if (loaded) PreviewSegment.of(data.previewViewsSelected) else null
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    // The streams of the last read, by id: a tapped row opens its stream.
    private var listed: Map<String, ViewerStream> = emptyMap()

    init {
        // Logged out, with the tab in view: whether the login server offers the app login. Each showing checks again; hiding the tab, a
        // change of the server or a retry cancels the check under way.
        viewModelScope.launch {
            combine(authSession.state, loginServer, configChecks, shown) { auth, server, check, shown ->
                if (shown && auth is AuthState.LoggedOut) server?.let { it to check } else null
            }
                .distinctUntilChanged()
                .collectLatest { request ->
                    val server = request?.first ?: return@collectLatest
                    if (support.value?.first != server) support.value = server to ServerSupport.UNKNOWN
                    support.value = server to checkSupport(server)
                }
        }
        // A preview closed because the stream is gone or out of reach: the list is read again.
        viewModelScope.launch { controller.listRefreshRequests.collect { refresh() } }
        viewModelScope.launch { PreviewSegment.listPolls(shown, segment).collect(streamList::setVisible) }
        viewModelScope.launch { authSession.loggedIn.collect { loggedIn -> if (!loggedIn) mutableFilter.value = StreamFilter() } }
        // A team the list no longer offers is dropped, so its return does not narrow the list by itself.
        viewModelScope.launch { list.collect { state -> if (state is ListState.Rows) mutableFilter.update { it.settled(state.rows) } } }
    }

    /** Shown again, the tab reads a session the Keystore could not open before. The list is read only while the tab is shown. */
    fun setVisible(visible: Boolean) {
        if (visible) {
            launches.shown()
            viewModelScope.launch { authSession.load() }
        } else {
            launches.hidden()
        }
        shown.value = visible
    }

    fun selectSegment(segment: PreviewSegment) {
        viewModelScope.launch { appSettings.updateData { copy(previewViewsSelected = segment == PreviewSegment.VIEWS) } }
    }

    fun refresh() {
        streamList.refresh()
    }

    fun search(query: String) {
        mutableFilter.update { it.copy(query = query) }
    }

    fun chooseTeam(team: TeamChoice) {
        mutableFilter.update { it.copy(team = team) }
    }

    fun showOnlineOnly(onlineOnly: Boolean) {
        mutableFilter.update { it.copy(onlineOnly = onlineOnly) }
    }

    /** A live row's stream, on full screen. */
    fun open(row: StreamRow) {
        if (row.live.not()) return
        listed[row.id]?.let(controller::open)
    }

    fun consumeCloseMessage() {
        controller.consumeCloseMessage()
    }

    /** Logs in to [address], which becomes the login server; a blank address is ignored. */
    fun login(address: String) {
        val server = LoginServer.entered(address) ?: return
        if (!ServerAddress.same(server, loginServer.value.orEmpty())) entered.value = server
        startLogin(server)
    }

    private fun startLogin(server: String) {
        if (!launches.startLogin()) return
        dismissMessage()
        viewModelScope.launch {
            when (val result = authSession.beginLogin(server)) {
                is BeginLogin.OpenBrowser -> launches.open(result.url, forLogin = true)
                BeginLogin.NotSupported -> {
                    support.value = server to ServerSupport.NOT_SUPPORTED
                    launches.loginEnded()
                }
                is BeginLogin.Failed -> {
                    val failure = ServerSupport.of(result.error)
                    if (failure != null) support.value = server to failure else startFailed.value = true
                    launches.loginEnded()
                }
            }
        }
    }

    /** The identity provider's end-session address goes to the browser, when it has one. */
    fun logout() {
        viewModelScope.launch { authSession.logOut()?.let { launches.open(it, forLogin = false) } }
    }

    /** [opened] is false on a device without a browser. */
    fun onBrowserTried(launch: BrowserLaunch, opened: Boolean) {
        launches.tried(launch, opened)
    }

    fun retryConfig() {
        loginServer.value?.let { support.value = it to ServerSupport.UNKNOWN }
        configChecks.value++
    }

    fun dismissMessage() {
        startFailed.value = false
        authSession.clearMessage()
    }

    private suspend fun readStreams(): List<StreamRow> {
        pairingSettings.loaded.first { it }
        val pairing = pairingSettings.data.value
        val (server, streams) = authSession.authorized { server, accessToken -> server to viewerApi.streams(server, accessToken) }
        listed = buildMap { streams.forEach { putIfAbsent(it.id, it) } }
        return StreamRows.build(streams, server, pairing, Locale.getDefault())
    }

    private suspend fun checkSupport(server: String): ServerSupport = try {
        if (!ServerAddress.isSecure(server, serverUrlPolicy)) throw InsecureServerException()
        RedirectKey.of(ServerAddress.normalize(server))
        ServerSupport.of(viewerApi.config(ServerAddress.normalize(server)))
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Exception) {
        ServerSupport.of(cause) ?: ServerSupport.UNREACHABLE
    }
}
