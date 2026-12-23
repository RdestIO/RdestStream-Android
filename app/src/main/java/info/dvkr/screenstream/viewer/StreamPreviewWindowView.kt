package info.dvkr.screenstream.viewer

import android.annotation.SuppressLint
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.annotation.RequiresApi
import info.dvkr.screenstream.R
import info.dvkr.screenstream.common.settings.AppSettings
import info.dvkr.screenstream.common.ui.FloatingWindowCorner
import info.dvkr.screenstream.common.ui.FloatingWindowPlace
import info.dvkr.screenstream.overlay.FloatingWindowFrame
import kotlin.math.roundToInt

internal object StreamPreviewWindowPlacement {
    val CORNER: FloatingWindowCorner = FloatingWindowCorner.TOP_START

    /** Free on both full screens: their controls sit along the top, at the bottom end and (the grabber's) at the bottom centre. */
    val OVER_FULL_SCREEN_CORNER: FloatingWindowCorner = FloatingWindowCorner.BOTTOM_START
    const val DEFAULT_ASPECT_RATIO: Float = 16F / 9F
    const val WINDOW_TITLE: String = "StreamPreviewWindow"

    /** Null when the window was never placed, or when its place was saved without the area it counts in: it then opens as never placed. */
    fun savedPlace(settings: AppSettings.Data): FloatingWindowPlace? = with(settings) {
        if (streamPreviewWindowWidth <= 0 || streamPreviewWindowAreaWidth <= 0 || streamPreviewWindowAreaHeight <= 0) null
        else FloatingWindowPlace(streamPreviewWindowX, streamPreviewWindowY, streamPreviewWindowWidth, streamPreviewWindowAreaWidth, streamPreviewWindowAreaHeight)
    }

    /** Where a window never placed opens: [OVER_FULL_SCREEN_CORNER] when it appears over a full screen. */
    fun cornerFor(overFullScreen: Boolean): FloatingWindowCorner = if (overFullScreen) OVER_FULL_SCREEN_CORNER else CORNER

    fun withPlace(settings: AppSettings.Data, place: FloatingWindowPlace): AppSettings.Data = settings.copy(
        streamPreviewWindowX = place.x,
        streamPreviewWindowY = place.y,
        streamPreviewWindowWidth = place.width,
        streamPreviewWindowAreaWidth = place.areaWidth,
        streamPreviewWindowAreaHeight = place.areaHeight
    )
}

/**
 * The corner of a stream window never placed: [StreamPreviewWindowPlacement.cornerFor] when it is asked for, and
 * [StreamPreviewWindowPlacement.CORNER] from the moment the app's last open full screen closes. No full screen open yet, as in the
 * activity's first frame, is not that moment. Main thread.
 */
internal class StreamPreviewWindowCorner {
    private var fullScreenWasOpen = false

    var corner: FloatingWindowCorner = StreamPreviewWindowPlacement.CORNER
        private set

    fun windowAsked(overFullScreen: Boolean) {
        corner = StreamPreviewWindowPlacement.cornerFor(overFullScreen)
    }

    /** True when the last open full screen has just closed: a window never placed takes [corner]. */
    fun fullScreenOpen(open: Boolean): Boolean {
        val closed = fullScreenWasOpen && open.not()
        fullScreenWasOpen = open
        if (closed) corner = StreamPreviewWindowPlacement.CORNER
        return closed
    }
}

/** When the stream's floating window is on screen, and when its service may end. */
internal object StreamPreviewWindowRules {

    /** "Window" opens one for an open preview that the full screen does not show. */
    fun opens(ui: PreviewUi?, fullScreen: Boolean): Boolean = ui != null && ui.phase !is PreviewPhase.Closed && fullScreen.not()

    /**
     * An open window stays while the preview, or its close message, is open and the full screen does not take over. While its "Full
     * screen" is [expanding], the full screen takes over only once it has a surface.
     */
    fun stays(ui: PreviewUi?, fullScreen: Boolean, expanding: Boolean = false): Boolean = ui != null && (fullScreen.not() || expanding)

