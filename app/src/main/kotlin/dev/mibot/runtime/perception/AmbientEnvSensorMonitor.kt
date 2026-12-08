package dev.mibot.runtime.perception

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class AmbientEnvState(
    val ambientLux: Float? = null,
    val isDarkRoom: Boolean = false,
    val beatPulse: Float = 0f,
    val isMusicPlaying: Boolean = false,
)

/**
 * 米 9 环境光传感器 + 音乐节拍能量联动监控器：
 * - 关灯（lux < 6 持续）切入暗夜暖色护眼并回调 [onLightsOff]；
 * - 天亮/开灯（lux > 35 从暗房恢复）回调 [onMorningLightsOn] 触发打哈欠唤醒；
 * - 接收麦克风 RMS 能量，自适应噪底检测音乐鼓点节拍并回调 [onMusicBeat] 驱动眼睛律动与云台轻摇。
 */
class AmbientEnvSensorMonitor(
    context: Context,
    private val onLightsOff: (() -> Unit)? = null,
    private val onMorningLightsOn: (() -> Unit)? = null,
    private val onMusicBeat: ((beatStrength: Float) -> Unit)? = null,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val lightSensor: Sensor? = sensorManager?.getDefaultSensor(Sensor.TYPE_LIGHT)

    private val _state = MutableStateFlow(AmbientEnvState())
    val state: StateFlow<AmbientEnvState> = _state.asStateFlow()

    private var emaLux: Float? = null
    private var darkSinceMs: Long = 0L
    private var brightSinceMs: Long = 0L
    private var noiseFloorRms: Float = 0.02f
    private var recentBeatTimes = ArrayDeque<Long>()
    private var lastBeatAtMs: Long = 0L

    fun start() {
        val sm = sensorManager ?: return
        val sensor = lightSensor ?: return
        runCatching {
            sm.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)
        }
    }

    fun stop() {
        runCatching { sensorManager?.unregisterListener(this) }
    }

    override fun onSensorChanged(event: SensorEvent?) {
        if (event?.sensor?.type != Sensor.TYPE_LIGHT) return
        val raw = event.values.firstOrNull()?.takeIf { it.isFinite() && it >= 0f } ?: return
        val now = System.currentTimeMillis()
        val smoothed = emaLux?.let { it * 0.78f + raw * 0.22f } ?: raw
        emaLux = smoothed

        val wasDark = _state.value.isDarkRoom
        var nextDark = wasDark

        if (smoothed < 6f) {
            brightSinceMs = 0L
            if (darkSinceMs == 0L) darkSinceMs = now
            if (!wasDark && now - darkSinceMs >= 8_000L) {
                nextDark = true
                onLightsOff?.invoke()
            }
        } else if (smoothed > 35f) {
            darkSinceMs = 0L
            if (brightSinceMs == 0L) brightSinceMs = now
            if (wasDark && now - brightSinceMs >= 5_000L) {
                nextDark = false
                onMorningLightsOn?.invoke()
            }
        }

        _state.value = _state.value.copy(
            ambientLux = smoothed,
            isDarkRoom = nextDark,
        )
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    /**
     * 喂入实时麦克风归一化 RMS（0..1），自动追踪噪底并识别节奏性音乐节拍。
     */
    fun updateMicRms(rms: Float, nowMs: Long = System.currentTimeMillis()) {
        val clean = rms.coerceIn(0f, 1f)
        noiseFloorRms = noiseFloorRms * 0.96f + clean * 0.04f
        val threshold = (noiseFloorRms * 1.65f).coerceAtLeast(0.08f)
        var pulse = (_state.value.beatPulse * 0.72f).coerceAtLeast(0f)

        if (clean > threshold && nowMs - lastBeatAtMs >= 320L) {
            lastBeatAtMs = nowMs
            recentBeatTimes.addLast(nowMs)
            while (recentBeatTimes.isNotEmpty() && nowMs - recentBeatTimes.first() > 4_000L) {
                recentBeatTimes.removeFirst()
            }
            pulse = ((clean - threshold) / (1f - threshold + 0.01f)).coerceIn(0.25f, 1f)
            if (recentBeatTimes.size >= 4) {
                onMusicBeat?.invoke(pulse)
            }
        } else {
            while (recentBeatTimes.isNotEmpty() && nowMs - recentBeatTimes.first() > 4_000L) {
                recentBeatTimes.removeFirst()
            }
        }

        val musicPlaying = recentBeatTimes.size >= 4
        _state.value = _state.value.copy(
            beatPulse = if (musicPlaying) pulse else 0f,
            isMusicPlaying = musicPlaying,
        )
    }
}
