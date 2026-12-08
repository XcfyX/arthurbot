package dev.mibot.core.navigation.planning

import dev.mibot.core.link.EspFiniteGoal
import dev.mibot.core.navigation.mapping.GridCellState
import dev.mibot.core.navigation.mapping.OccupancyGrid
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/** Which bumper sector made contact with an undetected low-profile obstacle. */
enum class ContactSide(val label: String) {
    FRONT("正前方"),
    LEFT("左前方"),
    RIGHT("右前方"),
}

/** One motion-inferred contact with an obstacle below the 2D lidar plane (slipper, scale, cable). */
data class InferredContact(
    val side: ContactSide,
    val confidence: Double,
    val reason: String,
    val obstacleWorldX: Double,
    val obstacleWorldY: Double,
    val obstacleRadiusM: Double,
    val lidarWasClear: Boolean,
    val detectedAtMs: Long,
)

/**
 * Infers contact with undetected low-profile floor obstacles (e.g. slippers, bathroom scales,
 * power strips) by combining firmware contact/stall tokens with SLAM pose progress and heading
 * deflection residuals, then projects a temporary virtual obstacle for detour replanning.
 */
object MotionContactDetector {

    private const val MIN_EVAL_DIST_M = 0.15
    private const val PROGRESS_RATIO_STUCK = 0.38
    private const val MIN_SHORTFALL_M = 0.14
    private const val SHORT_REASON_RATIO = 0.50
    private const val DEFLECT_TRIGGER_DEG = 18.0
    private const val DEFLECT_DRAG_RATIO = 0.75
    private const val SIDE_DEFLECT_DEG = 8.0

    fun evaluateStep(
        poseBefore: Pose2D?,
        poseAfter: Pose2D?,
        plannedSteps: List<EspFiniteGoal.Step>,
        firmwareReason: String,
        firmwareSuccess: Boolean,
        grid: OccupancyGrid?,
        nowMs: Long,
        robotRadiusM: Double = 0.20,
    ): InferredContact? {
        if (poseBefore == null || poseAfter == null || plannedSteps.isEmpty()) return null
        // Only forward rolling commands can bump into a forward low obstacle; ignore pure turns or reverse backoffs.
        val hasForwardRoll = plannedSteps.any {
            (it is EspFiniteGoal.Step.Move && it.millimetres > 0) ||
                (it is EspFiniteGoal.Step.Arc && it.radiusMm > 0)
        }
        if (!hasForwardRoll) return null

        val normalizedReason = firmwareReason.trim().uppercase()
        val expectedPose = simulateSteps(poseBefore, plannedSteps)
        val expectedDistM = hypot(expectedPose.xM - poseBefore.xM, expectedPose.yM - poseBefore.yM)
        val actualDistM = hypot(poseAfter.xM - poseBefore.xM, poseAfter.yM - poseBefore.yM)
        val headingDeflectDeg = Math.toDegrees(PoseMath.angleDelta(expectedPose.yawRad, poseAfter.yawRad))
        val lidarClear = grid == null || isForwardPathClear(grid, poseAfter, forwardM = 0.40)

        // Channel 1: Direct firmware stall / asymmetric deflection token.
        val fwSide: ContactSide? = when (normalizedReason) {
            "CONTACT_FRONT" -> ContactSide.FRONT
            "CONTACT_LEFT" -> ContactSide.LEFT
            "CONTACT_RIGHT" -> ContactSide.RIGHT
            "STALL" -> inferSideFromDeflection(headingDeflectDeg)
            else -> null
        }
        if (fwSide != null) {
            return buildContact(
                side = fwSide,
                confidence = 0.95,
                reason = "FW_$normalizedReason",
                poseAfter = poseAfter,
                robotRadiusM = robotRadiusM,
                lidarWasClear = lidarClear,
                nowMs = nowMs,
            )
        }

        if (expectedDistM < MIN_EVAL_DIST_M) return null

        // Channel 2: Severe SLAM progress shortfall (wheel spin on smooth scale or pushing a slipper).
        val shortfallM = expectedDistM - actualDistM
        val ratio = actualDistM / expectedDistM
        val isShortReason = !firmwareSuccess && (normalizedReason == "RUN_SHORT" || normalizedReason == "ARC_SHORT")
        if ((ratio < PROGRESS_RATIO_STUCK && shortfallM >= MIN_SHORTFALL_M) ||
            (isShortReason && ratio < SHORT_REASON_RATIO && shortfallM >= 0.10)
        ) {
            val side = inferSideFromDeflection(headingDeflectDeg)
            return buildContact(
                side = side,
                confidence = if (lidarClear) 0.88 else 0.72,
                reason = "POSE_SHORTFALL_${(ratio * 100).toInt()}PCT",
                poseAfter = poseAfter,
                robotRadiusM = robotRadiusM,
                lidarWasClear = lidarClear,
                nowMs = nowMs,
            )
        }

        // Channel 3: Unexpected yaw deflection + drag during a straight MOVE (grazing a slipper/scale corner).
        val firstMove = plannedSteps.firstOrNull() as? EspFiniteGoal.Step.Move
        if (firstMove != null && firstMove.millimetres >= 200) {
            val straightDeflectDeg = Math.toDegrees(PoseMath.angleDelta(poseBefore.yawRad, poseAfter.yawRad))
            if (abs(straightDeflectDeg) >= DEFLECT_TRIGGER_DEG && ratio < DEFLECT_DRAG_RATIO) {
                val side = inferSideFromDeflection(straightDeflectDeg)
                return buildContact(
                    side = side,
                    confidence = if (lidarClear) 0.82 else 0.68,
                    reason = "YAW_DEFLECT_${straightDeflectDeg.toInt()}DEG",
                    poseAfter = poseAfter,
                    robotRadiusM = robotRadiusM,
                    lidarWasClear = lidarClear,
                    nowMs = nowMs,
                )
            }
        }
        return null
    }