    /** The full screen has a surface: one of [surfaces] that was not attached [before] and is not the [window]'s own. */
    fun fullScreenAttached(before: Set<Surface>, surfaces: Set<Surface>, window: Surface?): Boolean = surfaces.any { it !in before && it !== window }

    /** The stream's full screen gives way to the grabber's: the preview goes on in the window if one can show it; with none it closes. */
    fun keepsPlayingAfterFullScreen(ui: PreviewUi?, windowPossible: Boolean): Boolean =
        windowPossible && ui != null && ui.phase !is PreviewPhase.Closed

    /** The service ends with the preview; a window that shows the close message keeps it until the message goes. */
    fun serviceEnds(ui: PreviewUi?, windowShown: Boolean): Boolean = ui == null || (ui.phase is PreviewPhase.Closed && windowShown.not())

    /**
     * The window covers its surface until the player has [drawn] a frame to it: the last frame of a preview that stopped or reconnects
     * before the window opened was drawn to another surface, and a playing look comes before the window's first frame.
     */
    fun covered(look: PreviewLook, drawn: Boolean, surfaceFailed: Boolean): Boolean = look.picture.not() || drawn.not() || surfaceFailed

    /** The window's controls come back when what it shows changes; a change of the sound button alone leaves them as they are. */
    fun controlsComeBack(shown: PreviewLook?, next: PreviewLook): Boolean = shown?.copy(sound = next.sound) != next
}

/**
 * The stream preview in a floating window over other apps ([FloatingWindowFrame]), the second host of [StreamPreviewController]'s player
 * after the full screen: it only shows a surface of its own to the player. The SurfaceView stays for the window's whole life, since the
 * player holds its first frame back until a surface is attached; until the player has drawn a frame of this preview to it, or while the
 * player cannot draw to it, a black cover hides it. The window takes the picture's shape, 16:9 until the first frame, keeps the place
 * the user left it at, and has a sound button.
 *
 * Main thread only.
 */
