package dev.mibot.runtime.perception

import dev.mibot.core.vision.FloorRayEvidence
import dev.mibot.core.vision.MetricDistance
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * An immutable, bounded metric observation from the one camera session.
 * Only a verified calibration can supply floor rays or obstacle ranges.
 * This is vision evidence; odometry alignment and movement permission are separate.
 */
internal data class CameraObstacleHit(
    val range: MetricDistance,
    val bearingRad: Double,
    val radiusM: Double,
    val dynamic: Boolean,
)

internal data class VisionNavigationFrame(
    val capturedAtMs: Long,
    val frontFacing: Boolean,
    val verifiedCalibration: Boolean,
    val rays: List<FloorRayEvidence>,
    val obstacles: List<CameraObstacleHit>,
)

internal object VisionNavigationFrames {
    private val mutable = MutableStateFlow<VisionNavigationFrame?>(null)
    val latest = mutable.asStateFlow()
    fun publish(frame: VisionNavigationFrame) { mutable.value = frame }
    fun reset() { mutable.value = null }
}
