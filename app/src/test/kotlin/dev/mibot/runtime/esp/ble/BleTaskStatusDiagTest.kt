package dev.mibot.runtime.esp.ble

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BleTaskStatusDiagTest {
    @Test fun theLadderIsOffByDefault() {
        assertFalse(BleTaskStatusDiag.DEFAULT_ENABLED)
        // The v15 path is chosen for every verb while the preference stays at its default.
        assertFalse(BleTaskStatusDiag.ladderEnabled("TASKSTATUS", BleTaskStatusDiag.DEFAULT_ENABLED))
        assertFalse(BleTaskStatusDiag.ladderEnabled("TASKQUERY", BleTaskStatusDiag.DEFAULT_ENABLED))
    }

    @Test fun enablingTheSwitchOnlyAffectsTaskStatus() {
        assertTrue(BleTaskStatusDiag.ladderEnabled("TASKSTATUS", true))
        assertFalse(BleTaskStatusDiag.ladderEnabled("TASKQUERY", true))
        assertFalse(BleTaskStatusDiag.ladderEnabled("TASKSTEP", true))
        assertFalse(BleTaskStatusDiag.ladderEnabled("TASKCOMMIT", true))
    }
}
