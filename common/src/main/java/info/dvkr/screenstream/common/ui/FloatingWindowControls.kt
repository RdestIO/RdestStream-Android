package info.dvkr.screenstream.common.ui

/**
 * Whether a floating window's controls are in view. Every picture state brings them back. With a picture they hide
 * [TIMEOUT_MS] after the last touch and a tap toggles them; without one they stay.
 *
 * A `true` result asks for [hideNow] in [TIMEOUT_MS], in place of any hide asked for earlier; after `false` none is due.
 */
public class FloatingWindowControls {

    public var visible: Boolean = true
        private set

    public var hasPicture: Boolean = false
        private set

    public fun setPicture(present: Boolean): Boolean {
        hasPicture = present
        visible = true
        return present
    }

    /** Without a picture a tap changes nothing here. */
    public fun tap(): Boolean {
        if (hasPicture.not()) return false
        visible = visible.not()
        return visible
    }

    /** Controls in view count from the gesture's end; hidden ones stay hidden. */
    public fun gestureEnded(): Boolean = visible && hasPicture

    /** The timed hide; during a gesture it waits for [gestureEnded]. */
    public fun hideNow(gestureActive: Boolean) {
        if (hasPicture && gestureActive.not()) visible = false
    }

    public companion object {
        public const val TIMEOUT_MS: Long = 3_000L
    }
}
