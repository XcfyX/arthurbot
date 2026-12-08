package dev.mibot.runtime.perception

import android.content.Context
import android.graphics.Bitmap
import android.graphics.RectF
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.facedetector.FaceDetector
import com.google.mediapipe.tasks.vision.imageembedder.ImageEmbedder
import dev.mibot.core.perception.normalizedVisualBox
import dev.mibot.core.state.BoundingBox
import dev.mibot.core.vision.FaceEmbedding
import dev.mibot.core.vision.IdentityRegistry
import dev.mibot.core.vision.InteractionIdentity

/**
 * Android face detection + descriptor extraction, strictly on-device.
 *
 * ## Privacy / network rule
 * Everything here runs locally on the phone. This file references no HTTP client, socket, or upload
 * path: face crops are converted to an [FaceEmbedding] descriptor and the pixels are recycled. There
 * is no code path that transmits face data. Do not add one.
 *
 * ## Models
 * No model weights are committed or downloaded by this file. Two `.tflite` assets must be shipped in
 * `app/src/main/assets/` (see [MediaPipeFaceIdentityProvider] constants for the recommended pair).
 * When an asset is missing the provider reports [FaceIdentityOutcome.Unavailable] and never throws.
 *
 * ## Scope
 * Output feeds personalisation via [dev.mibot.core.vision.IdentityRegistry]. It is NOT a motion
 * safety signal and must not be routed to [dev.mibot.core.safety.SafetyValidator].
 */
sealed interface FaceIdentityOutcome {
    /** A face was found and a descriptor extracted. [faceBox] is normalised 0..1 in the upright frame. */
    data class Detected(val faceBox: BoundingBox, val confidence: Double, val embedding: FaceEmbedding) : FaceIdentityOutcome

    /** No face in this frame. Not an error. */
    object NoFace : FaceIdentityOutcome

    /** A model asset is missing or the backend failed to initialise: degrade gracefully, never crash. */
    data class Unavailable(val reason: String) : FaceIdentityOutcome

    /** A transient per-frame inference failure. */
    data class Failed(val reason: String) : FaceIdentityOutcome
}

/** One local pass over an upright frame. Implementations must never perform network I/O. */
interface FaceIdentityProvider : AutoCloseable {
    /** Diagnostics label, not an identity. */
    val source: String

    /** False when a required model asset is missing; callers then skip identity features. */
    val available: Boolean

    fun embed(uprightFrame: Bitmap): FaceIdentityOutcome
}

/**
 * MediaPipe (BlazeFace detection + image embedder) implementation.
 *
 * Recommended shipping pair, placed in `app/src/main/assets/`:
 *  - detection: MediaPipe `face_detection_short_range.tflite` (BlazeFace, ~230 KB)
 *  - descriptor: a face-recognition TFLite model, e.g. MobileFaceNet or FaceNet-lite, 128-d or 512-d
 *
 * The embedder is deliberately pluggable: the pipeline is detect -> crop -> embed, so swapping in a
 * dedicated face-recognition model (preferred for real accuracy) needs no change to callers. The
 * generic MediaPipe image embedder is wired here only as a load/infer scaffold.
 */
