package info.dvkr.screenstream.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.os.Build
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import androidx.annotation.RequiresApi
import androidx.appcompat.content.res.AppCompatResources
import info.dvkr.screenstream.R
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

@SuppressLint("ViewConstructor")
@RequiresApi(Build.VERSION_CODES.O)
internal class OverlayView(
    context: Context,
    private val windowManager: WindowManager,
    initialX: Int,
    initialY: Int,
    iconRes: Int,
    contentDescription: CharSequence,
    private val onTap: () -> Unit,
    private val onDragStart: () -> Unit = {},
    private val onDragMove: (centerX: Float, centerY: Float) -> Unit = { _, _ -> },
    // Called on release after a drag: layout x/y plus the bubble's screen-space
    // center, so the service can decide save-position vs. dismiss.
    private val onDragEnd: (x: Int, y: Int, centerX: Float, centerY: Float) -> Unit
) : View(context) {

    internal companion object {
        private const val SIZE_DP = 56F
        private const val ICON_SIZE_DP = 28F
        private const val EDGE_MARGIN_DP = 8F
        private const val DOT_RADIUS_DP = 5F
        private const val DOT_BORDER_DP = 1.5F
        private const val MARK_RADIUS_DP = 8F
        private const val MARK_ICON_DP = 12F
        private const val COLOR_MARK = 0xFF263238.toInt()
        private const val SQRT_HALF = 0.70710677F

        internal const val COLOR_ACTIVE = 0xFF2E7D32.toInt()
        internal const val COLOR_IDLE = 0xFF78909C.toInt()
        // Amber: the capture session is alive but the transport is not carrying media
        // (first connect, or any reconnect attempt). Generic for both modules.
        internal const val COLOR_CONNECTING = 0xFFF9A825.toInt()

        // The record bubble: red while a recording runs, the same amber when the last one ended with an error.
        internal const val COLOR_RECORDING = 0xFFC62828.toInt()
        internal const val COLOR_WARNING = COLOR_CONNECTING

        /** A window coordinate kept on a screen [screenPx] long, for a window [sizePx] long. */
        internal fun clampToScreen(value: Int, screenPx: Int, sizePx: Int): Int =
            value.coerceIn(0, (screenPx - sizePx).coerceAtLeast(0))

        internal fun defaultX(context: Context): Int {
            val density = context.resources.displayMetrics.density
            val sizePx = (SIZE_DP * density).roundToInt()
            val marginPx = (EDGE_MARGIN_DP * density).roundToInt()
            return (context.resources.displayMetrics.widthPixels - sizePx - marginPx).coerceAtLeast(0)
        }

        internal fun defaultY(context: Context): Int {
            val density = context.resources.displayMetrics.density
            val sizePx = (SIZE_DP * density).roundToInt()
            return ((context.resources.displayMetrics.heightPixels - sizePx) / 2).coerceAtLeast(0)
        }

        internal fun defaultMicY(context: Context): Int {
            val density = context.resources.displayMetrics.density
            val sizePx = (SIZE_DP * density).roundToInt()
            val marginPx = (EDGE_MARGIN_DP * density).roundToInt()
            return defaultY(context) + sizePx + marginPx
        }

        internal fun defaultRecY(context: Context): Int {
            val density = context.resources.displayMetrics.density
            val sizePx = (SIZE_DP * density).roundToInt()
            val marginPx = (EDGE_MARGIN_DP * density).roundToInt()
            return defaultMicY(context) + sizePx + marginPx
        }
    }

    private val density = context.resources.displayMetrics.density
    private val sizePx = (SIZE_DP * density).roundToInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    internal val windowLayoutParams: WindowManager.LayoutParams = WindowManager.LayoutParams(
        sizePx,
        sizePx,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        x = initialX.coerceAtLeast(0)
        y = initialY.coerceAtLeast(0)
    }

    private var iconResId: Int = iconRes
    private var iconDrawable = loadIcon(iconRes)

    private fun loadIcon(iconRes: Int) =
        AppCompatResources.getDrawable(context, iconRes)?.mutate()?.apply { setTint(Color.WHITE) }

    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_IDLE
        setShadowLayer(3F * density, 0F, 1.5F * density, 0x66000000)
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5F * density
        color = 0x99FFFFFF.toInt()
    }

    private var dotVisible = false

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_RECORDING
    }

    private val dotBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }

    private var markVisible = false

    private val markPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_MARK
    }

    private val markIcon by lazy(LazyThreadSafetyMode.NONE) { loadIcon(R.drawable.mic_off_24px) }

    private var downRawX = 0F
    private var downRawY = 0F
    private var downX = 0
    private var downY = 0
    private var dragging = false

    // Screen-space center of the bubble (window is gravity TOP|START, so x/y is
    // its top-left in screen coordinates).
    private fun centerX(): Float = windowLayoutParams.x + sizePx / 2F
    private fun centerY(): Float = windowLayoutParams.y + sizePx / 2F

    init {
        setLayerType(LAYER_TYPE_SOFTWARE, null) // Required for Paint.setShadowLayer on shapes
        this.contentDescription = contentDescription
    }

    internal fun setAppearance(fillColor: Int, iconRes: Int) {
        if (fillPaint.color == fillColor && iconResId == iconRes) return
        fillPaint.color = fillColor
        if (iconResId != iconRes) {
            iconResId = iconRes
            iconDrawable = loadIcon(iconRes)
        }
        invalidate()
    }

    /** A red dot with a white border on the bubble's top right; the fill, icon and content description stay. */
    internal fun setDotVisible(visible: Boolean) {
        if (dotVisible == visible) return
        dotVisible = visible
        invalidate()
    }

    /** A crossed-out microphone on a dark disc with a white border, on the bubble's bottom right; [description] is set either way. */
    internal fun setNoSoundMark(visible: Boolean, description: CharSequence) {
        contentDescription = description
        if (markVisible == visible) return
        markVisible = visible
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2F
        val cy = height / 2F
        val radius = min(width, height) / 2F - 3F * density
        canvas.drawCircle(cx, cy, radius, fillPaint)
        canvas.drawCircle(cx, cy, radius, strokePaint)
        iconDrawable?.let { icon ->
            val halfIcon = (ICON_SIZE_DP * density / 2F).roundToInt()
            icon.setBounds(
                (cx - halfIcon).roundToInt(),
                (cy - halfIcon).roundToInt(),
                (cx + halfIcon).roundToInt(),
                (cy + halfIcon).roundToInt()
            )
            icon.draw(canvas)
        }
        if (dotVisible) {
            // On the bubble's edge at 45°, which keeps the whole dot inside the window.
            val offset = radius * SQRT_HALF
            val dotRadius = DOT_RADIUS_DP * density
            canvas.drawCircle(cx + offset, cy - offset, dotRadius + DOT_BORDER_DP * density, dotBorderPaint)
            canvas.drawCircle(cx + offset, cy - offset, dotRadius, dotPaint)
        }
        if (markVisible) {
            // Same 45° as the dot, in the bottom corner; the whole mark stays inside the window.
            val offset = radius * SQRT_HALF
            val markRadius = MARK_RADIUS_DP * density
            canvas.drawCircle(cx + offset, cy + offset, markRadius + DOT_BORDER_DP * density, dotBorderPaint)
            canvas.drawCircle(cx + offset, cy + offset, markRadius, markPaint)
            markIcon?.let { icon ->
                val halfIcon = MARK_ICON_DP * density / 2F
                icon.setBounds(
                    (cx + offset - halfIcon).roundToInt(),
                    (cy + offset - halfIcon).roundToInt(),
                    (cx + offset + halfIcon).roundToInt(),
                    (cy + offset + halfIcon).roundToInt()
                )
                icon.draw(canvas)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downRawX = event.rawX
                downRawY = event.rawY
                // The stored position can lie beyond the screen (saved in the other orientation); the system shows
                // the bubble at the edge then. The drag starts from where the bubble is, not from the stored value,
                // or the bubble would stay behind the finger by the difference.
                windowLayoutParams.x = clampToScreen(windowLayoutParams.x, resources.displayMetrics.widthPixels, sizePx)
                windowLayoutParams.y = clampToScreen(windowLayoutParams.y, resources.displayMetrics.heightPixels, sizePx)
                downX = windowLayoutParams.x
                downY = windowLayoutParams.y
                dragging = false
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val dx = event.rawX - downRawX
                val dy = event.rawY - downRawY
                if (dragging.not() && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                    dragging = true
                    onDragStart.invoke()
                }
                if (dragging) {
                    windowLayoutParams.x = clampToScreen((downX + dx).roundToInt(), resources.displayMetrics.widthPixels, sizePx)
                    windowLayoutParams.y = clampToScreen((downY + dy).roundToInt(), resources.displayMetrics.heightPixels, sizePx)
                    runCatching { windowManager.updateViewLayout(this, windowLayoutParams) }
                    onDragMove.invoke(centerX(), centerY())
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                if (dragging) onDragEnd.invoke(windowLayoutParams.x, windowLayoutParams.y, centerX(), centerY())
                else performClick()
                dragging = false
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                if (dragging) onDragEnd.invoke(windowLayoutParams.x, windowLayoutParams.y, centerX(), centerY())
                dragging = false
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        onTap.invoke()
        return true
    }
}
