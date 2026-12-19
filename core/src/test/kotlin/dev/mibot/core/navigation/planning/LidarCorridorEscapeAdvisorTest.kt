package dev.mibot.core.navigation.planning

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LidarCorridorEscapeAdvisorTest {

    @Test
    fun returnsClearWhenFrontIsOpen() {
        val plan = LidarCorridorEscapeAdvisor.advise(
            mapOf("front" to 600, "left" to 400, "right" to 400, "back" to 500),
        )
        assertEquals(EscapeStrategy.CLEAR_NO_ESCAPE, plan.strategy)
        assertEquals(0, plan.backoutCm)
        assertEquals(0, plan.turnDeg)
    }

    @Test
    fun rotatesInPlaceTowardWidestOpenSectorWhenClearanceAllows() {
        val plan = LidarCorridorEscapeAdvisor.advise(
            mapOf(
                "front" to 190,
                "front_left" to 320,
                "left" to 950,
                "back_left" to 500,
                "back" to 450,
                "back_right" to 420,
                "right" to 380,
                "front_right" to 210,
            ),
        )
        assertEquals(EscapeStrategy.ROTATE_IN_PLACE_TO_OPEN, plan.strategy)
        assertEquals(0, plan.backoutCm)
        assertEquals(90, plan.turnDeg)
        assertEquals("left", plan.targetSector)
    }

    @Test
    fun backsOutThenTurnsInNarrowChairLegTrap() {
        val plan = LidarCorridorEscapeAdvisor.advise(
            mapOf(
                "front" to 140,
                "left" to 130,
                "right" to 145,
                "back" to 700,
                "back_right" to 620,
            ),
        )
        assertEquals(EscapeStrategy.BACK_OUT_THEN_TURN, plan.strategy)
        assertTrue(plan.backoutCm in -16..-8)
        assertTrue(plan.turnDeg != 0)
    }

    @Test
    fun holdsStopWhenBoxedInOnAllSides() {
        val plan = LidarCorridorEscapeAdvisor.advise(
            mapOf(
                "front" to 140,
                "left" to 120,
                "right" to 130,
                "back" to 150,
            ),
        )
        assertEquals(EscapeStrategy.TRAPPED_HOLD_STOP, plan.strategy)
        assertEquals(0, plan.backoutCm)
        assertEquals(0, plan.turnDeg)
        assertNull(plan.targetSector)
        assertTrue(plan.summary.contains("保持停机"))
    }
}
