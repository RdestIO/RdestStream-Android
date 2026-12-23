package info.dvkr.screenstream.overlay

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.SecureRandom

/**
 * Start requests of the floating buttons. The activity is exported, so an intent alone proves nothing about its sender: the overlay puts
 * a token from [issue] into the intent it opens the app with, and the activity acts only on a token [redeem] accepts. A token is random,
 * lives in this process only and is accepted once, for the action it was issued for.
 */
internal class OverlayAutoStart(private val random: SecureRandom = SecureRandom()) {

    internal enum class Action { STREAM, RECORDING }

    private val tokens = LinkedHashMap<String, Action>()

    @Synchronized
    internal fun issue(action: Action): String {
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        tokens[token] = action
        while (tokens.size > MAX_TOKENS) tokens.remove(tokens.keys.first())
        return token
    }

    /** True once for a token [issue] gave out for [action]; false for anything else, a token for another action included. */
    @Synchronized
    internal fun redeem(token: String?, action: Action): Boolean {
        if (token == null || tokens[token] != action) return false
        tokens.remove(token)
        return true
    }

    private val _requestFlow = MutableStateFlow(false)
    internal val requestFlow: StateFlow<Boolean> = _requestFlow.asStateFlow()

    internal fun request() {
        _requestFlow.value = true
    }

    internal fun consume() {
        _requestFlow.value = false
    }

    private val _recordingRequestFlow = MutableStateFlow(false)
    internal val recordingRequestFlow: StateFlow<Boolean> = _recordingRequestFlow.asStateFlow()

    internal fun requestRecording() {
        _recordingRequestFlow.value = true
    }

    internal fun consumeRecording() {
        _recordingRequestFlow.value = false
    }

    private companion object {
        const val TOKEN_BYTES = 16

        // Taps that never reached the activity (it failed to start) leave their tokens behind; the oldest go.
        const val MAX_TOKENS = 8
    }
}
