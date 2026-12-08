package dev.mibot.runtime.perception

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import dev.mibot.core.state.DetectedObject
import dev.mibot.core.state.Pose
import dev.mibot.core.state.WorldStateStore
import dev.mibot.core.vision.CameraIntrinsics
import dev.mibot.core.vision.DistanceSource
import dev.mibot.core.vision.GroundOcclusionDetector
import dev.mibot.core.vision.MetricDistance
import dev.mibot.core.vision.groundContactCandidates
import dev.mibot.core.vision.DepthFloorRayEstimator
import kotlin.math.abs
import kotlin.math.atan
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Optional P0 depth consumer of the existing CameraX upright bitmap. No camera
 * ownership and no motor commands. Keeps model and worker lifetimes out of
 * AndroidPerception so app-side CameraX recovery can change independently.
 */
internal class VisionDepthPipeline(
    private val context: Context,
    private val world: WorldStateStore,
) : AutoCloseable {
    private val worker = Executors.newSingleThreadExecutor { Thread(it, "MiBotVisionDepth") }
    private val busy = AtomicBoolean(false)
    private val generation = AtomicLong()
    @Volatile private var requested = false
    @Volatile private var closed = false
    private var lastCapturedAtMs = -2000L // only modified from the CameraX analysis thread
    private var capture: DepthCapture? = null // owned exclusively by worker
    /** Last valid frame's occlusion hits plus its time/pose; worker-thread only. */
    private val occlusionConfirmation = OcclusionConfirmation()

    fun setRequested(enabled: Boolean) {
        if (closed) return
        requested = enabled
        if (!enabled) {
            invalidate("INACTIVE")
            runCatching {
                worker.execute {
                    capture?.close()
                    capture = null
                }
            }
        }
    }

    /**
     * Called before bitmap conversion, so dormant depth adds no camera processing.
     * 700 ms keeps map evidence continuous without queueing inference: [busy] already
     * prevents a second frame when the previous inference has not finished.
     */
    fun wantsFrame(atMs: Long, tooHot: Boolean): Boolean =
        requested && !closed && !tooHot && !busy.get() &&
            atMs - lastCapturedAtMs >= 700L

    /**
     * Copies an already upright frame, at most one at a time; video encoding
     * and 2D object detection never wait on model inference.
     */
    fun onFrame(
        upright: Bitmap, capturedAtMs: Long, frontFacing: Boolean,
        objects: List<DetectedObject>, stillCurrentCameraFrame: () -> Boolean,
    ) {
        if (!stillCurrentCameraFrame() || !wantsFrame(capturedAtMs, false) ||
            !busy.compareAndSet(false, true)) return
        lastCapturedAtMs = capturedAtMs
        // Pose at the instant this frame was accepted, not when the depth worker gets to it.
        val framePose = world.value.body.pose
        val pixelWidth = upright.width
        val pixelHeight = upright.height
        val token = generation.get()
        val image = runCatching { upright.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        if (image == null) {
            busy.set(false)
            return
        }
        try {
            worker.execute {
                try {
                    if (token != generation.get() || !requested || !stillCurrentCameraFrame()) return@execute
                    val model = capture ?: DepthCapture(context, MidasLiteRtRunnerFactory())
                        .also { capture = it }
                    val startedAt = SystemClock.elapsedRealtime()
                    val inference = model.inferFrame(image, capturedAtMs)
                    val durationMs = SystemClock.elapsedRealtime() - startedAt
                    if (requested && !closed && generation.get() == token &&
                        stillCurrentCameraFrame()) {
                        if (inference.map != null &&
                            inference.estimate.availability == dev.mibot.core.vision.DepthAvailability.RELATIVE_ONLY) {
                            DepthPreviewStore.publish(inference.map, capturedAtMs, durationMs,
                                inference.modelLabel)
                            val verified = GroundCameraCalibration.verified(context, frontFacing)
                            val intrinsic = if (verified) GroundCameraCalibration.read(
                                context, frontFacing, pixelWidth, pixelHeight) else null
                            val rays = if (verified) DepthFloorRayEstimator.estimate(
                                inference.map.values, inference.map.width, inference.map.height,
                                intrinsic, objects, capturedAtMs) else emptyList()
                            val hits = if (verified && intrinsic != null) {
                                obstacleHits(objects, intrinsic, inference.map,
                                    pixelWidth, capturedAtMs, framePose)
                            } else emptyList()
                            if (requested && !closed && generation.get() == token &&
                                stillCurrentCameraFrame()) {
                                VisionNavigationFrames.publish(VisionNavigationFrame(capturedAtMs,
                                    frontFacing, verified, rays, hits))
                            }
                        } else {
                            DepthPreviewStore.unavailable(capturedAtMs,
                                inference.estimate.reason ?: "model unavailable")
                            VisionNavigationFrames.reset()
                        }
                    }
                } catch (e: Exception) {
                    if (requested && !closed && generation.get() == token &&
                        stillCurrentCameraFrame()) {
                        DepthPreviewStore.unavailable(capturedAtMs,
                            "Depth: " + e.javaClass.simpleName)
                        // The inference that would have refreshed the navigation frame failed,
                        // so the previous frame must not stay live as current obstacle evidence.
                        VisionNavigationFrames.reset()
                        occlusionConfirmation.reset()
                    }
                } finally {
                    image.recycle()
                    busy.set(false)
                }
            }
        } catch (_: RejectedExecutionException) {
            image.recycle()
            busy.set(false)
        }
    }

    /**
     * Two independent obstacle sources, merged:
     *  - COCO ground-contact boxes give a metric range for classes the detector really
     *    knows (person, chair, couch, potted plant);
     *  - ground occlusion finds anything standing on the floor that is measurably nearer
     *    than this frame's calibrated floor profile, and needs no class at all — a
     *    cardboard box is not a COCO category.
     *
     * An occlusion hit needs two consecutive frames before it becomes a map obstacle:
     * one relative-depth frame is evidence, not a blocker.
     */
    private fun obstacleHits(
        objects: List<DetectedObject>,
        intrinsic: CameraIntrinsics,
        map: DepthModelOutput,
        pixelWidth: Int,
        capturedAtMs: Long,
        pose: Pose,
    ): List<CameraObstacleHit> {
        val hits = ArrayList<CameraObstacleHit>()
        for (c in groundContactCandidates(objects, intrinsic, capturedAtMs)) {
            val pixelsX = (c.boundingBox.left + c.boundingBox.right) * .5 * pixelWidth
            val bearing = atan((intrinsic.principalPointXPx - pixelsX) / intrinsic.focalLengthPx)
            hits += CameraObstacleHit(c.distance.copy(
                confidence = (c.distance.confidence * 1.8).coerceAtMost(.8)
            ), bearing, radiusM = .16, dynamic = c.className == "person")
        }
        val raw = GroundOcclusionDetector.detect(
            map.values, map.width, map.height, intrinsic, capturedAtMs)
        val scanValid = GroundOcclusionDetector.lastScanValid
        val confirmed = occlusionConfirmation.confirm(raw, scanValid, capturedAtMs, pose)
        android.util.Log.i("MiBotVision", "occl " + GroundOcclusionDetector.lastDiagnostic +
            " valid=" + scanValid + " raw=" + raw.size + " confirmed=" + confirmed.size +
            " " + confirmed.joinToString(", ") {
                String.format(java.util.Locale.US, "%.2fm@%+.2frad(c=%.2f)",
                    it.rangeM, it.bearingRad, it.confidence)
            })
        for (o in confirmed) {
            // A detector box already placed an obstacle here; do not double-count it.
            if (hits.any { abs(it.bearingRad - o.bearingRad) < .08 &&
                    abs(it.range.meters - o.rangeM) < .45 }) continue
            hits += CameraObstacleHit(
                MetricDistance(o.rangeM, o.uncertaintyMeters,
                    DistanceSource.MONOCULAR_FLOOR_OCCLUSION, o.observedAtMs, o.confidence),
                o.bearingRad, radiusM = .12, dynamic = false)
        }
        return hits
    }

    /** These debug-only geometrical candidates never authorize motion. */
    fun observeObjects(        detections: List<DetectedObject>,
        frontFacing: Boolean,
        width: Int,
        height: Int,
        capturedAtMs: Long,
    ) {
        if (!requested || closed) return
        val mount = GroundCameraCalibration.readMount(context, frontFacing)
        val intrinsic = GroundCameraCalibration.read(context, frontFacing, width, height)
        val candidates = groundContactCandidates(detections, intrinsic, capturedAtMs)
        if (!requested || closed) return
        world.update { state -> state.copy(perception = state.perception.copy(
            groundContactCandidates = candidates,
            groundContactStatus = when {
                mount == null -> "CALIBRATION_REQUIRED"
                intrinsic == null -> "LENS_METADATA_UNAVAILABLE"
                else -> "UNVERIFIED_GROUND_CONTACT"
            }
        )) }
    }

    /** Camera stop, switch or invalid frame invalidates all prior visual results. */
    fun invalidate(status: String) {
        generation.incrementAndGet()
        occlusionConfirmation.reset()
        DepthPreviewStore.reset()
        VisionNavigationFrames.reset()
        world.update { it.copy(perception = it.perception.copy(
            groundContactCandidates = emptyList(), groundContactStatus = status
        )) }
    }

    override fun close() {
        if (closed) return
        closed = true
        requested = false
        invalidate("INACTIVE")
        runCatching {
            worker.execute {
                capture?.close()
                capture = null
            }
        }
        worker.shutdown()
    }
}
