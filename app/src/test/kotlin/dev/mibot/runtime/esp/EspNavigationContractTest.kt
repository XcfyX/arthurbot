package dev.mibot.runtime.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EspNavigationContractTest {
    @Test fun reportsRealSampleAgeRatherThanArrivalTime() {
        assertEquals(285L, EspNavigationClock.conservativeAgeMs(1200, 1000, 200, 85))
        assertNull(EspNavigationClock.conservativeAgeMs(1200, 1000, 0, 85))
        assertNull(EspNavigationClock.conservativeAgeMs(0, 1000, 0, 85))
        assertNull(EspNavigationClock.conservativeAgeMs(1200, 1000, 200, -1))
    }

    @Test fun handlesFirmwareMillisWrapWithoutInventingFreshness() {
        assertEquals(38L, EspNavigationClock.conservativeAgeMs(0x10, 0xfffffff0L, 32, 6))
        assertNull(EspNavigationClock.conservativeAgeMs(0x10, 0xfffffff0L, 31, 6))
    }

    @Test fun extractsIdFromSingleAndMultiStepFiniteGoalGrammar() {
        assertEquals(5, EspTaskSubmission.parseId("MOVE 100 60 5"))
        assertEquals(6, EspTaskSubmission.parseId("ROT -90 6"))
        assertEquals(7, EspTaskSubmission.parseId("ARC 500 90 60 7"))
        assertEquals(8, EspTaskSubmission.parseId("TASK 8 2 M100/60 T-90"))
        assertNull(EspTaskSubmission.parseId("MOVE 100 60 nope"))
        assertNull(EspTaskSubmission.parseId("STOP"))
    }
}