    /**
     * Plans a bounded, rear-clearance-checked backoff step to disengage from the contacted
     * slipper/scale before replanning a detour around the injected virtual obstacle.
     */
    fun planDetourBackoffStep(
        grid: OccupancyGrid?,
        pose: Pose2D,
        side: ContactSide,
        pwm: Int = 75,
    ): EspFiniteGoal.Step? {
        val rearHeading = PoseMath.angleDelta(0.0, pose.yawRad + PI)
        val backPwm = pwm.coerceIn(65, 85)
        if (grid == null || isRayClear(grid, pose.xM, pose.yM, rearHeading, 0.22)) {
            return EspFiniteGoal.Step.Move(millimetres = -120, pwm = backPwm)
        }
        if (isRayClear(grid, pose.xM, pose.yM, rearHeading, 0.12)) {
            return EspFiniteGoal.Step.Move(millimetres = -70, pwm = backPwm)
        }
        // Rear is tight: pivot gently away from the contacted side instead of backing into a wall.
        val turnDeg = when (side) {
            ContactSide.LEFT -> -35
            ContactSide.RIGHT -> 35
            ContactSide.FRONT -> 45
        }
        return EspFiniteGoal.Step.Turn(degrees = turnDeg)
    }

    private fun inferSideFromDeflection(deflectDeg: Double): ContactSide = when {
        // Positive heading = CCW (left). If actual yaw was pushed CW (negative), right wheel snagged.
        deflectDeg <= -SIDE_DEFLECT_DEG -> ContactSide.RIGHT
        deflectDeg >= SIDE_DEFLECT_DEG -> ContactSide.LEFT
        else -> ContactSide.FRONT
    }

    private fun buildContact(
        side: ContactSide,
        confidence: Double,
        reason: String,
        poseAfter: Pose2D,
        robotRadiusM: Double,
        lidarWasClear: Boolean,
        nowMs: Long,
    ): InferredContact {
        val bearingOffsetRad = when (side) {
            ContactSide.FRONT -> 0.0
            ContactSide.LEFT -> Math.toRadians(28.0)
            ContactSide.RIGHT -> Math.toRadians(-28.0)
        }
        val distM = robotRadiusM + 0.10
        val angle = poseAfter.yawRad + bearingOffsetRad
        val obsRadius = if (side == ContactSide.FRONT) 0.16 else 0.14
        return InferredContact(
            side = side,
            confidence = confidence,
            reason = reason,
            obstacleWorldX = poseAfter.xM + cos(angle) * distM,
            obstacleWorldY = poseAfter.yM + sin(angle) * distM,
            obstacleRadiusM = obsRadius,
            lidarWasClear = lidarWasClear,
            detectedAtMs = nowMs,
        )
    }

    private fun isForwardPathClear(grid: OccupancyGrid, pose: Pose2D, forwardM: Double): Boolean =
        isRayClear(grid, pose.xM, pose.yM, pose.yawRad, forwardM)

    private fun isRayClear(
        grid: OccupancyGrid,
        startX: Double,
        startY: Double,
        headingRad: Double,
        distM: Double,
    ): Boolean {
        val steps = maxOf(2, ceil(distM / (grid.resolutionM * 0.6)).toInt())
        for (i in 1..steps) {
            val d = distM * i / steps
            val cell = grid.worldToCell(startX + cos(headingRad) * d, startY + sin(headingRad) * d)
                ?: return false
            if (grid.stateAt(cell.x, cell.y) == GridCellState.OCCUPIED) return false
        }
        return true
    }

