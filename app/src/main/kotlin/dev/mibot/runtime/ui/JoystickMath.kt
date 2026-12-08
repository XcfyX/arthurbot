package dev.mibot.runtime.ui

import kotlin.math.abs

/**
 * Pure pointer → drive mapping shared by the local and remote virtual joysticks.
 *
 * The pads are drawn around the canvas centre (`DrawScope.center`), so the touch origin must be
 * that same centre. The old mapping used `min(width, height) / 2` for **both** axes: in a
 * landscape pane (wider than tall) touching the visible centre produced `x = (width/2 - r) / r`
 * well above 1.0, saturated to +1.0, and sent a full-speed right turn. The vertical radius is
 * still the short side; only the origin is the real centre.
 */
internal object JoystickMath {
    const val DEAD_ZONE = .18f

    /** Normalized press in -1..1: [x] right, [y] forward. */
    data class Press(val x: Float, val y: Float) {
        val magnitude: Float get() = maxOf(abs(x), abs(y))
        val inDeadZone: Boolean get() = magnitude < DEAD_ZONE
    }

    /** Radius of the visible pad inside a canvas of [width] × [height]. */
    fun radius(width: Float, height: Float): Float = minOf(width, height) / 2f

    /**
     * Touch position → normalized press. Outside the pad is clamped, never wrapped, so an
     * accidental touch on the empty part of a wide pane cannot invert direction.
     */
    fun press(x: Float, y: Float, width: Float, height: Float): Press {
        val r = radius(width, height)
        if (r <= 0f || width <= 0f || height <= 0f) return Press(0f, 0f)
        val nx = ((x - width / 2f) / r).coerceIn(-1f, 1f)
        val ny = ((height / 2f - y) / r).coerceIn(-1f, 1f)
        return Press(nx, ny)
    }

    /** Normalized press → (left, right) PWM. Each side stays within ±[speed]. */
    fun drive(x: Float, y: Float, speed: Int): Pair<Int, Int> {
        val left = ((y + x).coerceIn(-1f, 1f) * speed).toInt()
        val right = ((y - x).coerceIn(-1f, 1f) * speed).toInt()
        return left to right
    }
}
