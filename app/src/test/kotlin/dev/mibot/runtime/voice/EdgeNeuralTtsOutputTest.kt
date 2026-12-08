package dev.mibot.runtime.voice

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EdgeNeuralTtsOutputTest {

    @Test
    fun `generateSecMsGec produces 64 char uppercase hex stable within 5 minute window`() {
        val t1 = 1_765_000_200_000L // aligned to 300s boundary
        val t2 = t1 + 120_000L      // +2 min, same 5-min bucket
        val t3 = t1 + 305_000L      // +5m5s, next 5-min bucket

        val g1 = EdgeNeuralTtsSpeechOutput.generateSecMsGec(t1)
        val g2 = EdgeNeuralTtsSpeechOutput.generateSecMsGec(t2)
        val g3 = EdgeNeuralTtsSpeechOutput.generateSecMsGec(t3)

        assertEquals(64, g1.length)
        assertTrue(g1.all { it in '0'..'9' || it in 'A'..'F' })
        assertEquals(g1, g2)
        assertNotEquals(g1, g3)
    }

    @Test
    fun `escapeXml escapes all SSML special characters safely`() {
        val raw = "A & B <tag> \"hi\" 'ok'"
        assertEquals("A &amp; B &lt;tag&gt; &quot;hi&quot; &apos;ok&apos;", EdgeNeuralTtsSpeechOutput.escapeXml(raw))
    }

    @Test
    fun `voice lookup resolves ids and falls back to Xiaoyi`() {
        assertEquals(EdgeNeuralVoice.XIAOYI, EdgeNeuralVoice.fromId("zh-CN-XiaoyiNeural"))
        assertEquals(EdgeNeuralVoice.YUNXI, EdgeNeuralVoice.fromId("zh-CN-YunxiNeural"))
        assertEquals(EdgeNeuralVoice.XIAOYI, EdgeNeuralVoice.fromId("unknown-voice"))
        assertEquals(EdgeNeuralVoice.XIAOYI, EdgeNeuralVoice.fromId(null))
    }

    @Test
    fun `cacheKey differentiates voice whisper and text`() {
        val k1 = EdgeNeuralTtsSpeechOutput.cacheKey(EdgeNeuralVoice.XIAOYI, false, "你好")
        val k2 = EdgeNeuralTtsSpeechOutput.cacheKey(EdgeNeuralVoice.XIAOYI, true, "你好")
        val k3 = EdgeNeuralTtsSpeechOutput.cacheKey(EdgeNeuralVoice.XIAOXIAO, false, "你好")
        assertEquals(32, k1.length)
        assertNotEquals(k1, k2)
        assertNotEquals(k1, k3)
    }
}
