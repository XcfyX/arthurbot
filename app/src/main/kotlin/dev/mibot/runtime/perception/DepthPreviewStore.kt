package dev.mibot.runtime.perception

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Latest relative-depth diagnostics; never enters motion/clearance contracts. */
internal data class DepthPreview(
    val capturedAtMs: Long,
    val inferenceMs: Long,
    val model: String,
    val pixels: List<Int>, // 32x32 values in 0..255
    val error: String? = null,
    val modelOutput: DepthModelOutput? = null,
)

internal object DepthPreviewStore {
    private val mutable = MutableStateFlow<DepthPreview?>(null)
    val latest = mutable.asStateFlow()

    fun reset() { mutable.value = null }

    fun unavailable(timestampMs: Long, reason: String) {
        mutable.value = DepthPreview(timestampMs, 0L, "unavailable", emptyList(), reason)
    }

    fun publish(map: DepthModelOutput, capturedAtMs: Long, elapsedMs: Long, label: String) {
        val samples = FloatArray(32 * 32) { index ->
            val x = (index % 32) * map.width / 32 + map.width / 64
            val y = (index / 32) * map.height / 32 + map.height / 64
            map.values[y.coerceAtMost(map.height - 1) * map.width + x.coerceAtMost(map.width - 1)]
        }
        val good = samples.filter { it.isFinite() }.sorted()
        if (good.size < samples.size / 2 || good.lastOrNull() == null) {
            unavailable(capturedAtMs, "invalid depth map")
            return
        }
        val low = good[(good.size * .02).toInt().coerceIn(0, good.lastIndex)]
        val high = good[(good.size * .98).toInt().coerceIn(0, good.lastIndex)]
        if (high - low <= 1e-6f) {
            unavailable(capturedAtMs, "flat depth map")
            return
        }
        mutable.value = DepthPreview(capturedAtMs, elapsedMs, label,
            samples.map { value ->
                if (!value.isFinite()) 0 else (((value - low) / (high - low))
                    .coerceIn(0f, 1f) * 255f).toInt()
            }, modelOutput = map)
    }
}
