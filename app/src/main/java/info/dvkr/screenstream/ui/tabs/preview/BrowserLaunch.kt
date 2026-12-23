package info.dvkr.screenstream.ui.tabs.preview

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** An address for the browser. [url] can carry the login's `state`, so it is not in [toString]. */
internal class BrowserLaunch(val url: String, val forLogin: Boolean) {
    override fun toString(): String = "BrowserLaunch(forLogin=$forLogin)"
}

/**
 * The address waits in [launch] until the tab opens it from the activity that shows it, after a rotation too. A login address waits only
 * while the tab shows: one the tab is not there to open is dropped, and the pending login expires unused. The login button is off from
 * the tap until the browser has covered the tab or the attempt has ended without it, so a second tap cannot replace the pending login.
 */
internal class BrowserLaunches {

    private val mutableLaunch = MutableStateFlow<BrowserLaunch?>(null)
    private val mutableLoginStarting = MutableStateFlow(false)
    private val mutableNoBrowser = MutableStateFlow(false)
    private var loginOpened = false
    private var visible = false

    val launch: StateFlow<BrowserLaunch?> = mutableLaunch.asStateFlow()
    val loginStarting: StateFlow<Boolean> = mutableLoginStarting.asStateFlow()
    val noBrowser: StateFlow<Boolean> = mutableNoBrowser.asStateFlow()

    /** False while a login is already starting. */
    fun startLogin(): Boolean {
        if (mutableLoginStarting.value) return false
        mutableLoginStarting.value = true
        mutableNoBrowser.value = false
        return true
    }

    /** The login start ended without an address for the browser. */
    fun loginEnded() {
        mutableLoginStarting.value = false
    }

    fun open(url: String, forLogin: Boolean) {
        if (forLogin && !visible) return loginEnded()
        mutableLaunch.value = BrowserLaunch(url, forLogin)
    }

    /** The tab has tried to open [launch]; [opened] is false on a device without a browser. */
    fun tried(launch: BrowserLaunch, opened: Boolean) {
        if (mutableLaunch.value !== launch) return
        mutableLaunch.value = null
        if (!launch.forLogin) return
        if (opened) {
            loginOpened = true
        } else {
            mutableNoBrowser.value = true
            mutableLoginStarting.value = false
        }
    }

    fun shown() {
        visible = true
    }

    /** The tab is out of view, as when the browser covers it. */
    fun hidden() {
        visible = false
        if (mutableLaunch.value?.forLogin == true) {
            mutableLaunch.value = null
            mutableLoginStarting.value = false
        }
        if (!loginOpened) return
        loginOpened = false
        mutableLoginStarting.value = false
    }
}
