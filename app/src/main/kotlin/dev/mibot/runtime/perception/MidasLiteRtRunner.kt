package dev.mibot.runtime.perception

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel

/**
 * LiteRT MiDaS v2.1 Small, 256x256 FP16 weights, float32 NHWC I/O.
 * The output is *relative inverse depth*. It must never be treated as metres.
 *
 * Runs only on the dedicated depth worker, not on CameraX's analysis thread.
 */
internal class MidasLiteRtRunner(
    context: Context,
    private val path: String,
    private var backend: Accelerator,
) : DepthModelRunner {
    override val inputWidth: Int = 256
    override val inputHeight: Int = 256
    override val label: String get() = if (backend == Accelerator.GPU) "midas-small-fp16/gpu" else "midas-small-fp16/cpu"

    private val mean = floatArrayOf(.485f, .456f, .406f)
    private val std = floatArrayOf(.229f, .224f, .225f)
    private val pixels = IntArray(256 * 256)
    private val input = FloatArray(256 * 256 * 3)
    private var model: CompiledModel = load(context, backend)
    private var inputs = model.createInputBuffers()
    private var outputs = model.createOutputBuffers()
    private val appContext = context.applicationContext

    private fun load(context: Context, accelerator: Accelerator): CompiledModel =
        CompiledModel.create(context.assets, path, CompiledModel.Options(accelerator), null)

    override fun run(inputBitmap: Bitmap): DepthModelOutput? {
        val scaled = Bitmap.createScaledBitmap(inputBitmap, inputWidth, inputHeight, true)
        try {
            scaled.getPixels(pixels, 0, inputWidth, 0, 0, inputWidth, inputHeight)
            for (i in pixels.indices) {
                val color = pixels[i]
                val j = 3 * i
                input[j] = (Color.red(color) / 255f - mean[0]) / std[0]
                input[j + 1] = (Color.green(color) / 255f - mean[1]) / std[1]
                input[j + 2] = (Color.blue(color) / 255f - mean[2]) / std[2]
            }
            return try {
                invoke()
            } catch (e: Exception) {
                // A GPU may compile but fail at runtime. Fall back once to CPU.
                if (backend != Accelerator.GPU) return null
                closeModel()
                backend = Accelerator.CPU
                model = load(appContext, backend)
                inputs = model.createInputBuffers()
                outputs = model.createOutputBuffers()
                runCatching { invoke() }.getOrNull()
            }
        } finally {
            if (scaled !== inputBitmap) scaled.recycle()
        }
    }

    private fun invoke(): DepthModelOutput? {
        inputs[0].writeFloat(input)
        model.run(inputs, outputs)
        val values = outputs[0].readFloat()
        if (values.size != 256 * 256 || values.any { !it.isFinite() }) return null
        return DepthModelOutput(256, 256, values)
    }

    private fun closeModel() {
        inputs.forEach { runCatching { it.close() } }
        outputs.forEach { runCatching { it.close() } }
        runCatching { model.close() }
    }

    override fun close() = closeModel()
}

/** Try GPU for this fp16 graph; fall back to CPU if the device rejects it. */
internal class MidasLiteRtRunnerFactory : DepthModelRunnerFactory {
    companion object {
        const val ASSET = "depth/midas_small_256_fp16.tflite"
    }
    override fun create(context: Context): DepthModelRunner? {
        val preferred = context.getSharedPreferences("mibot_vision", Context.MODE_PRIVATE)
            .getBoolean("midas_gpu_enabled", true)
        if (preferred) {
            runCatching { MidasLiteRtRunner(context, ASSET, Accelerator.GPU) }.getOrNull()
                ?.let { return it }
        }
        return runCatching { MidasLiteRtRunner(context, ASSET, Accelerator.CPU) }.getOrNull()
    }
}
