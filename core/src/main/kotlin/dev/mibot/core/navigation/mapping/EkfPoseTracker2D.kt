package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/** Configuration for the 2D SE(2) Extended Kalman Filter pose tracker. */
data class EkfPoseConfig(
    /** Translational process noise per metre travelled (m^2 / m). */
    val qTransPerM: Double = 0.004,
    /** Rotational process noise per radian turned (rad^2 / rad) — elevated for 4WD skid-steer. */
    val qYawPerRad: Double = 0.015,
    /** Cross-term yaw-to-translation noise during skid-steer pivots (m^2 / rad). */
    val qTransPerRad: Double = 0.002,
    /** Minimum process variance floor per prediction step. */
    val qMinXY: Double = 1e-5,
    val qMinYaw: Double = 1e-5,
    /** Default scan-match measurement variance (m^2 and rad^2). */
    val defaultMeasVarXY: Double = 0.0016, // (4 cm)^2
    val defaultMeasVarYaw: Double = 0.0012, // (~2 deg)^2
    /** 3-DOF chi-square 99% gating threshold (11.34); rejects outlier teleport matches. */
    val mahalanobisGateSq: Double = 11.34,
)

data class EkfUpdateResult(
    val accepted: Boolean,
    val pose: Pose2D,
    val mahalanobisSq: Double,
    val positionStdM: Double,
    val yawStdRad: Double,
)

/**
 * Lightweight 2D SE(2) Extended Kalman Filter fusing firmware odometry prediction
 * with scan-matching / visual / AprilTag pose observations.
 *
 * Replaces raw `mapFromOdom` overwrite in [SweepMapper] with covariance-weighted
 * fusion and Mahalanobis chi-square outlier gating so a single bad scan match
 * cannot teleport the robot pose.
 */
