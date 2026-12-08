package dev.mibot.runtime.scale

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * B5-23: the impedance grace must be measured from the stable-weight timestamp. The old
 * `adcAtMs = 0` baseline made the first stable frame look ten seconds old and dropped every
 * impedance value the scale sent immediately afterwards.
 */
class AfuScaleReadingPolicyTest {
    @Test fun noStableWeightMeansNoFallback() {
        assertFalse(AfuScaleReadingPolicy.shouldFinishWithoutImpedance(stableAtMs = 0L, nowMs = 10_000L))
    }

    @Test fun graceIsNotSpentImmediatelyOnTheStableFrame() {
        val at = 5_000L
        assertFalse(AfuScaleReadingPolicy.shouldFinishWithoutImpedance(at, at))
        assertFalse(AfuScaleReadingPolicy.shouldFinishWithoutImpedance(at, at + 9_999L))
    }

    @Test fun graceEndsTenSecondsAfterTheStableWeight() {
        val at = 5_000L
        assertTrue(AfuScaleReadingPolicy.shouldFinishWithoutImpedance(at, at + 10_000L))
        assertTrue(AfuScaleReadingPolicy.shouldFinishWithoutImpedance(at, at + 60_000L))
    }

    @Test fun clockGoingBackwardsNeverFinishesEarly() {
        assertFalse(AfuScaleReadingPolicy.shouldFinishWithoutImpedance(stableAtMs = 5_000L, nowMs = 4_999L))
    }
}
