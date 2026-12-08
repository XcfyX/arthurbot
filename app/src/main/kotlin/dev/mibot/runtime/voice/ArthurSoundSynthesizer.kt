package dev.mibot.runtime.voice

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import dev.mibot.core.behavior.MelodyNote
import dev.mibot.core.behavior.RobotSoundEffect
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.math.PI
import kotlin.math.sin

/**
 * 阿瑟非语言电子萌音效合成器（WALL-E / R2-D2 风格）：
 * - 纯 Kotlin 24kHz PCM 滑音/双音/颤音合成，零音频文件依赖、零 TTS 成本、<10ms 延迟；
 * - 采用平滑汉宁窗包络 + 柔和泛音，音色圆润不刺耳，晚间勿扰模式自动轻声或静音。
 */
class ArthurSoundSynthesizer(
    private val scope: CoroutineScope,
) {
    companion object {
        private const val SAMPLE_RATE = 24000
    }

    private data class ToneSeg(
        val f0: Double,
        val f1: Double,
        val durationMs: Int,
        val volume: Double = 0.28,
        val vibratoHz: Double = 0.0,
        val vibratoDepth: Double = 0.0,
        val gapAfterMs: Int = 0,
    )

    fun play(effect: RobotSoundEffect, quiet: Boolean = false) {
        if (quiet && effect != RobotSoundEffect.WHISPER_BOOP) return
        val volScale = if (quiet) 0.35 else 1.0
        scope.launch(Dispatchers.IO) {
            runCatching {
                val pcm = synthesize(segmentsFor(effect), volScale)
                playPcm(pcm)
            }
        }
    }

    /** 播放三联小剧场的自定义多音节电子旋律（最多 12 个音符）。 */
    fun playMelody(notes: List<MelodyNote>, quiet: Boolean = false, volumeScale: Double = 1.0) {
        if (notes.isEmpty() || quiet) return
        val segs = notes.take(12).map { n ->
            ToneSeg(
                f0 = n.freqHz.coerceIn(180.0, 3200.0),
                f1 = n.endFreqHz.coerceIn(180.0, 3200.0),
                durationMs = n.durationMs.coerceIn(40, 450),
                volume = n.volume.coerceIn(0.08, 0.34),
                gapAfterMs = n.gapAfterMs.coerceIn(0, 200),
            )
        }
        val scale = volumeScale.coerceIn(0.15, 1.0)
        scope.launch(Dispatchers.IO) {
            runCatching {
                val pcm = synthesize(segs, scale)
                playPcm(pcm)
            }
        }
    }

    private fun segmentsFor(effect: RobotSoundEffect): List<ToneSeg> = when (effect) {
        RobotSoundEffect.CHIRP_HAPPY -> listOf(
            ToneSeg(660.0, 990.0, 95, 0.26, gapAfterMs = 30),
            ToneSeg(880.0, 1320.0, 130, 0.28),
        )
        RobotSoundEffect.CURIOUS_TILT -> listOf(
            ToneSeg(520.0, 960.0, 190, 0.24, vibratoHz = 12.0, vibratoDepth = 18.0),
        )
        RobotSoundEffect.WECHAT_DING -> listOf(
            ToneSeg(1046.5, 1046.5, 90, 0.26, gapAfterMs = 35),
            ToneSeg(1318.5, 1568.0, 160, 0.30),
        )
        RobotSoundEffect.SIGH_TIRED -> listOf(
            ToneSeg(620.0, 340.0, 280, 0.20),
        )
        RobotSoundEffect.PANIC_WOBBLE -> listOf(
            ToneSeg(780.0, 1180.0, 220, 0.28, vibratoHz = 24.0, vibratoDepth = 85.0, gapAfterMs = 25),
            ToneSeg(920.0, 680.0, 140, 0.24, vibratoHz = 20.0, vibratoDepth = 60.0),
        )
        RobotSoundEffect.GREET_TRILL -> listOf(
            ToneSeg(587.3, 784.0, 80, 0.25, gapAfterMs = 20),
            ToneSeg(784.0, 1046.5, 80, 0.26, gapAfterMs = 20),
            ToneSeg(1046.5, 1174.7, 130, 0.28),
        )
        RobotSoundEffect.THINK_HUM -> listOf(
            ToneSeg(420.0, 460.0, 150, 0.16, gapAfterMs = 40),
            ToneSeg(460.0, 440.0, 150, 0.14),
        )
        RobotSoundEffect.SHY_PEEK -> listOf(
            ToneSeg(820.0, 1080.0, 90, 0.18, gapAfterMs = 25),
            ToneSeg(960.0, 880.0, 80, 0.16),
        )
        RobotSoundEffect.PROUD_FANFARE -> listOf(
            ToneSeg(523.3, 523.3, 75, 0.25, gapAfterMs = 20),
            ToneSeg(659.3, 659.3, 75, 0.26, gapAfterMs = 20),
            ToneSeg(784.0, 1046.5, 180, 0.30),
        )
        RobotSoundEffect.WHISPER_BOOP -> listOf(
            ToneSeg(600.0, 740.0, 85, 0.14),
        )
    }

    private fun synthesize(segments: List<ToneSeg>, volScale: Double): ShortArray {
        val totalSamples = segments.sumOf { ((it.durationMs + it.gapAfterMs) * SAMPLE_RATE) / 1000 }
        val out = ShortArray(totalSamples.coerceAtLeast(1))
        var cursor = 0
        for (seg in segments) {
            val n = (seg.durationMs * SAMPLE_RATE) / 1000
            var phase = 0.0
            for (i in 0 until n) {
                if (cursor >= out.size) break
                val t = i.toDouble() / n.coerceAtLeast(1)
                // 平滑起落包络（防爆音）
                val env = when {
                    t < 0.12 -> sin((t / 0.12) * (PI / 2.0))
                    t > 0.80 -> sin(((1.0 - t) / 0.20) * (PI / 2.0))
                    else -> 1.0
                }
                val baseFreq = seg.f0 + (seg.f1 - seg.f0) * t
                val vib = if (seg.vibratoHz > 0.0) {
                    seg.vibratoDepth * sin(2.0 * PI * seg.vibratoHz * (i.toDouble() / SAMPLE_RATE))
                } else 0.0
                val freq = (baseFreq + vib).coerceIn(120.0, 4500.0)
                phase += 2.0 * PI * freq / SAMPLE_RATE
                // 基波 + 轻微二次柔和泛音（温暖电子宠物质感）
                val wave = sin(phase) * 0.84 + sin(phase * 2.0) * 0.16
                val sample = (wave * env * seg.volume * volScale * 32767.0).toInt().coerceIn(-32767, 32767)
                out[cursor++] = sample.toShort()
            }
            val gapN = (seg.gapAfterMs * SAMPLE_RATE) / 1000
            cursor = (cursor + gapN).coerceAtMost(out.size)
        }
        return out
    }

    private fun playPcm(pcm: ShortArray) {
        val minBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(pcm.size * 2)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setBufferSizeInBytes(minBuf)
            .setTransferMode(AudioTrack.MODE_STATIC)
            .build()
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            val waitMs = ((pcm.size * 1000L) / SAMPLE_RATE) + 60L
            Thread.sleep(waitMs.coerceAtMost(2_000L))
        } finally {
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }
}
