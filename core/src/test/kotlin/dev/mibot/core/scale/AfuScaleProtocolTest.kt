package dev.mibot.core.scale

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** 22 个用例全部引用真机抓包原始帧，与 afu-scale-toolkit/python/tests/test_protocol.py 一一对应。 */
class AfuScaleProtocolTest {

    private fun h(s: String): ByteArray = ByteArray(s.length / 2) { i ->
        s.substring(i * 2, i * 2 + 2).toInt(16).toByte()
    }

    private val weight7360 = "AC2980691F80020005400064000000000029D511"
    private val weight7390 = "AC29806920AC020005400064000000000029D51E"
    private val adcZeros = "AC2902000000000001806920AC0000000029D617"
    private val history = "AC29016AF7A2748069026600000000000029D80A"
    private val refAdc5805 = "AC290200020501D8018068E2C20000000029D60E"

    @Test
    fun testLength() {
        assertFailsWith<AfuScaleProtocol.FrameError> { AfuScaleProtocol.parseFrame(h("AC2900")) }
    }

    @Test
    fun testBadHeader() {
        val raw = h(weight7390)
        raw[0] = 0xAB.toByte()
        assertFailsWith<AfuScaleProtocol.FrameError> { AfuScaleProtocol.parseFrame(raw) }
    }

    @Test
    fun testBadChecksum() {
        val raw = h(weight7390)
        raw[19] = (raw[19].toInt() xor 0x01).toByte()
        assertFailsWith<AfuScaleProtocol.FrameError> { AfuScaleProtocol.parseFrame(raw) }
    }

    @Test
    fun testErrorFrameRejected() {
        val raw = h(weight7390)
        raw[1] = (raw[1].toInt() or 0x80).toByte()
        assertFailsWith<AfuScaleProtocol.FrameError> { AfuScaleProtocol.parseFrame(raw) }
    }

    @Test
    fun testPacketType() {
        val f = AfuScaleProtocol.parseFrame(h(weight7390))
        assertTrue(f.isWeight)
        assertFalse(f.isAdc)
    }

    @Test
    fun testGroupBits() {
        assertEquals(0, AfuScaleProtocol.parseFrame(h(weight7390)).group)
    }

    @Test
    fun test7360() {
        val w = AfuScaleProtocol.decodeWeight(AfuScaleProtocol.parseFrame(h(weight7360)))
        assertEquals(73600, w.grams)
        assertEquals(73.6, w.weightKg, 1e-9)
        assertTrue(w.stable)
        assertEquals(2, w.kgDivision)
    }

    @Test
    fun test7390() {
        val w = AfuScaleProtocol.decodeWeight(AfuScaleProtocol.parseFrame(h(weight7390)))
        assertEquals(73900, w.grams)
        assertEquals(73.9, w.weightKg, 1e-9)
    }

    @Test
    fun testGramFieldIs18Bit() {
        val w = AfuScaleProtocol.decodeWeight(AfuScaleProtocol.parseFrame(h(weight7360)))
        assertTrue(w.grams > 65535)
    }

    @Test
    fun testEmptyWeight() {
        val f = AfuScaleProtocol.parseFrame(AfuScaleProtocol.buildFrame(0xD5, ByteArray(16), seq = 0x29))
        val w = AfuScaleProtocol.decodeWeight(f)
        assertEquals(0, w.grams)
        assertEquals(0.0, w.weightKg, 1e-9)
        assertFalse(w.stable)
    }

    @Test
    fun testReferenceVector() {
        val a = AfuScaleProtocol.decodeAdc(AfuScaleProtocol.parseFrame(h(refAdc5805)))
        assertEquals(2, a.count)
        assertEquals(listOf(517.0, 472.0), a.adcs)
        assertNotNull(a.weight)
        assertEquals(58.05, a.weight!!.weightKg, 1e-9)
        assertEquals(1, a.mode)
    }

    @Test
    fun testRealZerosWithWeight() {
        val a = AfuScaleProtocol.decodeAdc(AfuScaleProtocol.parseFrame(h(adcZeros)))
        assertEquals(listOf(0, 0), a.raw)
        assertEquals(listOf(0.0, 0.0), a.adcs)
        assertFalse(a.hasImpedance)
        assertEquals(73.9, a.weight!!.weightKg, 1e-9)
    }

    @Test
    fun testReservedByteSkipped() {
        val a = AfuScaleProtocol.decodeAdc(AfuScaleProtocol.parseFrame(h(refAdc5805)))
        assertNotEquals(2, a.raw[0])
    }

    @Test
    fun testBadCount() {
        val raw = h(refAdc5805)
        raw[2] = 9
        var sum = 0
        for (i in 2..18) sum += raw[i].toInt() and 0xFF
        raw[19] = (sum and 0x1F).toByte()
        assertFailsWith<AfuScaleProtocol.FrameError> {
            AfuScaleProtocol.decodeAdc(AfuScaleProtocol.parseFrame(raw))
        }
    }

    @Test
    fun testRealHistory() {
        val e = AfuScaleProtocol.decodeHistory(AfuScaleProtocol.parseFrame(h(history)))
        assertEquals(0x29, e.deviceType)
        assertEquals(1, e.historyType)
        assertEquals(66.15, e.weight.weightKg, 1e-9)
        assertTrue(e.timestamp > 1_700_000_000L)
    }

    @Test
    fun testHandshakeByteExact() {
        val frame = AfuScaleProtocol.buildProfileFrame(
            epochSeconds = 0x6B081C3BL, tzOffsetMinutes = 480,
            heightCm = 174, age = 25, sexMale = true,
        )
        assertEquals("AC276B081C3B200001AE0000190100000300D086", frame.toHexUpper())
    }

    @Test
    fun testFemaleUses2() {
        val f = AfuScaleProtocol.buildProfileFrame(epochSeconds = 1, heightCm = 160, age = 30, sexMale = false)
        assertEquals(2, f[13].toInt())
    }

    @Test
    fun testFlagsAt16() {
        val f = AfuScaleProtocol.buildProfileFrame(epochSeconds = 1, heightCm = 160, age = 30, sexMale = true)
        assertEquals(0x03, f[16].toInt())
        assertEquals(0xD0, f[18].toInt() and 0xFF)
    }

    @Test
    fun testChecksumIsFullByteSum() {
        val f = AfuScaleProtocol.buildProfileFrame(epochSeconds = 1, heightCm = 160, age = 30, sexMale = true)
        var sum = 0
        for (i in 2..18) sum += f[i].toInt() and 0xFF
        assertEquals((sum and 0xFF).toByte(), f[19])
    }

    @Test
    fun test005Step() {
        assertEquals(73.6, AfuScaleProtocol.gunitKg(73600, 2), 1e-9)
        assertEquals(73.6, AfuScaleProtocol.gunitKg(73612, 2), 1e-9)
    }

    @Test
    fun testOneDecimal() {
        assertEquals(73.6, AfuScaleProtocol.gunitKg(73600, 3), 1e-9)
    }

    @Test
    fun testMonotonic() {
        var prev = -1.0
        var g = 60000
        while (g < 100000) {
            val v = AfuScaleProtocol.gunitKg(g, 2)
            assertTrue(v >= prev, "g=$g v=$v prev=$prev")
            prev = v
            g += 500
        }
    }

    private fun ByteArray.toHexUpper(): String =
        joinToString("") { "%02X".format(it.toInt() and 0xFF) }
}
