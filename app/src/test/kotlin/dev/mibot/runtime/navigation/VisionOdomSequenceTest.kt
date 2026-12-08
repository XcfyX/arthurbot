package dev.mibot.runtime.navigation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class VisionOdomSequenceTest {
    @Test fun repeatedSampleCannotBecomeNewAcrossWifiBle() {
        val s = VisionOdomSequence()
        assertTrue(s.accept(27, 1, 100))
        assertFalse(s.accept(27, 1, 100))
        assertFalse(s.accept(27, 1, 90))
        assertTrue(s.accept(27, 1, 120))
        assertFalse(s.accept(27, 1, 110))
    }

    @Test fun bootOrOriginResetCreatesNewEpoch() {
        val s = VisionOdomSequence()
        assertTrue(s.accept(27, 1, 500))
        assertTrue(s.accept(27, 2, 3))
        assertTrue(s.accept(28, 2, 3))
        assertFalse(s.accept(28, 2, 3))
    }

    @Test fun unsignedTickWrapAcceptedButBackwardJumpRejected() {
        val s = VisionOdomSequence()
        assertTrue(s.accept(29, 1, 0xfffffffeL))
        assertTrue(s.accept(29, 1, 2L))
        assertFalse(s.accept(29, 1, 0xffffffffL))
    }

    @Test fun staleOldOriginCannotResurrectAfterBleReset() {
        val s = VisionOdomSequence()
        assertTrue(s.accept(29, 1, 400))
        assertTrue(s.accept(29, 2, 4))
        assertFalse(s.accept(29, 1, 450)) // delayed Wi-Fi reply from old origin
        assertTrue(s.accept(29, 2, 6))
        assertTrue(s.accept(30, 1, 2)) // new boot starts a new origin sequence
    }

    @Test fun conservativeAndroidSampleTimeNeverBecomesFreshOnReRead() {
        assertEquals(870L, VisionOdomTiming.sampleLowerBound(1000L, 130L, 1010L))
        assertEquals(870L, VisionOdomTiming.sampleLowerBound(1000L, 130L, 1240L))
        assertNull(VisionOdomTiming.sampleLowerBound(1000L, 130L, 1251L))
        assertNull(VisionOdomTiming.sampleLowerBound(1000L, 451L, 1000L))
        assertNull(VisionOdomTiming.sampleLowerBound(1000L, 130L, 999L))
    }

    @Test fun invalidIdentityOrTickNeverAccepted() {
        val s = VisionOdomSequence()
        assertFalse(s.accept(0, 1, 42))
        assertFalse(s.accept(1, 0, 42))
        assertFalse(s.accept(1, 1, 0))
        assertFalse(s.accept(1, 1, 0x100000000L))
    }
}
