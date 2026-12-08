package dev.mibot.runtime.perception

import android.content.Context
import android.graphics.Bitmap
import dev.mibot.core.vision.DepthEstimate
import dev.mibot.core.vision.RelativeDepth

/**
 * Android-side monocular depth inference for Mi 9 (Snapdragon 855, 6 GB RAM), entirely on-device.
 *
 * Design notes / why this file is only an interface plus a loader:
 *  - The project does not currently declare a TensorFlow Lite (or LiteRT) interpreter dependency, and
 *    this task must not modify existing build files. So the actual interpreter is injected through
 *    [DepthModelRunner], a small TFLite-style abstraction. When a TFLite/LiteRT dependency is added,
 *    a thin adapter implementing [DepthModelRunner] (Interpreter + ByteBuffer + output tensor) can be
 *    dropped in without touching this contract or the `core` vision package.
 *  - NO large model file is downloaded or committed here (repository size). [AssetDepthModelRunnerFactory]
 *    only *locates* a model asset; if it is absent the capture path degrades to UNAVAILABLE.
 *  - NO paid cloud vision API is used. Inference is local to the phone.
 *  - Recommended model classes for a 855-class device: monocular relative-depth / inverse-depth
 *    networks such as MiDaS-small (MiDaS v2.1 small), Depth Anything V2 small, or FastDepth, exported
 *    to TFLite. Preferred quantization direction: post-training full-integer INT8 (weights + activations)
 *    with a representative dataset, falling back to float16 if INT8 accuracy degrades; the 855's Hexagon
 *    DSP / NNAPI delegate can then accelerate INT8. Expect roughly 256x256 or 320x320 input to keep a
 *    usable frame rate on the CPU path. Output is INVERSE (relative) depth: larger means closer, and it
 *    is dimensionless until calibrated by a separate metric path (see `core` `MonocularRanging`).
 *
 * What this class guarantees:
 *  - Missing / empty / unreadable model -> [DepthEstimate] with availability UNAVAILABLE, never a crash.
 *  - Any runner exception or non-finite model output -> UNAVAILABLE with a reason, never a guessed number.
 *  - A successful run yields RELATIVE_ONLY depth (dimensionless), NEVER meters. Metric distances must be
 *    produced by a calibrated path; a relative depth is not a distance and is not a safety credential.
 */

/** One frame's raw model output: a row-major inverse-depth map, `width * height` values. */
class DepthModelOutput(val width: Int, val height: Int, val values: FloatArray) {
    init {
        require(width > 0 && height > 0) { "depth output dimensions must be positive" }
        require(values.size == width * height) { "values.size=${values.size} != ${width * height}" }
    }
}

/**
 * TFLite-style runner. Implementations own the interpreter lifecycle and must be safe to close once.
 * `run` returns null when the frame cannot be processed (never throws for ordinary inference failure).
 */
interface DepthModelRunner : AutoCloseable {
    val inputWidth: Int
    val inputHeight: Int

    /** Model/asset label for diagnostics, e.g. "midas-small-int8/nnapi". */
    val label: String

    fun run(input: Bitmap): DepthModelOutput?
}

/** Creates a runner, or returns null when the model asset is missing/unusable. Must not throw. */
fun interface DepthModelRunnerFactory {
    fun create(context: Context): DepthModelRunner?
}

/**
 * Loads a depth model from app assets. Returns null (=> UNAVAILABLE) when the asset is absent, empty,
 * or cannot be listed. Never downloads anything and never throws.
 */
class AssetDepthModelRunnerFactory(
    private val assetPath: String = DEFAULT_ASSET_PATH,
    private val delegate: (Context, String, Int, Int) -> DepthModelRunner? = { _, _, _, _ -> null },
) : DepthModelRunnerFactory {

    companion object {
        /** Drop a quantized model here to enable depth; absent by default to keep the repo small. */
        const val DEFAULT_ASSET_PATH = "depth/midas_small_int8.tflite"
    }

    override fun create(context: Context): DepthModelRunner? = runCatching {
        // Probe existence without reading the whole (potentially large) model into memory: a missing
        // asset throws FileNotFoundException, which runCatching maps to null (=> UNAVAILABLE).
        val present = context.assets.open(assetPath).use { it.read() >= 0 }
        if (!present) null else delegate(context, assetPath, 0, 0)
    }.getOrNull()
}

/** Configuration for [DepthCapture]; kept small and explicit. */
data class DepthCaptureConfig(
    /** Fraction of the frame (centered) used to aggregate the relative-depth reading. */
    val centerRegionFraction: Double = 0.4,
    /** Minimum fraction of finite, positive model outputs required to accept a frame. */
    val minValidFraction: Double = 0.5,
) {
    init {
        require(centerRegionFraction.isFinite() && centerRegionFraction in 0.0..1.0)
        require(minValidFraction.isFinite() && minValidFraction in 0.0..1.0)
    }
}

/**
 * Depth capture façade. Wire it with an [AssetDepthModelRunnerFactory] (or a test double). All failures
 * surface as UNAVAILABLE [DepthEstimate]s carrying a reason string; the class never throws at runtime.
 */
