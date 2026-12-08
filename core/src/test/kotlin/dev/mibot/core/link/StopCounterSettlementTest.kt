package dev.mibot.core.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * WO-Q3 (2026-12-03): the W6 handshake used to release a start path while the two links still
 * carried their pre-STOP counters, and `ExploreCoordinator` locked that stale value as its baseline.
 * These tests pin the two pure rules the fix relies on: a same-boot cross-link monotonic counter and
 * the "both links advanced before the handshake may pass" settlement predicate.
 */
class StopCounterSettlementTest {

    @Test
    fun aLaggingBleCacheCannotPullBackACounterWifiAlreadySaw() {
        val aggregator = StopCounterAggregator()
        // AUTO_BLE, same boot: Wi-Fi 12 is fresh, the BLE STATUS cache still holds 10.
        assertEquals(12L, aggregator.observe(boot = 9L, candidates = listOf(12L, 10L)))
        // The task link now selects the lagging BLE sample; the value must not rewind.
        assertEquals(12L, aggregator.observe(boot = 9L, candidates = listOf<Long?>(null, 10L)))
        // A genuinely newer STOP is still visible.
        assertEquals(13L, aggregator.observe(boot = 9L, candidates = listOf(13L, 10L)))
    }

    @Test
    fun aBootChangeClearsTheCrossLinkPeak() {
        val aggregator = StopCounterAggregator()
        assertEquals(12L, aggregator.observe(boot = 9L, candidates = listOf(12L, 12L)))
        // ESP restarted: the new boot starts its own count; the old peak must not leak into it.
        assertEquals(0L, aggregator.observe(boot = 10L, candidates = listOf(0L, 0L)))
        assertEquals(1L, aggregator.observe(boot = 10L, candidates = listOf(1L, 0L)))
    }

    @Test
    fun anUnknownBootReportsNoCounterInsteadOfReusingTheOldPeak() {
        val aggregator = StopCounterAggregator()
        assertEquals(7L, aggregator.observe(boot = 9L, candidates = listOf(7L)))
        // Link gap / boot conflict: nothing may be asserted, and the stored peak is untouched.
        assertNull(aggregator.observe(boot = null, candidates = listOf(9L)))
        assertEquals(7L, aggregator.observe(boot = 9L, candidates = listOf<Long?>(null)))
    }

    @Test
    fun settlementRequiresEveryStoppedLinkToAdvancePastItsOwnBaseline() {
        // W6 handshake started from 10 on both links; each STOP adds one on the firmware counter.
        val baselines = mapOf<String, Long?>("WIFI" to 10L, "BLE" to 10L)
        assertFalse(StopHandshakeSettlement.allAdvanced(
            baselines, mapOf("WIFI" to 10L, "BLE" to 10L)))
        assertFalse("only one link refreshed yet",
            StopHandshakeSettlement.allAdvanced(baselines, mapOf("WIFI" to 11L, "BLE" to 10L)))
        assertTrue(StopHandshakeSettlement.allAdvanced(
            baselines, mapOf("WIFI" to 12L, "BLE" to 12L)))
        // +1 per link (the first STOP lands before the second) is still an advance.
        assertTrue(StopHandshakeSettlement.allAdvanced(
            baselines, mapOf("WIFI" to 11L, "BLE" to 11L)))
    }

    @Test
    fun anUnknownBaselineOrUnknownCurrentValueIsNotSettlement() {
        // Without a pre-STOP value there is nothing to compare, so an advance cannot be proven.
        assertFalse(StopHandshakeSettlement.allAdvanced(
            mapOf<String, Long?>("WIFI" to null), mapOf("WIFI" to 12L)))
        // A missing current value is not proof either.
        assertFalse(StopHandshakeSettlement.allAdvanced(
            mapOf("WIFI" to 10L), mapOf<String, Long?>()))
    }

    @Test
    fun theNotSettledReasonCodeIsStable() {
        assertEquals("STOP_COUNTER_NOT_SETTLED", StopHandshakeSettlement.REASON_NOT_SETTLED)
    }
}
