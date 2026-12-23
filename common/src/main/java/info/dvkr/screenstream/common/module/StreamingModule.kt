package info.dvkr.screenstream.common.module

import android.app.BackgroundServiceStartNotAllowedException
import android.content.Context
import android.os.Build
import androidx.annotation.MainThread
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.ui.Modifier
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import org.koin.core.scope.Scope

@Immutable
public interface StreamingModule {

    @Immutable
    public data class Id(public val value: String)

    @Immutable
    public enum class MicState { UNAVAILABLE, ON, OFF }

    @Immutable
    public enum class WindowWidthSizeClass {
        COMPACT,
        MEDIUM,
        EXPANDED,
    }

    public sealed class State {
        public data object Initiated : State()
        public data object PendingStart : State()
        public data class Running(public val scope: Scope) : State()
        public data object PendingStop : State()
    }

    public val id: Id

    public val priority: Int

    public val isRunning: Flow<Boolean>

    public val isStreaming: Flow<Boolean>

    public val hasActiveConsumer: Flow<Boolean>

    public val requiresLocalNetworkPermission: Boolean
        get() = false

    @get:StringRes
    public val nameResource: Int

    @get:StringRes
    public val descriptionResource: Int

    @get:StringRes
    public val detailsResource: Int

    /**
     * The module's screen: [header] and the module's own cards under it in ONE vertical scroll, with the start/stop
     * button pinned to the bottom, always in reach. [header] is the app's content for the top of the screen (pairing,
     * mode, video source); it scrolls with the cards as one surface. It is not an item of a lazy list: it must stay
     * composed while scrolled out of view - it can hold a live picture - and it may contain anything a vertically
     * scrolled column can hold.
     */
    @Composable
    public fun StreamUIContent(windowWidthSizeClass: WindowWidthSizeClass, modifier: Modifier, header: @Composable () -> Unit = {})

    @MainThread
    public fun startModule(context: Context)

    @MainThread
    public suspend fun stopModule()

    @MainThread
    public fun stopStream(reason: String)

    /**
     * True when the stream can be (re)started silently from the background — a MediaProjection consent
     * granted earlier in this process is still cached and reuse is allowed (API < 34 only). Lets the
     * floating button restart the stream without bringing the app to the foreground. Default: false.
     */
    @MainThread
    public fun canStartStreamFromBackground(): Boolean = false

    /** (Re)start the stream. Used by the overlay for a background restart. Default: no-op. */
    @MainThread
    public fun startStream(reason: String): Unit = Unit

    /** Microphone streaming state for the overlay mic button. Default: module has no mic support. */
    public val micStateFlow: Flow<MicState>
        get() = flowOf(MicState.UNAVAILABLE)

    /**
     * Flip the persistent mic setting. Returns true when the change is already effective — applied live
     * to the running stream or no stream is running. Returns false when the running stream must be
     * restarted for the change to take effect (its audio pipeline was set up without the microphone).
     */
    @MainThread
    public suspend fun toggleMic(): Boolean = true

    @MainThread
    public fun recoverError(): Unit = Unit

    /**
     * True while the capture (MediaProjection or USB grabber) is up, for a stream, a local recording, or both.
     * [isStreaming] covers the network side only. Default: a module without local recording captures only to stream.
     */
    public val isCapturing: Flow<Boolean>
        get() = isStreaming

    /** Whether this module can feed a local recording (RecordingController in :recording). Default: no. */
    public val supportsRecording: Boolean
        get() = false

    /**
     * True when [startRecording] needs no activity: the capture is already up, or a MediaProjection consent
     * is cached and reusable (API < 34), or the USB grabber is the source and ready. Default: false.
     */
    @MainThread
    public fun canStartRecordingFromBackground(): Boolean = false

    /**
     * Start a local recording, bringing the capture up when it is not. The module calls
     * RecordingController.markStarting() itself; the outcome is read from RecordingController.state.
     * Without a usable consent the module waits for it the way a stream start does, so call this from
     * the foreground unless [canStartRecordingFromBackground] is true. Default: no-op.
     */
    @MainThread
    public fun startRecording(reason: String): Unit = Unit

    /** Stop the local recording; the capture stays up only while a stream still needs it. Default: no-op. */
    @MainThread
    public fun stopRecording(reason: String): Unit = Unit

    public class StartBlockedException(
        public val moduleId: Id,
        public val importance: Int,
        cause: Throwable
    ) : IllegalStateException(
        "Service start blocked for module $moduleId, importance=$importance: ${cause.javaClass.simpleName}: ${cause.message}",
        cause
    )
}

public fun Throwable.isStreamingModuleStartBlocked(): Boolean =
    when {
        this is StreamingModule.StartBlockedException -> true
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> this is BackgroundServiceStartNotAllowedException
        this is IllegalStateException -> message?.contains("Not allowed to start service", ignoreCase = true) == true
        else -> false
    }
