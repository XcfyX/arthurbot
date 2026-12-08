package dev.mibot.runtime.voice

import dev.mibot.core.events.EventJournal
import dev.mibot.core.voice.FakeSpeechOutput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Gemini TTS 提供方里**不依赖 Android** 的那部分：音色/端点常量、失败分类、冷却窗口、
 * 响应格式判定，以及「没有密钥时直接走系统 TTS」的回落路径。
 *
 * 真正的 HTTP 合成与 AudioTrack 播放需要设备，不在 JVM 单测覆盖范围内。
 */
class GeminiTtsFallbackPolicyTest {

    @Test fun `voice is defined once as gacrux`() {
        assertEquals("Gacrux", GeminiTtsSettings.VOICE_NAME)
        assertEquals(GeminiTtsSettings.VOICE_NAME, GeminiTtsSettings().voiceName)
    }

    @Test fun `endpoint follows the official tts generateContent path`() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-flash-preview-tts:generateContent",
            GeminiTtsSettings().endpoint,
        )
    }

    @Test fun `quota failure blocks later attempts until the window expires`() {
        val cooldown = GeminiTtsCooldown(transientCooldownMs = 1_000L, quotaCooldownMs = 5_000L)
        assertTrue(cooldown.allows(0L))
        cooldown.recordFailure(GeminiTtsFailure.QUOTA, 1_000L)
        assertFalse(cooldown.allows(1_001L))
        assertEquals(4_999L, cooldown.remainingMs(1_001L))
        assertTrue(cooldown.allows(6_000L))
    }

    @Test fun `a later short failure does not shorten a longer window`() {
        val cooldown = GeminiTtsCooldown(transientCooldownMs = 1_000L, quotaCooldownMs = 5_000L)
        cooldown.recordFailure(GeminiTtsFailure.QUOTA, 0L)
        cooldown.recordFailure(GeminiTtsFailure.NETWORK, 500L)
        assertFalse(cooldown.allows(4_000L))
        assertTrue(cooldown.allows(5_000L))
    }

    @Test fun `success clears the cooldown`() {
        val cooldown = GeminiTtsCooldown()
        cooldown.recordFailure(GeminiTtsFailure.NETWORK, 0L)
        assertFalse(cooldown.allows(1L))
        cooldown.reset()
        assertTrue(cooldown.allows(1L))
    }

    @Test fun `http failures map to the fallback buckets`() {
        assertEquals(GeminiTtsFailure.QUOTA, GeminiTtsPolicy.classifyHttp(429, null))
        assertEquals(GeminiTtsFailure.QUOTA, GeminiTtsPolicy.classifyHttp(400, "RESOURCE_EXHAUSTED"))
        assertEquals(GeminiTtsFailure.AUTH, GeminiTtsPolicy.classifyHttp(401, null))
        assertEquals(GeminiTtsFailure.AUTH, GeminiTtsPolicy.classifyHttp(403, "PERMISSION_DENIED"))
        assertEquals(GeminiTtsFailure.INVALID_REQUEST, GeminiTtsPolicy.classifyHttp(404, null))
        assertEquals(GeminiTtsFailure.SERVER, GeminiTtsPolicy.classifyHttp(503, null))
        assertEquals(GeminiTtsFailure.SERVER, GeminiTtsPolicy.classifyHttp(200, "DEADLINE_EXCEEDED"))
        assertEquals(GeminiTtsFailure.HTTP_ERROR, GeminiTtsPolicy.classifyHttp(418, null))
    }

    @Test fun `only raw pcm mime types are accepted and the rate is parsed`() {
        assertTrue(GeminiTtsPcm.isSupportedMime("audio/L16;codec=pcm;rate=24000"))
        assertTrue(GeminiTtsPcm.isSupportedMime("audio/pcm"))
        assertFalse(GeminiTtsPcm.isSupportedMime("audio/wav"))
        assertFalse(GeminiTtsPcm.isSupportedMime(""))
        assertFalse(GeminiTtsPcm.isSupportedMime(null))
        assertEquals(24_000, GeminiTtsPcm.sampleRate("audio/L16;codec=pcm;rate=24000"))
        assertEquals(16_000, GeminiTtsPcm.sampleRate("audio/L16;rate=16000"))
        assertEquals(24_000, GeminiTtsPcm.sampleRate(null))
        assertEquals(24_000, GeminiTtsPcm.sampleRate("audio/L16;rate=1"))
    }

    @Test fun `missing key goes straight to the system tts`() = runBlocking {
        val fallback = FakeSpeechOutput()
        val output = GeminiTtsSpeechOutput(
            fallback = fallback,
            journal = EventJournal(),
            apiKey = { null },
            clock = { 0L },
        )
        assertTrue(output.speak("你好"))
        assertEquals(listOf("你好"), fallback.spoken)
    }

    @Test fun `an unusable key is treated as missing`() = runBlocking {
        val fallback = FakeSpeechOutput()
        val output = GeminiTtsSpeechOutput(
            fallback = fallback,
            journal = EventJournal(),
            apiKey = { "short" },
            clock = { 0L },
        )
        assertTrue(output.speak("测试"))
        assertEquals(listOf("测试"), fallback.spoken)
    }
}
