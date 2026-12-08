package dev.mibot.core

import dev.mibot.core.control.ConsoleRequestGate as Gate
import dev.mibot.core.state.*
import org.junit.Assert.*
import org.junit.Test

class ConsoleRequestGateTest {
    @Test fun stopAlwaysWorksEvenBackgroundPreparingBusyAndOversized() {
        val busy = WorldState(task = TaskInfo(currentTask = "inference"))
        assertEquals(Gate.Result.STOP, Gate.evaluate("x".repeat(300) + " STOP", busy, true, false, true, false))
    }
    @Test fun requestedLocalServiceNeverFallsBackToMockSilently() {
        assertEquals(Gate.Result.PREPARING, Gate.evaluate("你好", WorldState(), true, false, true))
        assertEquals(Gate.Result.LOCAL_UNAVAILABLE, Gate.evaluate("你好", WorldState(), true, false, false))
        assertEquals(Gate.Result.ALLOW, Gate.evaluate("你好", WorldState(), false, false, false))
    }
    @Test fun deterministicBatteryStillWorksWithoutReadyBrain() {
        assertEquals(Gate.Result.ALLOW, Gate.evaluate("电量多少", WorldState(task = TaskInfo(currentTask = "old")), true, false, true))
    }
    @Test fun blankOverlongBackgroundAndBusyHaveDistinctOutcomes() {
        assertEquals(Gate.Result.EMPTY, Gate.evaluate(" ", WorldState(), false, false, false))
        assertEquals(Gate.Result.TOO_LONG, Gate.evaluate("x".repeat(241), WorldState(), false, false, false))
        assertEquals(Gate.Result.BACKGROUND, Gate.evaluate("你好", WorldState(), false, false, false, false))
        assertEquals(Gate.Result.BUSY, Gate.evaluate("你好", WorldState(task = TaskInfo(currentTask = "old")), true, true, false))
    }
}
