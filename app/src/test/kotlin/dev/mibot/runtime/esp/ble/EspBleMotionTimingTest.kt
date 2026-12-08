package dev.mibot.runtime.esp.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Q38 (#549): the BLE motion lease is arithmetic, so it can be asserted without a phone.
 *
 * The ESP validates every DRIVE against an absolute deadline computed from *its own* `millis()`
 * (Safety.h: `remaining = expiry - now`, refused when `remaining < 50 || remaining > 250`).
 * [espFirmwareExpiry] turns "the ESP clock at some sampled instant" into that deadline. What this
 * test pins down is which instant counts as the sample: the moment our WRITE completed, not the
 * moment the reply was read. Charging the read to the lease is what made presses retire mid-hold.
 *
 * Terminology used below:
 *  - `replyAt`   ESP clock carried by the accepted reply (stamped inside the ESP's write callback)
 *  - `espStamp`  local instant that stamp corresponds to (0 ms link latency means espStamp == written)
 *  - `written`   local instant our GATT write returned
 *  - `now`       local instant the DRIVE frame is being built
 */
class EspBleMotionTimingTest {

    /** The ESP clock as it stands at local instant `now`, given it was at `replyAt` at `espStamp`. */
    private fun espNow(replyAt: Long, espStamp: Long, now: Long): Long = replyAt + (now - espStamp)

    @Test
    fun anchoringOnTheWriteInsteadOfTheReadReturnsTheWholeReadTimeToTheLease() {
        val replyAt = 1_000_000L
        val written = 5_000L
        val readTime = 120L
        val now = written + readTime          // expiry computed immediately after the RESPONSE read
        val ttl = 250L

        val readAnchored = espFirmwareExpiry(replyAt, now, now, ttl)   // the pre-fix behaviour
        val writeAnchored = espFirmwareExpiry(replyAt, written, now, ttl)

        assertEquals(
            "the write anchor must hand back exactly the 120 ms the read used to charge to the lease",
            readTime, writeAnchored - readAnchored,
        )
    }

    @Test
    fun aZeroLatencyLinkLandsExactlyOnTheUpperGateAndNeverAboveIt() {
        val replyAt = 4_000_000L
        val written = 2_000L
        val espStamp = written                // perfect link: stamped the instant we finished writing
        val now = 2_030L
        val ttl = 250L

        val expiry = espFirmwareExpiry(replyAt, written, now, ttl)
        val remaining = expiry - espNow(replyAt, espStamp, now)

        assertEquals(ttl, remaining)
        assertTrue("Safety.h refuses remaining > 250, so the margin must never be positive",
            remaining <= 250L)
    }

    @Test
    fun aSlowWriteResponseEatsTheHeadroomDownToTheFiftyMillisecondFloor() {
        val replyAt = 3_000_000L
        val espStamp = 950L
        val written = 1_150L                  // the write response took 200 ms after the ESP stamped
        val now = 1_160L
        val ttl = 250L

        val expiry = espFirmwareExpiry(replyAt, written, now, ttl)
        val remaining = expiry - espNow(replyAt, espStamp, now)

        assertEquals("250 ms ttl minus 200 ms of write latency is exactly Safety.h's lower gate",
            50L, remaining)
        assertTrue("remaining < 50 would be refused as MALFORMED and halt the press",
            remaining >= 50L)
    }

    @Test
    fun theDeadlineWrapsTheWayTheFirmwareClockDoes() {
        val replyAt = 0xFFFFFF00L             // 256 ms short of the uint32 wrap
        val written = 1_000L
        val now = 1_200L                      // 200 ms later locally
        val ttl = 250L

        // replyAt + 200 + 250 = 0xFFFFF... + 450 crosses 2^32, so the wire field wraps to 0xC2.
        assertEquals(0xC2L, espFirmwareExpiry(replyAt, written, now, ttl))
    }

    @Test
    fun aClockSampleInsideTheFreshnessWindowIsReportedVerbatim() {
        // Sanity anchor for the consumers: with no elapsed time, the deadline is replyAt + ttl.
        assertEquals(1_000_250L, espFirmwareExpiry(1_000_000L, 7_000L, 7_000L, 250L))
        assertEquals(1_000_050L, espFirmwareExpiry(1_000_000L, 7_000L, 7_000L, 50L))
    }

    @Test
    fun aLaterAnchorShrinksTheLeaseWhichIsWhyTheReadInstantWasTheWrongChoice() {
        val replyAt = 9_000_000L
        val now = 10_000L
        val ttl = 200L

        // The same reply admits two anchors: the instant our write completed, and the later instant
        // its RESPONSE landed. The later anchor makes the ESP clock look as if it had run for less
        // time, so the deadline comes out earlier and the lease shrinks — exactly the regression
        // that retired presses mid-hold.
        val writeAnchored = espFirmwareExpiry(replyAt, now - 900, now, ttl)
        val readAnchored = espFirmwareExpiry(replyAt, now, now, ttl)

        assertTrue(
            "the later anchor must produce the earlier deadline; that is the direction that starves the lease",
            readAnchored < writeAnchored,
        )
        assertEquals(
            "and it gives back exactly the elapsed time it swallowed",
            900L, writeAnchored - readAnchored,
        )
    }

    // ---- Q61-(2): the sliding clock-offset window ------------------------------------------

    @Test
    fun oneSlowWriteDoesNotDragTheOffsetBackFromAnEarlierFastWrite() {
        val window = BleClockOffsetWindow(freshMs = 2_000L)
        val t = 10_000L
        // A 30 ms write leaves the ESP clock 970 ms ahead of ours.
        window.record(offsetMs = 970L, sampledAtMs = t)
        // Then one 103 ms write looks like only 897 ms of lead, because the extra 103 ms of write
        // latency was charged to the clock.
        window.record(offsetMs = 897L, sampledAtMs = t + 200L)

        assertEquals(
            "the fast sample must survive the slow one, otherwise every later frame loses 103 ms",
            970L, requireNotNull(window.best(t + 200L)),
        )
    }

    @Test
    fun theWindowedOffsetNeverLetsTheLeaseExceedTheUpperGate() {
        val window = BleClockOffsetWindow(freshMs = 2_000L)
        val ttl = 250L
        val trueOffset = 1_000L
        window.record(offsetMs = trueOffset, sampledAtMs = 5_000L)
        val now = 5_120L

        val bestOffset = requireNotNull(window.best(now))
        val expiry = (now + bestOffset + ttl) and 0xffffffffL
        // What the ESP clock really reads at `now`, given the offset is the true one.
        val espNow = trueOffset + now
        val remaining = expiry - espNow

        assertEquals(ttl, remaining)
        assertTrue("remaining must never exceed Safety.h:601's 250 ms ceiling", remaining <= ttl)
    }

    @Test
    fun samplesOlderThanTheFreshnessWindowAreDropped() {
        val window = BleClockOffsetWindow(freshMs = 2_000L)
        window.record(offsetMs = 900L, sampledAtMs = 1_000L)
        assertEquals(1, window.size())

        // Exactly on the boundary is still usable.
        assertEquals(900L, requireNotNull(window.best(3_000L)))

        // One millisecond past it is not, and the stale sample is dropped while we look.
        assertNull(window.best(3_001L))
        assertEquals(0, window.size())
    }

    @Test
    fun clearingTheWindowAfterABootOrSessionChangeDiscardsTheOldOffsets() {
        val window = BleClockOffsetWindow()
        window.record(offsetMs = 900L, sampledAtMs = 2_000L)
        assertEquals(900L, requireNotNull(window.best(2_000L)))

        window.clear()

        assertTrue("a new boot/session must not inherit the old clock lead", window.best(2_000L) == null)
        assertEquals(0, window.size())
    }
}