package dev.mibot.core.navigation.mapping

import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Metric pose in a right-handed plane: +X is forward at yaw 0, +Y is left,
 * yaw is counter-clockwise positive and expressed in radians.
 *
 * The same convention as the ESP `/api/odom` fields (`xMm`, `yMm`,
 * `headingDeg`, CCW positive), converted to metres and radians. It is a
 * relative estimate, never an absolute world fix.
 */
data class Pose2D(val xM: Double, val yM: Double, val yawRad: Double) {
    val isFinite: Boolean get() = xM.isFinite() && yM.isFinite() && yawRad.isFinite()

    fun yawDeg(): Double = Math.toDegrees(yawRad)

    companion object {
        val IDENTITY = Pose2D(0.0, 0.0, 0.0)
    }
}

/** One axis-aligned grid cell; (0,0) is the cell touching the map origin corner. */
data class GridCell(val x: Int, val y: Int)

object PoseMath {
    const val TWO_PI = 2.0 * PI

    /** Wraps any angle into [-PI, PI); non-finite input is returned unchanged. */
    fun normalizeAngle(rad: Double): Double {
        if (!rad.isFinite()) return rad
        var a = rad % TWO_PI
        if (a >= PI) a -= TWO_PI
        if (a < -PI) a += TWO_PI
        return a
    }

    /** Wraps any angle into [0, 2*PI). */
    fun normalizeAnglePositive(rad: Double): Double {
        if (!rad.isFinite()) return rad
        var a = rad % TWO_PI
        if (a < 0.0) a += TWO_PI
        return a
    }

    /** Shortest signed difference `to - from`, wrapped to [-PI, PI). */
    fun angleDelta(fromRad: Double, toRad: Double): Double =
        normalizeAngle(toRad - fromRad)

    /** World point -> robot frame (x forward, y left) for the given robot pose. */
    fun worldToRobot(pose: Pose2D, worldX: Double, worldY: Double): Pair<Double, Double> {
        val dx = worldX - pose.xM
        val dy = worldY - pose.yM
        val c = cos(pose.yawRad)
        val s = sin(pose.yawRad)
        return Pair(dx * c + dy * s, -dx * s + dy * c)
    }

    /** Robot-frame point (x forward, y left) -> world point for the given robot pose. */
    fun robotToWorld(pose: Pose2D, robotX: Double, robotY: Double): Pair<Double, Double> {
        val c = cos(pose.yawRad)
        val s = sin(pose.yawRad)
        return Pair(pose.xM + robotX * c - robotY * s, pose.yM + robotX * s + robotY * c)
    }

    /** World polar sample -> world point, given a world bearing in radians. */
    fun polarToWorld(originX: Double, originY: Double, bearingRad: Double, rangeM: Double): Pair<Double, Double> =
        Pair(originX + rangeM * cos(bearingRad), originY + rangeM * sin(bearingRad))

    /** Euclidean distance between two poses' positions. */
    fun distance(a: Pose2D, b: Pose2D): Double {
        val dx = a.xM - b.xM
        val dy = a.yM - b.yM
        return sqrt(dx * dx + dy * dy)
    }

    /** World bearing from the pose position to a world point, wrapped to [-PI, PI). */
    fun bearingTo(pose: Pose2D, worldX: Double, worldY: Double): Double =
        normalizeAngle(atan2(worldY - pose.yM, worldX - pose.xM))

    /**
     * Rigid composition `a ∘ b`: the transform of `b` expressed in `a`'s parent
     * frame. Used to carry a `map <- odom` correction in front of a raw
     * odometry pose. Non-finite input yields a non-finite pose, never a guess.
     */
    fun compose(a: Pose2D, b: Pose2D): Pose2D {
        if (!a.isFinite || !b.isFinite) {
            return Pose2D(Double.NaN, Double.NaN, Double.NaN)
        }
        val c = cos(a.yawRad)
        val s = sin(a.yawRad)
        return Pose2D(
            xM = a.xM + b.xM * c - b.yM * s,
            yM = a.yM + b.xM * s + b.yM * c,
            yawRad = normalizeAngle(a.yawRad + b.yawRad),
        )
    }

    /** Rigid inverse: `inverse(a) ∘ a == identity`. */
    fun inverse(a: Pose2D): Pose2D {
        if (!a.isFinite) return Pose2D(Double.NaN, Double.NaN, Double.NaN)
        val c = cos(a.yawRad)
        val s = sin(a.yawRad)
        return Pose2D(
            xM = -(a.xM * c + a.yM * s),
            yM = a.xM * s - a.yM * c,
            yawRad = normalizeAngle(-a.yawRad),
        )
    }
}
