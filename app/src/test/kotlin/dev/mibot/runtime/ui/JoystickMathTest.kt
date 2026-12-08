package dev.mibot.runtime.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B6a-02: the pad is drawn around the canvas centre, so the pointer origin must be the canvas
 * centre too. A landscape pane is wider than it is tall; using the smaller side as the x origin
 * saturated the visual centre to +1.0 and commanded a full-speed turn.
 */
class JoystickMathTest {
    private val landscapeWidth = 400f
    private val landscapeHeight = 200f
    private val landscapeRadius = 100f

    private fun press(x: Float, y: Float) = JoystickMath.press(x, y, landscapeWidth, landscapeHeight)

    private fun drive(x: Float, y: Float, speed: Int = 120) = JoystickMath.drive(x, y, speed)

    @Test fun visibleCentreIsNeutralInLandscape() {
        val p = press(landscapeWidth / 2, landscapeHeight / 2)
        assertEquals(0f, p.x, 1e-6f)
        assertEquals(0f, p.y, 1e-6f)
        assertEquals(0 to 0, drive(p.x, p.y))
    }

    @Test fun landscapeEdgeDirectionsFollowTheVisiblePad() {
        // Top edge is ahead on the visible canvas, not offset by the short side.
        val top = press(landscapeWidth / 2, 0f)
        assertEquals(0f, top.x, 1e-6f)
        assertEquals(1f, top.y, 1e-6f)
        assertEquals(120 to 120, drive(top.x, top.y))

        val bottom = press(landscapeWidth / 2, landscapeHeight)
        assertEquals(0f, bottom.x, 1e-6f)
        assertEquals(-1f, bottom.y, 1e-6f)
        assertEquals(-120 to -120, drive(bottom.x, bottom.y))

        // Right edge is the right half of the wide canvas: centre + radius.
        val right = press(landscapeWidth / 2 + landscapeRadius, landscapeHeight / 2)
        assertEquals(1f, right.x, 1e-6f)
        assertEquals(0f, right.y, 1e-6f)
        assertEquals(120 to -120, drive(right.x, right.y))

        val left = press(landscapeWidth / 2 - landscapeRadius, landscapeHeight / 2)
        assertEquals(-1f, left.x, 1e-6f)
        assertEquals(0f, left.y, 1e-6f)
        assertEquals(-120 to 120, drive(left.x, left.y))
    }

    @Test fun portraitPadUsesItsOwnCentreAndRadius() {
        // 200 wide × 400 tall: radius = 100 (the narrow side), centre = (100, 200).
        val centre = JoystickMath.press(100f, 200f, 200f, 400f)
        assertEquals(0f, centre.x, 1e-6f)
        assertEquals(0f, centre.y, 1e-6f)
        val top = JoystickMath.press(100f, 50f, 200f, 400f)
        assertEquals(0f, top.x, 1e-6f)
        assertEquals(1f, top.y, 1e-6f)
    }

    @Test fun pressOutsideThePadIsClampedInsteadOfWrapping() {
        val corner = press(landscapeWidth, 0f)
        assertEquals(1f, corner.x, 1e-6f)
        assertEquals(1f, corner.y, 1e-6f)
        val opposite = press(0f, landscapeHeight)
        assertEquals(-1f, opposite.x, 1e-6f)
        assertEquals(-1f, opposite.y, 1e-6f)
    }

    @Test fun anyPressStaysInsideTheSpeedCeiling() {
        val corners = listOf(
            0f to 0f, landscapeWidth to 0f, 0f to landscapeHeight, landscapeWidth to landscapeHeight,
        )
        corners.forEach { (x, y) ->
            val p = press(x, y)
            val (left, right) = drive(p.x, p.y, 255)
            assertTrue("left=$left", left in -255..255)
            assertTrue("right=$right", right in -255..255)
        }
    }

    @Test fun deadZoneCoversTheCentre() {
        val p = press(landscapeWidth / 2 + 10f, landscapeHeight / 2)
        assertTrue(p.inDeadZone)
        val live = press(landscapeWidth / 2 + 60f, landscapeHeight / 2)
        assertTrue(!live.inDeadZone)
    }

    @Test fun zeroSizedCanvasDoesNotDivideByZero() {
        val p = JoystickMath.press(10f, 10f, 0f, 0f)
        assertEquals(0f, p.x, 1e-6f)
        assertEquals(0f, p.y, 1e-6f)
    }
}
