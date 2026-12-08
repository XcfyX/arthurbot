package dev.mibot.runtime.esp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The driving-mode text and gate the App shows must match the firmware's `WHEELMASK` grammar
 * exactly (F2 §3/§6): bit 0..3 = LF, LR, RF, RR; a set bit means the wheel is OUT OF SERVICE.
 * The automatic layer only ever reports a suspicion and must never appear as something the App can
 * act on, so the text is asserted to say so.
 */
class DegradedWheelsTest {

    @Test fun maskMapsToTheModeTheOperatorPicked() {
        assertEquals("四轮全开", DegradedWheels.modeText(0))
        assertEquals("三轮（屏蔽 LF）", DegradedWheels.modeText(1))
        assertEquals("三轮（屏蔽 LR）", DegradedWheels.modeText(2))
        assertEquals("三轮（屏蔽 RF）", DegradedWheels.modeText(4))
        assertEquals("三轮（屏蔽 RR）", DegradedWheels.modeText(8))
        assertEquals("二轮（屏蔽 LF+RF，剩 LR+RR）", DegradedWheels.modeText(0b0101))
        assertEquals("二轮（屏蔽 LF+RR，剩 LR+RF）", DegradedWheels.modeText(0b1001))
        assertEquals("二轮（屏蔽 LR+RF，剩 LF+RR）", DegradedWheels.modeText(0b0110))
        assertEquals("二轮（屏蔽 LR+RR，剩 LF+RF）", DegradedWheels.modeText(0b1010))
        assertEquals("单轮（屏蔽 LF+LR+RF，剩 RR）", DegradedWheels.modeText(0b0111))
        assertEquals("全轮屏蔽", DegradedWheels.modeText(0b1111))
    }

    @Test fun wheelNamesFollowTheFirmwareOrder() {
        assertEquals("LF+RR", DegradedWheels.maskedNames(0b1001))
        assertEquals("", DegradedWheels.maskedNames(0))
        assertEquals("RR", DegradedWheels.maskedNames(0b1000))
        // Only the low four bits exist; a stray high bit is ignored rather than named as a wheel.
        assertEquals("", DegradedWheels.maskedNames(0b10000))
    }

    @Test fun commandTokenMatchesTheFirmwareGrammar() {
        assertEquals("NONE", DegradedWheels.commandToken(0))
        assertEquals("LF", DegradedWheels.commandToken(1))
        assertEquals("LR", DegradedWheels.commandToken(2))
        assertEquals("RF", DegradedWheels.commandToken(4))
        assertEquals("RR", DegradedWheels.commandToken(8))
        assertEquals("ALL", DegradedWheels.commandToken(15))
        // Combined masks use the strict decimal form the firmware also accepts.
        assertEquals("5", DegradedWheels.commandToken(0b0101))
        assertEquals("10", DegradedWheels.commandToken(0b1010))
    }

    @Test fun twoWheelChoicesAreOneWheelPerSideAndNeverAll() {
        assertEquals(4, DegradedWheels.twoWheelChoices.size)
        for (choice in DegradedWheels.twoWheelChoices) {
            val mask = choice.mask
            assertTrue("mask $mask must disable one wheel on the left side", mask and 0b0011 != 0)
            assertTrue("mask $mask must disable one wheel on the right side", mask and 0b1100 != 0)
            assertEquals(2, Integer.bitCount(mask))
            assertFalse("ALL must never be offered", mask == 15)
        }
        assertEquals(listOf(0b0101, 0b0110, 0b1001, 0b1010),
            DegradedWheels.twoWheelChoices.map { it.mask }.sorted())
    }

    @Test fun suspicionIsAHintAndNeverAnAction() {
        assertNull(DegradedWheels.suspectText(0))
        assertEquals("检测到怀疑：RR 轮（仅提示，不会自动禁用）", DegradedWheels.suspectText(8))
        assertEquals("检测到怀疑：LF+RF 轮（仅提示，不会自动禁用）", DegradedWheels.suspectText(0b0101))
        for (mask in 1..15) {
            val text = DegradedWheels.suspectText(mask)!!
            assertTrue(text.startsWith("检测到怀疑"))
            assertTrue("the hint must not promise or offer a recovery action", text.contains("不会自动"))
        }
    }

    @Test fun navigationAndAutonomyAreRefusedOnlyWhileAWheelIsOutOfService() {
        assertNull(DegradedWheels.navRefusal(degraded = false, wheelMask = 0, maskKnown = true))
        // A board that never reported the field (older firmware) must not lose navigation.
        assertNull(DegradedWheels.navRefusal(degraded = false, wheelMask = 0, maskKnown = false))
        val refusal = DegradedWheels.navRefusal(degraded = true, wheelMask = 8, maskKnown = true)!!
        assertTrue(refusal.contains("RR"))
        for (word in listOf("规划", "探索", "回家")) assertTrue("$word must be named: $refusal", refusal.contains(word))
        assertTrue("manual driving must stay available: $refusal", refusal.contains("手动"))
        // A mask without the explicit flag is still degraded: the mask is the authority.
        assertTrue(DegradedWheels.navRefusal(degraded = false, wheelMask = 8, maskKnown = true)!!.contains("RR"))
    }

    @Test fun speedCeilingFollowsWhatTheFirmwareReports() {
        assertEquals(255, DegradedWheels.speedCeiling(255))
        assertEquals(120, DegradedWheels.speedCeiling(120))
        assertEquals(255, DegradedWheels.speedCeiling(999))
        assertEquals(1, DegradedWheels.speedCeiling(0))
        assertEquals(120, DegradedWheels.clampSpeed(200, 120))
        assertEquals(80, DegradedWheels.clampSpeed(80, 120))
        assertEquals(1, DegradedWheels.clampSpeed(0, 120))
        assertEquals(1, DegradedWheels.clampSpeed(-9, 120))
        assertEquals(255, DegradedWheels.clampSpeed(300, 255))
    }

    @Test fun degradedIsDerivedFromTheMaskEvenWithoutTheFlag() {
        assertFalse(DegradedWheels.isDegraded(degraded = false, wheelMask = 0, maskKnown = true))
        assertFalse(DegradedWheels.isDegraded(degraded = false, wheelMask = 0, maskKnown = false))
        assertTrue(DegradedWheels.isDegraded(degraded = true, wheelMask = 8, maskKnown = true))
        assertTrue(DegradedWheels.isDegraded(degraded = false, wheelMask = 8, maskKnown = true))
        assertTrue(DegradedWheels.isDegraded(degraded = true, wheelMask = 0, maskKnown = true))
    }

    @Test fun speedFieldDisabledArrayNamesTheWheelsTheFirmwareHoldsAtZero() {
        assertNull(DegradedWheels.disabledFieldText(emptyList()))
        assertNull(DegradedWheels.disabledFieldText(listOf(false, false, false, false)))
        assertEquals("RR", DegradedWheels.disabledFieldText(listOf(false, false, false, true)))
        assertEquals("LF+RF", DegradedWheels.disabledFieldText(listOf(true, false, true, false)))
    }
}
