package dev.mibot.core.vision

import dev.mibot.core.state.BoundingBox
import kotlin.math.PI
import kotlin.math.atan
import kotlin.math.tan
import kotlin.test.*

class DepthEstimationTest {

    // ---- 类型层面：相对深度不是米 ------------------------------------------------

    @Test fun relativeDepthIsNotANumberAndExposesNoMeterConversion() {
        // RelativeDepth is not a Number, so it cannot be fed to numeric/meter APIs by accident.
        assertFalse(Number::class.java.isAssignableFrom(RelativeDepth::class.java))
        assertFalse(RelativeDepth::class.java.isAssignableFrom(Double::class.java))
        // And there is deliberately no implicit metric conversion member.
        val members = RelativeDepth::class.java.methods.map { it.name }.toSet()
        for (forbidden in listOf("toDouble", "toMeters", "asMeters", "toFloat", "getMeters", "meters")) {
            assertFalse(members.contains(forbidden), "RelativeDepth must not expose '$forbidden'")
        }
    }

    @Test fun relativeDepthRejectsNonPhysicalValues() {
        assertFailsWith<IllegalArgumentException> { RelativeDepth(Double.NaN) }
        assertFailsWith<IllegalArgumentException> { RelativeDepth(Double.POSITIVE_INFINITY) }
        assertFailsWith<IllegalArgumentException> { RelativeDepth(-0.5) }
        assertFailsWith<IllegalArgumentException> { RelativeDepth(0.0) }
        assertTrue(RelativeDepth(0.8).closerThan(RelativeDepth(0.3)))
    }

    // ---- 行为层面：相对深度结果永远不带米 ----------------------------------------

    @Test fun relativeOnlyEstimateNeverCarriesMeters() {
        val estimate = DepthEstimate.relativeOnly(1000, RelativeDepth(0.42), "mi-das-like uncalibrated")
        assertEquals(DepthAvailability.RELATIVE_ONLY, estimate.availability)
        assertNull(estimate.metric, "relative depth must not expose a metric distance")
        assertNotNull(estimate.relative)
    }

    @Test fun availabilityFlagAndPayloadCannotContradict() {
        // RELATIVE_ONLY carrying meters is rejected...
        assertFailsWith<IllegalArgumentException> {
            DepthEstimate(DepthAvailability.RELATIVE_ONLY, 1000, RelativeDepth(0.5),
                MetricDistance(2.0, 0.2, DistanceSource.TOF_SENSOR, 1000, 0.9))
        }
        // CALIBRATED without meters is rejected...
        assertFailsWith<IllegalArgumentException> {
            DepthEstimate(DepthAvailability.CALIBRATED, 1000, RelativeDepth(0.5), null)
        }
        // ...and UNAVAILABLE must never smuggle a guessed number of meters.
        assertFailsWith<IllegalArgumentException> {
            DepthEstimate(DepthAvailability.UNAVAILABLE, 1000, null,
                MetricDistance(2.0, 0.2, DistanceSource.TOF_SENSOR, 1000, 0.9), "guess")
        }
        assertNull(DepthEstimate.unavailable(1000, "no model file").metric)
    }

    // ---- 标定距离必须带误差界 ----------------------------------------------------

    @Test fun metricDistanceAlwaysCarriesAnInterval() {
        val d = MetricDistance(3.0, 0.45, DistanceSource.MONOCULAR_GROUND_CONTACT, 1000, 0.7)
        assertEquals(2.55, d.minMeters, 1e-9)
        assertEquals(3.45, d.maxMeters, 1e-9)
        assertEquals(0.15, d.relativeUncertainty, 1e-9)
        // Zero uncertainty is a legal degenerate bound but still an explicit interval.
        assertEquals(0.0, MetricDistance(1.0, 0.0, DistanceSource.TOF_SENSOR, 1000, 1.0).relativeUncertainty, 1e-9)
    }

    @Test fun metricDistanceRejectsInvalidNumbers() {
        assertFailsWith<IllegalArgumentException> { MetricDistance(Double.NaN, 0.1, DistanceSource.TOF_SENSOR, 1000, 0.9) }
        assertFailsWith<IllegalArgumentException> { MetricDistance(-1.0, 0.1, DistanceSource.TOF_SENSOR, 1000, 0.9) }
        assertFailsWith<IllegalArgumentException> { MetricDistance(1.0, -0.1, DistanceSource.TOF_SENSOR, 1000, 0.9) }
        assertFailsWith<IllegalArgumentException> { MetricDistance(1.0, 0.1, DistanceSource.TOF_SENSOR, -5, 0.9) }
        assertFailsWith<IllegalArgumentException> { MetricDistance(1.0, 0.1, DistanceSource.TOF_SENSOR, 1000, 1.5) }
        assertFailsWith<IllegalArgumentException> { MetricDistance(1.0, 0.1, DistanceSource.TOF_SENSOR, 1000, Double.NaN) }
    }

    @Test fun minMetersIsClampedAndNeverNegative() {
        val d = MetricDistance(0.2, 0.5, DistanceSource.TOF_SENSOR, 1000, 0.5)
        assertEquals(0.0, d.minMeters, 1e-9)
        assertEquals(0.7, d.maxMeters, 1e-9)
    }
}
