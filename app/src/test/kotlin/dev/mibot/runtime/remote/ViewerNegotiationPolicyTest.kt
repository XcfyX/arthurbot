package dev.mibot.runtime.remote

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** B5-18: a failed offer/answer must be retried, but only while the session is still wanted. */
class ViewerNegotiationPolicyTest {
    @Test fun retriesWhileVideoIsStillWantedAndTheSessionIsAlive() {
        assertTrue(ViewerNegotiationPolicy.shouldRetry(true, true, true, false))
    }

    @Test fun doesNotRetryAfterTheUserClosedVideoOrTheSessionDied() {
        assertFalse(ViewerNegotiationPolicy.shouldRetry(false, true, true, false))
        assertFalse(ViewerNegotiationPolicy.shouldRetry(true, false, true, false))
        assertFalse(ViewerNegotiationPolicy.shouldRetry(true, true, false, false))
    }

    @Test fun neverReplacesAHealthyPeer() {
        assertFalse(ViewerNegotiationPolicy.shouldRetry(true, true, true, true))
    }
}
