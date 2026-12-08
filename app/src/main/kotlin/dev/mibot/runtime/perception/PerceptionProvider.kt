package dev.mibot.runtime.perception

import android.content.Context
import android.graphics.Bitmap
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.objectdetector.ObjectDetector
import dev.mibot.core.perception.normalizedVisualBox
import dev.mibot.core.state.DetectedObject

/** Providers borrow upright pixels; caller retains ownership for depth and video consumers. */
interface PerceptionProvider : AutoCloseable {
    val source: String
    fun detect(image: Bitmap): List<DetectedObject>
}

class MediaPipePerceptionProvider(context: Context) : PerceptionProvider {
    companion object { const val SOURCE = "mediapipe/efficientdet-lite0-int8/cpu" }
    override val source = SOURCE
    private val detector = ObjectDetector.createFromOptions(context,
        ObjectDetector.ObjectDetectorOptions.builder()
            .setBaseOptions(BaseOptions.builder().setModelAssetPath("efficientdet-lite0-int8.tflite")
                .setDelegate(Delegate.CPU).build())
            .setRunningMode(RunningMode.IMAGE).setScoreThreshold(.35f).setMaxResults(16).build())

    // MPImage.close() recycles its Bitmap. Give MediaPipe an owned copy so the
    // single CameraX frame remains readable by the depth/calibration consumers.
    override fun detect(image: Bitmap): List<DetectedObject> = BitmapImageBuilder(
        image.copy(Bitmap.Config.ARGB_8888, false)
    ).build().use { input ->
        detector.detect(input).detections().mapNotNull { detection ->
            val category = detection.categories().maxByOrNull { it.score() } ?: return@mapNotNull null
            val label = category.categoryName()
            val score = category.score().toDouble()
            val rect = detection.boundingBox()
            if (label.isBlank() || label == "???" || label.length > 80 || !score.isFinite() || score !in 0.0..1.0 ||
                listOf(rect.left, rect.top, rect.right, rect.bottom).any { !it.isFinite() }) return@mapNotNull null
            val box = normalizedVisualBox(rect.left.toDouble(), rect.top.toDouble(), rect.right.toDouble(),
                rect.bottom.toDouble(), image.width, image.height) ?: return@mapNotNull null
            DetectedObject(label, score, box)
        }
    }

    override fun close() = detector.close()
}