class MediaPipeFaceIdentityProvider(
    context: Context,
    private val detectionModelAsset: String = FACE_DETECTION_MODEL,
    private val embedderModelAsset: String = FACE_EMBEDDER_MODEL,
) : FaceIdentityProvider {

    companion object {
        const val FACE_DETECTION_MODEL = "face_detection_short_range.tflite"
        const val FACE_EMBEDDER_MODEL = "mobile_face_net.tflite"
        const val SOURCE = "mediapipe/face-detect+embed/cpu"
        private const val MIN_FACE_CONFIDENCE = 0.5f
        private const val MIN_CROP_PIXELS = 4
    }

    override val source: String = SOURCE

    // Initialisation is best-effort: a missing asset yields null and a graceful Unavailable, never a crash.
    private val detector: FaceDetector? = runCatching {
        FaceDetector.createFromOptions(context, FaceDetector.FaceDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(detectionModelAsset)
                .setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.IMAGE)
            .setMinDetectionConfidence(MIN_FACE_CONFIDENCE)
            .build())
    }.getOrNull()

    private val embedder: ImageEmbedder? = runCatching {
        ImageEmbedder.createFromOptions(context, ImageEmbedder.ImageEmbedderOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath(embedderModelAsset)
                .setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.IMAGE)
            .setL2Normalize(true)
            .setQuantize(false)
            .build())
    }.getOrNull()

    override val available: Boolean = detector != null && embedder != null

    override fun embed(uprightFrame: Bitmap): FaceIdentityOutcome {
        val faceDetector = detector
            ?: return FaceIdentityOutcome.Unavailable("face detection model '$detectionModelAsset' missing")
        val imageEmbedder = embedder
            ?: return FaceIdentityOutcome.Unavailable("face embedder model '$embedderModelAsset' missing")
        return runCatching { infer(faceDetector, imageEmbedder, uprightFrame) }
            .getOrElse { FaceIdentityOutcome.Failed("${it.javaClass.simpleName}: ${it.message.orEmpty().take(120)}") }
    }

    private fun infer(faceDetector: FaceDetector, imageEmbedder: ImageEmbedder, frame: Bitmap): FaceIdentityOutcome {
        BitmapImageBuilder(frame).build().use { input ->
            val faces = faceDetector.detect(input).detections()
            val face = faces.maxByOrNull { detection ->
                detection.categories().maxOfOrNull { it.score() } ?: 0f
            } ?: return FaceIdentityOutcome.NoFace

            val confidence = (face.categories().maxOfOrNull { it.score() } ?: 0f).toDouble()
            val rect = face.boundingBox()
            val faceBox = normalizedVisualBox(rect.left.toDouble(), rect.top.toDouble(),
                rect.right.toDouble(), rect.bottom.toDouble(), frame.width, frame.height)
                ?: return FaceIdentityOutcome.NoFace

            val crop = crop(frame, rect) ?: return FaceIdentityOutcome.NoFace
            try {
                BitmapImageBuilder(crop).build().use { cropImage ->
                    val embedding = imageEmbedder.embed(cropImage).embeddingResult().embeddings().firstOrNull()
                        ?: return FaceIdentityOutcome.Failed("embedder returned no embedding")
                    val values = embedding.floatEmbedding()
                    if (values == null || values.isEmpty()) {
                        return FaceIdentityOutcome.Failed("embedder returned an empty descriptor")
                    }
                    // FaceEmbedding re-validates finiteness/norm, so a broken model cannot poison the registry.
                    return runCatching { FaceEmbedding.of(values) }
                        .map { FaceIdentityOutcome.Detected(faceBox, confidence, it) }
                        .getOrElse { FaceIdentityOutcome.Failed("invalid descriptor: ${it.message}") }
                }
            } finally {
                crop.recycle()
            }
        }
    }

    /** Crops the detected face; returns null for a degenerate box. Caller owns the returned bitmap. */
    private fun crop(frame: Bitmap, rect: RectF): Bitmap? {
        val left = rect.left.toInt().coerceIn(0, frame.width - 1)
        val top = rect.top.toInt().coerceIn(0, frame.height - 1)
        val right = rect.right.toInt().coerceIn(left + 1, frame.width)
        val bottom = rect.bottom.toInt().coerceIn(top + 1, frame.height)
        if (right - left < MIN_CROP_PIXELS || bottom - top < MIN_CROP_PIXELS) return null
        return runCatching { Bitmap.createBitmap(frame, left, top, right - left, bottom - top) }.getOrNull()
    }

    override fun close() {
        runCatching { detector?.close() }
        runCatching { embedder?.close() }
    }
}

/**
 * Bridges a local outcome to the core contract: recognise the descriptor against [registry].
 * Returns null when there is no usable embedding (no face / model unavailable / failure).
 *
 * The returned [InteractionIdentity] is an interaction fact only — do not feed it to safety.
 */
fun FaceIdentityOutcome.recognizeWith(registry: IdentityRegistry): InteractionIdentity? =
    (this as? FaceIdentityOutcome.Detected)?.let { registry.recognize(it.embedding) }

/** Bridges a local outcome to the core contract: enrol the descriptor under [personId]. */
fun FaceIdentityOutcome.enrollInto(registry: IdentityRegistry, personId: String) =
    (this as? FaceIdentityOutcome.Detected)?.let { registry.register(personId, it.embedding) }
