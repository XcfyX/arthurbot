package dev.mibot.core.link

import dev.mibot.core.link.EspFiniteGoal.Step
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EspFiniteGoalTest {
    @Test fun commandsAndIndependentArcSigns() {
        assertEquals("MOVE -500 60 42", EspFiniteGoal.encode(42, listOf(Step.Move(-500, 60))))
        assertEquals("ROT -90 42", EspFiniteGoal.encode(42, listOf(Step.Turn(-90))))
        assertEquals("ARC 400 -90 -60 42", EspFiniteGoal.encode(42, listOf(Step.Arc(400, -90, -60))))
        assertEquals("TASK 42 3 M300/60 T-90 A400/90/60", EspFiniteGoal.encode(42,
            listOf(Step.Move(300, 60), Step.Turn(-90), Step.Arc(400, 90, 60))))
        assertEquals("TASK 42 2 M300/60 A400/90/-60", EspFiniteGoal.encode(42,
            listOf(Step.Move(300, 60), Step.Arc(400, 90, -60))))
    }

    @Test fun acceptsSixteenButRejectsOverlongPlan() {
        val sixteen = List(16) { if (it % 2 == 0) Step.Turn(45) else Step.Move(100, 60) }
        val encoded = EspFiniteGoal.encode(42, sixteen)
        assertEquals(16, encoded?.split(" ")?.get(2)?.toInt())
        assertNull(EspFiniteGoal.encode(42, List(17) { Step.Turn(45) }))
        assertNull(EspFiniteGoal.encode(42, List(16) { Step.Move(3_000, 60) }))
        assertEquals(26_500L, EspFiniteGoal.budgetMs(listOf(Step.Move(1_000, 60))))
    }

    @Test fun rejectsOutOfRangeAndConvertsArcLength() {
        assertNull(EspFiniteGoal.encode(0, listOf(Step.Turn(90))))
        assertNull(EspFiniteGoal.encode(1, listOf(Step.Move(9, 60))))
        assertEquals("TASK 1 2 M1/60 T90", EspFiniteGoal.encode(1, listOf(Step.Move(1, 60), Step.Turn(90))))
        assertNull(EspFiniteGoal.encode(1, listOf(Step.Turn(360))))
        assertNull(EspFiniteGoal.encode(1, List(17) { Step.Turn(90) }))
        assertEquals(90, EspFiniteGoal.arcDegrees(400, 628, true))
        assertEquals(-90, EspFiniteGoal.arcDegrees(400, 628, false))
        assertNull(EspFiniteGoal.arcDegrees(400, 1, true))
    }
}