@SuppressLint("ViewConstructor")
@RequiresApi(Build.VERSION_CODES.O)
internal class StreamPreviewWindowView(
    context: Context,
    windowManager: WindowManager,
    savedPlace: FloatingWindowPlace?,
    initialCorner: FloatingWindowCorner,
    private val listener: Listener
) : FloatingWindowFrame(
    context = context,
    windowManager = windowManager,
    windowTitle = StreamPreviewWindowPlacement.WINDOW_TITLE,
    savedPlace = savedPlace,
    initialCorner = initialCorner,
    defaultAspectRatio = StreamPreviewWindowPlacement.DEFAULT_ASPECT_RATIO,
    frameListener = listener
) {

    internal interface Listener : FrameListener {
        fun onSurfaceCreated(surface: Surface)
        fun onSurfaceDestroyed(surface: Surface)
        fun onSound()
    }

    private companion object {
        private const val DISABLED_ALPHA = 0.4F
    }

    private data class Shown(val look: PreviewLook, val videoWidth: Int, val videoHeight: Int, val surfaceFailed: Boolean, val drawn: Boolean)

    private var shown: Shown? = null

    private val surfaceView = SurfaceView(context).apply {
        holder.addCallback(object : SurfaceHolder.Callback {
            // A new surface has nothing drawn on it yet.
            override fun surfaceCreated(holder: SurfaceHolder) {
                shown = shown?.copy(drawn = false)
                showPicture()
                listener.onSurfaceCreated(holder.surface)
            }

            // The player reads the surface's size on every frame.
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

            // The player lets go of the surface before this returns.
            override fun surfaceDestroyed(holder: SurfaceHolder) = listener.onSurfaceDestroyed(holder.surface)
        })
    }

    // Drawn by the window over the SurfaceView's hole.
    private val cover = View(context).apply { setBackgroundColor(Color.BLACK) }

    private val progress = ProgressBar(context).apply {
        isIndeterminate = true
        indeterminateTintList = ColorStateList.valueOf(Color.WHITE)
    }

    private val status = TextView(context).apply {
        setTextColor(Color.WHITE)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13F)
        gravity = Gravity.CENTER
        maxLines = 4
        ellipsize = TextUtils.TruncateAt.END
        val padding = (6 * density).roundToInt()
        setPadding(padding * 2, padding, padding * 2, padding)
        background = GradientDrawable().apply {
            cornerRadius = 4 * density
            setColor(0x99000000.toInt())
        }
    }

    // Stays clickable while it cannot switch, so a tap on it ends like any tap on a control and changes nothing; TalkBack reads it disabled.
    private val sound: ImageView = addControl(R.drawable.volume_off_24px, SoundButton.UNAVAILABLE.description, Gravity.BOTTOM or Gravity.START) {
        listener.onSound()
    }

    private var soundEnabled = false

    init {
        val match = FrameLayout.LayoutParams.MATCH_PARENT
        pictureLayer.addView(surfaceView, FrameLayout.LayoutParams(match, match))
        pictureLayer.addView(cover, FrameLayout.LayoutParams(match, match))
        val center = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val progressSize = (28 * density).roundToInt()
            addView(progress, LinearLayout.LayoutParams(progressSize, progressSize))
            addView(status, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = (8 * density).roundToInt()
            })
            val padding = (12 * density).roundToInt()
            setPadding(padding, 0, padding, 0)
        }
        pictureLayer.addView(center, FrameLayout.LayoutParams(match, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER))
        sound.imageTintList = ColorStateList.valueOf(Color.WHITE)
        sound.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.isEnabled = soundEnabled
                if (soundEnabled.not()) {
                    info.isClickable = false
                    info.removeAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_CLICK)
                }
            }
        }
        render(PreviewLook(picture = false, progress = true, status = PreviewStatus.Connecting, autoHideControls = false, sound = SoundButton.UNAVAILABLE), 0, 0, false, false)
    }

    /**
     * Shows the open preview as [look] says: [videoWidth] x [videoHeight] from its first frame on, 0 before; [surfaceFailed] when the
     * player cannot draw to this window's surface; [drawn] once it has drawn a frame to it. The controls come back on a change of what it
     * shows, not of the sound button or the picture's size, and hide again only over a playing picture.
     */
    internal fun render(look: PreviewLook, videoWidth: Int, videoHeight: Int, surfaceFailed: Boolean, drawn: Boolean) {
        val previous = shown
        val next = Shown(look, videoWidth, videoHeight, surfaceFailed, drawn)
        if (next == previous) return
        shown = next

        if (videoWidth > 0 && videoHeight > 0) setAspectRatio(videoWidth / videoHeight.toFloat())
        showPicture()
        progress.visibility = if (look.progress && surfaceFailed.not()) VISIBLE else GONE
        val text = statusText(look.status, surfaceFailed)
        status.text = text
        status.visibility = if (text == null) GONE else VISIBLE

        sound.setImageResource(if (look.sound == SoundButton.ON) R.drawable.volume_up_24px else R.drawable.volume_off_24px)
        sound.contentDescription = context.getString(look.sound.description)
        sound.alpha = if (look.sound.enabled) 1F else DISABLED_ALPHA
        soundEnabled = look.sound.enabled

        val controlsBack = previous == null || surfaceFailed != previous.surfaceFailed || StreamPreviewWindowRules.controlsComeBack(previous.look, look)
        if (controlsBack) setPicturePresent(look.autoHideControls)
        // Unlike the full screen, the window does not keep the screen on: it may sit over another app for hours.
    }

    private fun showPicture() {
        val current = shown ?: return
        cover.visibility = if (StreamPreviewWindowRules.covered(current.look, current.drawn, current.surfaceFailed)) VISIBLE else GONE
    }

    private fun statusText(status: PreviewStatus?, surfaceFailed: Boolean): String? = when {
        surfaceFailed -> context.getString(R.string.app_preview_unavailable)
        else -> status?.text?.let { if (it.codec != null) context.getString(it.id, it.codec) else context.getString(it.id) }
    }
}