class EkfPoseTracker2D(
    initialPose: Pose2D = Pose2D.IDENTITY,
    private val config: EkfPoseConfig = EkfPoseConfig(),
) {
    private var x = initialPose.xM
    private var y = initialPose.yM
    private var yaw = initialPose.yawRad

    // 3x3 symmetric covariance P (row-major)
    private val p = doubleArrayOf(
        0.0025, 0.0, 0.0,
        0.0, 0.0025, 0.0,
        0.0, 0.0, 0.003,
    )

    val pose: Pose2D get() = Pose2D(x, y, yaw)
    val positionStdM: Double get() = kotlin.math.sqrt(max(0.0, 0.5 * (p[0] + p[4])))
    val yawStdRad: Double get() = kotlin.math.sqrt(max(0.0, p[8]))

    fun reset(newPose: Pose2D, posVar: Double = 0.0025, yawVar: Double = 0.003) {
        if (!newPose.isFinite) return
        x = newPose.xM
        y = newPose.yM
        yaw = PoseMath.normalizeAngle(newPose.yawRad)
        p.fill(0.0)
        p[0] = posVar
        p[4] = posVar
        p[8] = yawVar
    }

    /**
     * Prediction step driven by odometry relative increment `(dxLocal, dyLocal, dYaw)`
     * computed from consecutive raw firmware poses.
     */
    fun predictFromOdomDelta(prevRawOdom: Pose2D, currRawOdom: Pose2D): Pose2D {
        if (!prevRawOdom.isFinite || !currRawOdom.isFinite) return pose
        val rel = PoseMath.compose(PoseMath.inverse(prevRawOdom), currRawOdom)
        val ds = kotlin.math.hypot(rel.xM, rel.yM)
        val dYaw = rel.yawRad

        val c = cos(yaw)
        val s = sin(yaw)
        val dxWorld = c * rel.xM - s * rel.yM
        val dyWorld = s * rel.xM + c * rel.yM

        // Jacobian F = d(f)/d(state)
        val f02 = -dyWorld
        val f12 = dxWorld

        x += dxWorld
        y += dyWorld
        yaw = PoseMath.normalizeAngle(yaw + dYaw)

        // P = F P F^T + Q
        val p00 = p[0]; val p01 = p[1]; val p02 = p[2]
        val p11 = p[4]; val p12 = p[5]; val p22 = p[8]

        val qXY = config.qMinXY + config.qTransPerM * ds + config.qTransPerRad * abs(dYaw)
        val qYaw = config.qMinYaw + config.qYawPerRad * abs(dYaw) + 0.002 * ds

        val np00 = p00 + 2.0 * f02 * p02 + f02 * f02 * p22 + qXY
        val np01 = p01 + f02 * p12 + f12 * p02 + f02 * f12 * p22
        val np02 = p02 + f02 * p22
        val np11 = p11 + 2.0 * f12 * p12 + f12 * f12 * p22 + qXY
        val np12 = p12 + f12 * p22
        val np22 = p22 + qYaw

        p[0] = np00; p[1] = np01; p[2] = np02
        p[3] = np01; p[4] = np11; p[5] = np12
        p[6] = np02; p[7] = np12; p[8] = np22
        return pose
    }

    /**
     * Measurement update from scan-matching, AprilTag, or visual relocalization.
     * Applies Mahalanobis chi-square gating unless [bypassGate] is true (global reloc lock).
     */
    fun updatePoseMeasurement(
        observedPose: Pose2D,
        measVarXY: Double = config.defaultMeasVarXY,
        measVarYaw: Double = config.defaultMeasVarYaw,
        bypassGate: Boolean = false,
    ): EkfUpdateResult {
        if (!observedPose.isFinite || measVarXY <= 0.0 || measVarYaw <= 0.0) {
            return EkfUpdateResult(false, pose, Double.POSITIVE_INFINITY, positionStdM, yawStdRad)
        }
        val v0 = observedPose.xM - x
        val v1 = observedPose.yM - y
        val v2 = PoseMath.angleDelta(yaw, observedPose.yawRad)

        // Innovation covariance S = P + R (since H = I)
        val sMat = doubleArrayOf(
            p[0] + measVarXY, p[1], p[2],
            p[3], p[4] + measVarXY, p[5],
            p[6], p[7], p[8] + measVarYaw,
        )
        val sInv = invert3x3(sMat) ?: return EkfUpdateResult(false, pose, Double.POSITIVE_INFINITY, positionStdM, yawStdRad)

        // Mahalanobis distance squared: v^T S^-1 v
        val sv0 = sInv[0] * v0 + sInv[1] * v1 + sInv[2] * v2
        val sv1 = sInv[3] * v0 + sInv[4] * v1 + sInv[5] * v2
        val sv2 = sInv[6] * v0 + sInv[7] * v1 + sInv[8] * v2
        val mSq = v0 * sv0 + v1 * sv1 + v2 * sv2

        if (!bypassGate && (!mSq.isFinite() || mSq > config.mahalanobisGateSq)) {
            return EkfUpdateResult(false, pose, mSq, positionStdM, yawStdRad)
        }

        // Kalman gain K = P * S^-1
        val kMat = mul3x3(p, sInv)
        x += kMat[0] * v0 + kMat[1] * v1 + kMat[2] * v2
        y += kMat[3] * v0 + kMat[4] * v1 + kMat[5] * v2
        yaw = PoseMath.normalizeAngle(yaw + kMat[6] * v0 + kMat[7] * v1 + kMat[8] * v2)

        // Covariance update P = (I - K) P
        val iMinusK = doubleArrayOf(
            1.0 - kMat[0], -kMat[1], -kMat[2],
            -kMat[3], 1.0 - kMat[4], -kMat[5],
            -kMat[6], -kMat[7], 1.0 - kMat[8],
        )
        val newP = mul3x3(iMinusK, p)
        // Symmetrize & clamp diagonals positive
        for (r in 0..2) {
            for (c in 0..2) {
                val avg = 0.5 * (newP[r * 3 + c] + newP[c * 3 + r])
                p[r * 3 + c] = if (r == c) max(1e-7, avg) else avg
            }
        }
        return EkfUpdateResult(true, pose, mSq, positionStdM, yawStdRad)
    }

    private fun mul3x3(a: DoubleArray, b: DoubleArray): DoubleArray {
        val out = DoubleArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                out[r * 3 + c] =
                    a[r * 3] * b[c] +
                    a[r * 3 + 1] * b[3 + c] +
                    a[r * 3 + 2] * b[6 + c]
            }
        }
        return out
    }

    private fun invert3x3(m: DoubleArray): DoubleArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val c00 = e * i - f * h
        val c01 = -(d * i - f * g)
        val c02 = d * h - e * g
        val det = a * c00 + b * c01 + c * c02
        if (!det.isFinite() || abs(det) < 1e-12) return null
        val inv = 1.0 / det
        return doubleArrayOf(
            c00 * inv, (-(b * i - c * h)) * inv, (b * f - c * e) * inv,
            c01 * inv, (a * i - c * g) * inv, (-(a * f - c * d)) * inv,
            c02 * inv, (-(a * h - b * g)) * inv, (a * e - b * d) * inv,
        )
    }
}