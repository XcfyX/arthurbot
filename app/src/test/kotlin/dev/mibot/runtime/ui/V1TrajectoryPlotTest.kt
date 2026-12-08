package dev.mibot.runtime.ui

import dev.mibot.core.link.EspFiniteGoal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class V1TrajectoryPlotTest {
    @Test fun previewMoveAndTurnUseSameAxesAsWindows() {
        val path = v1ExpectedTaskPath(listOf(
            EspFiniteGoal.Step.Move(1000, 60),
            EspFiniteGoal.Step.Turn(90),
            EspFiniteGoal.Step.Move(500, 60),
        ))
        assertEquals(0.0, path[1].xCm, 1e-6)
        assertEquals(100.0, path[1].forwardCm, 1e-6)
        assertEquals(-50.0, path.last().xCm, 1e-6)
        assertEquals(100.0, path.last().forwardCm, 1e-6)
    }

    @Test fun arcIsContinuousAndDoesNotBecomeAStraightLine() {
        val path = v1ExpectedTaskPath(listOf(EspFiniteGoal.Step.Arc(400, 90, 60)))
        assertTrue(path.size > 10)
        assertTrue(path.last().xCm < -30.0)
        assertTrue(path.last().forwardCm > 30.0)
    }

    @Test fun manualPredictionRequiresFreshValidPointsAndYawRate() {
        val from = V1TrailPoint(1, 0.0, 0.0, 0.0, 1_000, false, true)
        val to = V1TrailPoint(2, 100.0, 0.0, 0.0, 2_000, false, false)
        val predicted = v1PredictManualTail(listOf(from, to), 0.0)
        assertEquals(9, predicted.size)
        assertEquals(30.0, predicted.last().forwardCm, 1e-5)
        assertTrue(v1PredictManualTail(listOf(from, to.copy(breakBefore = true)), 0.0).isEmpty())
        assertTrue(v1PredictManualTail(listOf(from, to), null).isEmpty())
    }
}
