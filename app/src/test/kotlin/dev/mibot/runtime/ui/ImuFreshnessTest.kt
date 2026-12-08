package dev.mibot.runtime.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ImuFreshnessTest {
    @Test fun onlyValidRecentSamplesAreUsable() {
        assertTrue(isFreshImuSample(true, 0L))
        assertTrue(isFreshImuSample(true, 2_000L))
        assertFalse(isFreshImuSample(true, 2_001L))
        assertFalse(isFreshImuSample(true, null))
        assertFalse(isFreshImuSample(false, 10L))
        assertFalse(isFreshImuSample(true, -1L))
    }
}
