package dev.mibot.runtime.navigation

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B2-22: request construction (including URL parsing) used to run outside the exchange's try, so an
 * illegal baseUrl threw out of NavHttpClient and crashed the caller. The bearer provider was also
 * swallowed, which sent an unauthenticated request and reported a device 401 instead of the local
 * token failure.
 */
class NavHttpClientRequestSafetyTest {
    @Test fun illegalBaseUrlBecomesAFailureInsteadOfACrash() {
        // Syntax-valid URI (so the security policy can evaluate it) but an illegal HTTP port:
        // Request.Builder().url() throws IllegalArgumentException while the request is built.
        val client = NavHttpClient({ "127.0.0.1:99999" }, { null })
        val state = runBlocking { client.fetchState() }
        assertTrue(state is NavOutcome.Failed)
        assertEquals(NavFailureCodes.INVALID_REQUEST, (state as NavOutcome.Failed).code)

        val map = runBlocking { client.fetchMap() }
        assertTrue(map is MapResult.Failed)
        assertEquals(NavFailureCodes.INVALID_REQUEST, (map as MapResult.Failed).code)
    }

    @Test fun bearerProviderFailureIsNotReportedAsDevice401() {
        val client = NavHttpClient({ "127.0.0.1:1" }, {
            throw IllegalStateException("token store unavailable")
        })
        val plan = runBlocking { client.plan(1.0, 0.0) }
        assertTrue(plan is NavOutcome.Failed)
        assertEquals(NavFailureCodes.TOKEN_UNAVAILABLE, (plan as NavOutcome.Failed).code)

        val upload = runBlocking { client.uploadMap(byteArrayOf(1, 2, 3)) }
        assertTrue(upload is NavOutcome.Failed)
        assertEquals(NavFailureCodes.TOKEN_UNAVAILABLE, (upload as NavOutcome.Failed).code)
    }
}
