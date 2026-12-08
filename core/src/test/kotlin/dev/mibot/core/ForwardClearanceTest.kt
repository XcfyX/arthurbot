package dev.mibot.core

import dev.mibot.core.perception.DepthRange
import dev.mibot.core.perception.ForwardClearance
import dev.mibot.core.perception.ForwardGate
import dev.mibot.core.state.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ForwardClearanceTest {

    private val now = 10_000L

    private fun world(clearance: ForwardClearance?, body: BodyInfo = BodyInfo(bodyConnected = true)) =
        WorldState(system = SystemInfo(SystemState.READY), body = body,
            perception = PerceptionInfo(cameraRunning = true, forwardClearance = clearance))

    private fun clearance(
        band: DepthRange.Band,
        metres: Double? = null,
        source: dev.mibot.core.perception.ClearanceSource = dev.mibot.core.perception.ClearanceSource.TOF,
        atMs: Long = now,
        authorized: Boolean = band != DepthRange.Band.NEAR && band != DepthRange.Band.UNKNOWN,
    ) = ForwardClearance(band = band, valid = band != DepthRange.Band.UNKNOWN, source = source,
        motionAuthorized = authorized, nearestObstacleM = metres, observedAtMs = atMs,
        refusal = if (band == DepthRange.Band.UNKNOWN) DepthRange.Refusal.NO_FRAME else null, detail = null)

    @Test fun onlyForwardTravelIsGated() {
        assertTrue(ForwardGate.gates(.1))
        assertFalse(ForwardGate.gates(-.1), "backing away from an obstacle must stay possible")
        assertFalse(ForwardGate.gates(0.0))
        // Reverse is allowed even with no clearance at all.
        assertNull(ForwardGate.denial(world(null, BodyInfo(bodyConnected = true, bodyType = BodyType.USB)), now, -.1))
    }

    @Test fun realBodyWithoutAnyDepthSourceRefusesForward() {
        val denial = ForwardGate.denial(world(null, BodyInfo(bodyConnected = true, bodyType = BodyType.USB)), now, .1)
        assertTrue(denial?.contains("未配置深度来源") == true, "was $denial")
    }

    @Test fun mockBodyKeepsWorkingWithoutDepthSource() {
        // Nothing physical moves, and requiring a rangefinder here would break every existing mock demo.
        assertNull(ForwardGate.denial(world(null, BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK)), now, .1))
    }

    @Test fun nearObstacleRefusesAndMidSlows() {
        val near = ForwardGate.denial(world(clearance(DepthRange.Band.NEAR, .3)), now, .1)
        assertTrue(near?.contains("前方过近") == true, "was $near")
        assertNull(ForwardGate.denial(world(clearance(DepthRange.Band.MID, .8)), now, .1))
        assertEquals(.6, ForwardGate.speedScale(world(clearance(DepthRange.Band.MID, .8)), now, .1), 1e-9)
        assertEquals(1.0, ForwardGate.speedScale(world(clearance(DepthRange.Band.FAR, 3.0)), now, .1), 1e-9)
    }

    @Test fun staleClearanceDegradesToUnknownAndRefuses() {
        val old = clearance(DepthRange.Band.FAR, 3.0, atMs = now - 3000)
        val denial = ForwardGate.denial(world(old), now, .1)
        assertTrue(denial?.contains("前方距离未知") == true, "was $denial")
        assertTrue(denial!!.contains("数据过期"), "was $denial")
        // ...and the record itself reports UNKNOWN at read time rather than the last good band.
        assertEquals(DepthRange.Band.UNKNOWN, old.effectiveAt(now).band)
        assertNull(old.effectiveAt(now).nearestObstacleM)
    }

    @Test fun simulatedClearanceNeverMovesAPhysicalBody() {
        val sim = ForwardClearance.simulated(DepthRange.Band.FAR, now, demoDistanceM = 2.0)
        assertEquals(dev.mibot.core.perception.ClearanceSource.SIMULATED, sim.source)
        assertTrue(sim.motionAuthorized, "the demo path may allow motion...")
        assertFalse(sim.authorizes(BodyType.USB), "...but never on a physical body")
        assertTrue(sim.authorizes(BodyType.MOCK))

        val denial = ForwardGate.denial(world(sim, BodyInfo(bodyConnected = true, bodyType = BodyType.USB)), now, .1)
        assertTrue(denial?.contains("SOFTWARE_SIM") == true, "was $denial")
        assertNull(ForwardGate.denial(world(sim, BodyInfo(bodyConnected = true, bodyType = BodyType.MOCK)), now, .1))
    }

    @Test fun monocular2dNeverCarriesMetres() {
        for (band in DepthRange.Band.entries) {
            val failed = runCatching {
                clearance(band, metres = .9, source = dev.mibot.core.perception.ClearanceSource.MONOCULAR_2D)
            }.isFailure
            assertTrue(failed, "a 2D detector must not be able to attach $band metres")
        }
        val ok = clearance(DepthRange.Band.UNKNOWN, metres = null,
            source = dev.mibot.core.perception.ClearanceSource.MONOCULAR_2D, authorized = false)
        assertNull(ok.nearestObstacleM)
    }

    @Test fun estimateBecomesClearanceWithoutInventingAnything() {
        val calibrated = DepthRange.Calibration(DepthRange.Source.TOF)
        val estimate = DepthRange.evaluate(
            DepthRange.Frame(4, now, 3, List(6) { 1.05 }, DepthRange.Source.TOF), now, calibrated)
        val mapped = ForwardClearance.of(estimate, now)
        assertEquals(DepthRange.Band.MID, mapped.band)
        assertEquals(dev.mibot.core.perception.ClearanceSource.TOF, mapped.source)
        assertEquals(1.05, mapped.nearestObstacleM!!, 1e-9)

        // An uncalibrated monocular estimate maps to MONOCULAR_2D and stays metre-free.
        val mono = DepthRange.evaluate(
            DepthRange.Frame(5, now, 3, List(6) { 1.05 }, DepthRange.Source.MONOCULAR_UNCALIBRATED), now,
            DepthRange.Calibration(DepthRange.Source.MONOCULAR_UNCALIBRATED))
        val mappedMono = ForwardClearance.of(mono, now)
        assertEquals(dev.mibot.core.perception.ClearanceSource.MONOCULAR_2D, mappedMono.source)
        assertNull(mappedMono.nearestObstacleM)
        assertFalse(mappedMono.motionAuthorized)
    }

    @Test fun consoleLineIsHonestAboutItsSource() {
        assertEquals("前方距离：未知（未配置深度来源）", ForwardGate.describe(null, now))

        val mono = ForwardClearance.of(
            DepthRange.evaluate(DepthRange.Frame(6, now, 3, List(6) { 1.0 }, DepthRange.Source.MONOCULAR_UNCALIBRATED),
                now, DepthRange.Calibration(DepthRange.Source.MONOCULAR_UNCALIBRATED)), now)
        val monoLine = ForwardGate.describe(mono, now)
        assertTrue(monoLine.contains("单目2D"), monoLine)
        assertTrue(monoLine.contains("不授权前进"), monoLine)
        assertFalse(monoLine.contains(" m"), "an uncalibrated line must not show a metre value: $monoLine")

        val sim = ForwardGate.describe(ForwardClearance.simulated(DepthRange.Band.FAR, now, 2.0), now)
        assertTrue(sim.contains("SOFTWARE_SIM"), sim)
        assertTrue(sim.contains("2.00 m（模拟）"), sim)
        assertTrue(sim.contains("仅演示"), sim)

        val far = ForwardGate.describe(clearance(DepthRange.Band.FAR, 2.5), now)
        assertTrue(far.contains("远 2.50 m"), far)
        assertTrue(far.contains("ToF 实测"), far)
        assertTrue(far.contains("允许前进"), far)

        val expired = ForwardGate.describe(clearance(DepthRange.Band.FAR, 2.5, atMs = now - 3000), now)
        assertTrue(expired.contains("未知") && expired.contains("数据过期"), expired)
        assertFalse(expired.contains("2.50"), "an expired line must not show the old distance: $expired")
    }

    @Test fun permittedSpeedNeverDropsBelowTheSkillFloor() {
        val mid = world(clearance(DepthRange.Band.MID, .8))
        assertEquals(.06, ForwardGate.permittedSpeedMps(mid, now, .1, .1), 1e-9)
        // A request already at the floor stays at the floor rather than failing validation.
        assertEquals(.02, ForwardGate.permittedSpeedMps(mid, now, .1, .02), 1e-9)
        assertEquals(.15, ForwardGate.permittedSpeedMps(world(clearance(DepthRange.Band.FAR, 3.0)), now, .1, .15), 1e-9)
    }
}
