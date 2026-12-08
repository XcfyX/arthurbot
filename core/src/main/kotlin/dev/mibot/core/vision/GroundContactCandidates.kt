package dev.mibot.core.vision

import dev.mibot.core.state.BoundingBox
import dev.mibot.core.state.DetectedObject
import java.util.Locale

/**
 * A *hypothesis* that the detector box bottom is an object's contact point on a
 * flat floor. This is for checking camera calibration against a tape measure.
 *
 * Never convert these to ForwardClearance/PASSABLE. An occluded or clipped
 * bottom edge has no reliable ground contact; a cropped top is not a height measurement.
 */
data class GroundContactCandidate(
    val className: String,
    val boundingBox: BoundingBox,
    val distance: MetricDistance,
)

/** Limited classes whose visible box bottom may correspond to a floor contact. */
private val GROUND_CANDIDATE_CLASSES = setOf("person", "chair", "couch", "potted plant")

fun groundContactCandidates(
    detections: List<DetectedObject>,
    calibration: CameraIntrinsics?,
    capturedAtMs: Long,
): List<GroundContactCandidate> {
    if (calibration?.isUsable() != true) return emptyList()
    return detections.asSequence()
        .filter { it.className.lowercase(Locale.ROOT) in GROUND_CANDIDATE_CLASSES }
        .filter { it.confidence >= 0.45 }
        .filter { it.boundingBox.bottom in 0.55..0.965 &&
            it.boundingBox.area >= 0.006 }
        .mapNotNull { detected ->
            val estimate = groundContactRange(detected.boundingBox, calibration, capturedAtMs,
                // Unverified contact point: cap confidence until real-world validation.
                confidence = (detected.confidence * 0.45).coerceAtMost(0.45),
                maxRangeM = 5.0)
            val metric = (estimate as? RangingOutcome.Measured)?.distance ?: return@mapNotNull null
            GroundContactCandidate(detected.className, detected.boundingBox, metric)
        }
        .take(8)
        .toList()
}
