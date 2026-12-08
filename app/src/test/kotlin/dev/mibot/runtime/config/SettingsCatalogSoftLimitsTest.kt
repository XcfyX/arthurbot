package dev.mibot.runtime.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsCatalogSoftLimitsTest {

    @Test
    fun `B6a-13 shifting interval above old max succeeds regardless of key order`() {
        val minFirst = linkedMapOf(
            SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "100",
            SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "150",
        )
        val r1 = SettingsCatalog.apply(SettingsSnapshot(), minFirst)
        assertTrue(r1.errors.isEmpty())
        assertEquals(
            setOf(SettingsCatalog.KEY_GIMBAL_SOFT_MIN, SettingsCatalog.KEY_GIMBAL_SOFT_MAX),
            r1.changed.toSet(),
        )
        assertEquals(100.0, r1.snapshot.gimbalSoftMinDeg, 0.0001)
        assertEquals(150.0, r1.snapshot.gimbalSoftMaxDeg, 0.0001)

        val maxFirst = linkedMapOf(
            SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "150",
            SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "100",
        )
        val r2 = SettingsCatalog.apply(SettingsSnapshot(), maxFirst)
        assertTrue(r2.errors.isEmpty())
        assertEquals(100.0, r2.snapshot.gimbalSoftMinDeg, 0.0001)
        assertEquals(150.0, r2.snapshot.gimbalSoftMaxDeg, 0.0001)
    }

    @Test
    fun `B6a-13 shifting interval below old min succeeds regardless of key order`() {
        val maxFirst = linkedMapOf(
            SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "-100",
            SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "-150",
        )
        val r1 = SettingsCatalog.apply(SettingsSnapshot(), maxFirst)
        assertTrue(r1.errors.isEmpty())
        assertEquals(-150.0, r1.snapshot.gimbalSoftMinDeg, 0.0001)
        assertEquals(-100.0, r1.snapshot.gimbalSoftMaxDeg, 0.0001)
    }

    @Test
    fun `B6a-13 inverted or equal batch is rejected atomically without splitting existing range`() {
        val inverted = SettingsCatalog.apply(
            SettingsSnapshot(),
            linkedMapOf(
                SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "45",
                SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "-45",
            ),
        )
        assertTrue(inverted.changed.isEmpty())
        assertEquals(1, inverted.errors.size)
        assertEquals(-90.0, inverted.snapshot.gimbalSoftMinDeg, 0.0001)
        assertEquals(90.0, inverted.snapshot.gimbalSoftMaxDeg, 0.0001)

        val equal = SettingsCatalog.apply(
            SettingsSnapshot(),
            linkedMapOf(
                SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "50",
                SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "50",
            ),
        )
        assertTrue(equal.changed.isEmpty())
        assertEquals(1, equal.errors.size)
        assertEquals(-90.0, equal.snapshot.gimbalSoftMinDeg, 0.0001)
        assertEquals(90.0, equal.snapshot.gimbalSoftMaxDeg, 0.0001)
    }

    @Test
    fun `B6a-13 batch with one invalid endpoint does not half-apply the other endpoint`() {
        val badMin = SettingsCatalog.apply(
            SettingsSnapshot(),
            linkedMapOf(
                SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "NaN",
                SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "150",
            ),
        )
        assertTrue(badMin.changed.isEmpty())
        assertEquals(1, badMin.errors.size)
        assertEquals(-90.0, badMin.snapshot.gimbalSoftMinDeg, 0.0001)
        assertEquals(90.0, badMin.snapshot.gimbalSoftMaxDeg, 0.0001)
    }

    @Test
    fun `B6a-13 single endpoint update still checks against existing opposite limit`() {
        val validSingle = SettingsCatalog.apply(
            SettingsSnapshot(),
            mapOf(SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "-30"),
        )
        assertTrue(validSingle.errors.isEmpty())
        assertEquals(-30.0, validSingle.snapshot.gimbalSoftMinDeg, 0.0001)
        assertEquals(90.0, validSingle.snapshot.gimbalSoftMaxDeg, 0.0001)

        val invalidSingle = SettingsCatalog.apply(
            SettingsSnapshot(),
            mapOf(SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "100"),
        )
        assertTrue(invalidSingle.changed.isEmpty())
        assertEquals(1, invalidSingle.errors.size)
        assertEquals(-90.0, invalidSingle.snapshot.gimbalSoftMinDeg, 0.0001)
    }
}