    internal fun simulateSteps(start: Pose2D, steps: List<EspFiniteGoal.Step>): Pose2D {
        var x = start.xM
        var y = start.yM
        var yaw = start.yawRad
        for (step in steps) {
            when (step) {
                is EspFiniteGoal.Step.Turn -> {
                    yaw = PoseMath.angleDelta(0.0, yaw + Math.toRadians(step.degrees.toDouble()))
                }
                is EspFiniteGoal.Step.Move -> {
                    val d = step.millimetres / 1000.0
                    x += cos(yaw) * d
                    y += sin(yaw) * d
                }
                is EspFiniteGoal.Step.Arc -> {
                    val r = step.radiusMm / 1000.0
                    val sweep = Math.toRadians(step.degrees.toDouble())
                    val sign = if (sweep >= 0.0) 1.0 else -1.0
                    val cx = x - sign * sin(yaw) * r
                    val cy = y + sign * cos(yaw) * r
                    val startTheta = atan2(y - cy, x - cx)
                    val endTheta = startTheta + sweep
                    x = cx + cos(endTheta) * r
                    y = cy + sin(endTheta) * r
                    yaw = PoseMath.angleDelta(0.0, yaw + sweep)
                }
            }
        }
        return Pose2D(x, y, yaw)
    }
}

/**
 * Session-scoped temporary occupancy overlay for motion-inferred low obstacles (slippers, scales).
 * Never mutates the saved radar map; entries expire automatically after [ttlMs].
 */
class ContactObstacleOverlay(
    private val ttlMs: Long = 180_000L,
    private val mergeRadiusM: Double = 0.16,
    private val maxEntries: Int = 24,
) {
    private data class Entry(val contact: InferredContact, val expiresAtMs: Long)

    private val entries = mutableListOf<Entry>()

    @Synchronized
    fun record(contact: InferredContact, nowMs: Long = contact.detectedAtMs) {
        pruneLocked(nowMs)
        val idx = entries.indexOfFirst {
            hypot(it.contact.obstacleWorldX - contact.obstacleWorldX,
                it.contact.obstacleWorldY - contact.obstacleWorldY) <= mergeRadiusM
        }
        val next = Entry(
            contact = if (idx >= 0) {
                val prev = entries[idx].contact
                val grownRadius = (maxOf(prev.obstacleRadiusM, contact.obstacleRadiusM) + 0.06)
                    .coerceAtMost(0.28)
                contact.copy(
                    obstacleWorldX = (prev.obstacleWorldX + contact.obstacleWorldX) * 0.5,
                    obstacleWorldY = (prev.obstacleWorldY + contact.obstacleWorldY) * 0.5,
                    obstacleRadiusM = grownRadius,
                )
            } else contact,
            expiresAtMs = nowMs + ttlMs,
        )
        if (idx >= 0) entries[idx] = next else entries += next
        if (entries.size > maxEntries) {
            entries.sortByDescending { it.expiresAtMs }
            while (entries.size > maxEntries) entries.removeAt(entries.lastIndex)
        }
    }

    @Synchronized
    fun activeContacts(nowMs: Long): List<InferredContact> {
        pruneLocked(nowMs)
        return entries.map { it.contact }
    }

    @Synchronized
    fun clear() {
        entries.clear()
    }

    fun overlayOnto(
        base: OccupancyGrid,
        nowMs: Long,
        robotPose: Pose2D? = null,
    ): OccupancyGrid {
        val active = activeContacts(nowMs)
        if (active.isEmpty()) return base
        val payload = base.exportInt8()
        val width = base.width
        val height = base.height
        val res = base.resolutionM
        for (obs in active) {
            val center = base.worldToCell(obs.obstacleWorldX, obs.obstacleWorldY) ?: continue
            val cellRadius = ceil(obs.obstacleRadiusM / res).toInt().coerceIn(1, 8)
            for (dy in -cellRadius..cellRadius) {
                for (dx in -cellRadius..cellRadius) {
                    if (dx * dx + dy * dy > cellRadius * cellRadius) continue
                    val cx = center.x + dx
                    val cy = center.y + dy
                    if (cx !in 0 until width || cy !in 0 until height) continue
                    if (robotPose != null) {
                        val wx = base.originXM + (cx + 0.5) * res
                        val wy = base.originYM + (cy + 0.5) * res
                        if (hypot(wx - robotPose.xM, wy - robotPose.yM) < 0.10) continue
                    }
                    payload[cy * width + cx] = 100
                }
            }
        }
        return OccupancyGrid.fromInt8(
            width = width,
            height = height,
            resolutionM = res,
            originXM = base.originXM,
            originYM = base.originYM,
            payload = payload,
        )
    }

    private fun pruneLocked(nowMs: Long) {
        entries.removeAll { it.expiresAtMs <= nowMs }
    }
}
