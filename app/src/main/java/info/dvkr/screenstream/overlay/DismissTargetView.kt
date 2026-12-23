package info.dvkr.screenstream.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import androidx.annotation.RequiresApi
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * The "drag here to close" target shown at the bottom-center while a floating
 * button is being dragged — a dark circle with an X that grows and turns red
 * when the bubble is over it (Signal/Messenger chat-head style).
 */
@SuppressLint("ViewConstructor")
@RequiresApi(Build.VERSION_CODES.O)
internal class DismissTargetView(context: Context) : View(context) {

    internal companion object {
        private const val WINDOW_DP = 140F      // window big enough for the enlarged active circle
        private const val RADIUS_DP = 30F       // idle circle radius
        private const val RADIUS_ACTIVE_DP = 38F
        private const val BOTTOM_MARGIN_DP = 48F // from the screen bottom to the window bottom
        private const val SNAP_EXTRA_DP = 24F    // grab tolerance beyond the active radius
    }

    private val density = context.resources.displayMetrics.density
    private val windowPx = (WINDOW_DP * density).roundToInt()
    private val bottomMarginPx = (BOTTOM_MARGIN_DP * density).roundToInt()

    private var active = false

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 3F * density
        strokeCap = Paint.Cap.ROUND
    }

    internal val windowLayoutParams: WindowManager.LayoutParams = WindowManager.LayoutParams(
        windowPx,
        windowPx,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE, // never steals touch from the dragged bubble
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        y = bottomMarginPx
    }

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null)
    }

    /** Screen-space center of the target, for the service's overlap test. */
    internal fun centerX(): Float = context.resources.displayMetrics.widthPixels / 2F

    internal fun centerY(): Float =
        context.resources.displayMetrics.heightPixels - bottomMarginPx - windowPx / 2F

    /** Radius within which a bubble center counts as "over" the target. */
    internal fun snapRadius(): Float = (RADIUS_ACTIVE_DP + SNAP_EXTRA_DP) * density

    /** Reports whether the bubble center is over the target, updating the highlight. */
    internal fun updateForBubble(bubbleCenterX: Float, bubbleCenterY: Float): Boolean {
        val over = hypot(bubbleCenterX - centerX(), bubbleCenterY - centerY()) <= snapRadius()
        if (over != active) {
            active = over
            invalidate()
        }
        return over
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2F
        val cy = height / 2F
        val radius = (if (active) RADIUS_ACTIVE_DP else RADIUS_DP) * density
        fillPaint.color = if (active) 0xE6E53935.toInt() else 0xCC37474F.toInt()
        canvas.drawCircle(cx, cy, radius, fillPaint)
        val arm = radius * 0.42F
        canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, xPaint)
        canvas.drawLine(cx + arm, cy - arm, cx - arm, cy + arm, xPaint)
    }
}