class DepthCapture(
    private val context: Context,
    private val runnerFactory: DepthModelRunnerFactory,
    private val config: DepthCaptureConfig = DepthCaptureConfig(),
) : AutoCloseable {

    private val slot = DepthRunnerSlot { runnerFactory.create(context) }

    /** True when a usable model runner was created. False means every estimate is UNAVAILABLE. */
    val isModelAvailable: Boolean
        get() = slot.isAvailable()

    /**
     * Run monocular depth on an upright frame and map it onto the shared `core` contract.
     * Returns RELATIVE_ONLY on success, UNAVAILABLE (with reason) on any problem.
     */
    data class Inference(val estimate: DepthEstimate, val map: DepthModelOutput?,
        val modelLabel: String = "unavailable")

    /** The map is relative inverse depth, never metres. Kept for later calibrated mapping. */
    fun inferFrame(frame: Bitmap, timestampMs: Long): Inference {
        val result = slot.execute { model ->
            runCatching { model.run(frame) }.getOrNull()?.let { it to model.label }
        }
        return when (result) {
            DepthRunnerResult.Closed -> Inference(
                DepthEstimate.unavailable(timestampMs, "capture was closed"), null)
            DepthRunnerResult.Unavailable -> Inference(
                DepthEstimate.unavailable(timestampMs, "model missing or runtime unavailable"), null)
            is DepthRunnerResult.Ok -> {
                val output = result.value
                if (output == null) Inference(
                    DepthEstimate.unavailable(timestampMs, "model inference failed"), null)
                else Inference(toEstimate(output.first, timestampMs, output.second),
                    output.first, output.second)
            }
        }
    }

    fun estimate(frame: Bitmap, timestampMs: Long): DepthEstimate =
        inferFrame(frame, timestampMs).estimate

    /**
     * Aggregate the model's inverse-depth map over a centered region into a single dimensionless
     * [RelativeDepth]. Values are normalized so the largest finite response maps to 1.0, keeping the
     * result strictly positive as [RelativeDepth] requires. This is NOT a distance.
     */
    fun toEstimate(output: DepthModelOutput, timestampMs: Long, label: String = "depth-model"): DepthEstimate {
        val fraction = config.centerRegionFraction
        val x0 = ((output.width * (1 - fraction)) / 2).toInt().coerceIn(0, output.width - 1)
        val x1 = (output.width - x0).coerceAtLeast(x0 + 1)
        val y0 = ((output.height * (1 - fraction)) / 2).toInt().coerceIn(0, output.height - 1)
        val y1 = (output.height - y0).coerceAtLeast(y0 + 1)

        val region = ArrayList<Double>((x1 - x0) * (y1 - y0))
        for (y in y0 until y1) for (x in x0 until x1) {
            val v = output.values[y * output.width + x].toDouble()
            if (v.isFinite() && v > 0.0) region += v
        }
        val regionArea = (x1 - x0) * (y1 - y0)
        if (region.isEmpty()) return DepthEstimate.unavailable(timestampMs, "no finite positive depth outputs")
        if (region.size.toDouble() / regionArea < config.minValidFraction) {
            return DepthEstimate.unavailable(timestampMs,
                "too few valid depth outputs (${region.size}/$regionArea)")
        }
        val sorted = region.sorted()
        val median = sorted[sorted.size / 2]
        val peak = sorted.last()
        if (peak <= 0.0) return DepthEstimate.unavailable(timestampMs, "degenerate depth response")
        val normalized = (median / peak).coerceIn(MIN_DISPARITY, 1.0)
        return DepthEstimate.relativeOnly(timestampMs, RelativeDepth(normalized),
            "monocular relative depth from $label; dimensionless, not meters")
    }

    override fun close() = slot.close()

    private companion object {
        /** Guard against a zero median that would violate RelativeDepth's strict-positivity invariant. */
        const val MIN_DISPARITY = 1e-6
    }
}

/** Result of one model attempt; Closed and Unavailable are distinct so a shutdown is not retried. */
internal sealed interface DepthRunnerResult<out T> {
    data class Ok<T>(val value: T) : DepthRunnerResult<T>
    data object Closed : DepthRunnerResult<Nothing>
    data object Unavailable : DepthRunnerResult<Nothing>
}

/**
 * Owns the single model instance and the closed state.
 *
 * - `create` is attempted **once**. A missing/unusable model used to be retried on every 700 ms
 *   depth frame, recompiling the LiteRT graph (GPU then CPU fallback) in a permanent loop.
 * - [execute] runs the model under the same monitor [close] takes, so close cannot free the
 *   interpreter while an inference is using it. Inference holds the monitor for its duration;
 *   shutdown waits instead of racing a use-after-free.
 */
internal class DepthRunnerSlot(
    private val create: () -> DepthModelRunner?,
) : AutoCloseable {
    private var runner: DepthModelRunner? = null
    private var attempted = false
    private var closed = false

    @Synchronized
    private fun runnerIfAvailable(): DepthModelRunner? {
        if (closed) return null
        runner?.let { return it }
        if (attempted) return null
        attempted = true
        return runCatching { create() }.getOrNull()?.also { runner = it }
    }

    @Synchronized
    fun <T> execute(block: (DepthModelRunner) -> T): DepthRunnerResult<T> {
        runnerIfAvailable()?.let { return DepthRunnerResult.Ok(block(it)) }
        return if (closed) DepthRunnerResult.Closed else DepthRunnerResult.Unavailable
    }

    @Synchronized
    fun isAvailable(): Boolean = runnerIfAvailable() != null

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { runner?.close() }
        runner = null
    }
}
