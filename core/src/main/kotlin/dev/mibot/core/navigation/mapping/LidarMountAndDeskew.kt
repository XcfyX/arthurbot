package dev.mibot.core.navigation.mapping

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Physical mounting extrinsics of the 2D LiDAR sensor relative to the chassis
 * odometry center (X forward, Y left, CCW positive yaw).
 *
 * Defaults to [IDENTITY] so existing synthetic tests without offsets keep exact
 * behaviour; the reference ArthurBot (AETHER-01) chassis uses [MIBOT9_MEASURED]
 * (`forwardMm = -20`, `leftMm = -10`).
 */
data class LidarMountExtrinsics(
    val forwardM: Double = 0.0,
    val leftM: Double = 0.0,
    val yawOffsetRad: Double = 0.0,
    val directionSign: Int = 1,
) {
    init {
        require(forwardM.isFinite() && forwardM in -0.5..0.5) { "forwardM out of bounds: $forwardM" }
        require(leftM.isFinite() && leftM in -0.5..0.5) { "leftM out of bounds: $leftM" }
        require(yawOffsetRad.isFinite()) { "yawOffsetRad must be finite" }
        require(directionSign == 1 || directionSign == -1) { "directionSign must be +1 or -1" }
    }

    val isIdentity: Boolean
        get() = forwardM == 0.0 && leftM == 0.0 && yawOffsetRad == 0.0 && directionSign == 1

    /** Sensor-frame ray angle in chassis coordinates for a 90-bin FM1828 sector. */
    fun beamAngleInRobotRad(bin: Int): Double {
        val rawDeg = LIDAR_FIRST_BIN_DEG + LIDAR_BIN_STEP_DEG * bin
        return yawOffsetRad + Math.toRadians(directionSign * rawDeg)
    }

    /** Sensor optical center in world coordinates given the chassis pose. */
    fun sensorOriginInWorld(chassisPose: Pose2D): Pair<Double, Double> {
        if (forwardM == 0.0 && leftM == 0.0) return chassisPose.xM to chassisPose.yM
        return PoseMath.robotToWorld(chassisPose, forwardM, leftM)
    }

    companion object {
        val IDENTITY = LidarMountExtrinsics()

        /** Verified hardware measurement on the reference ArthurBot chassis (`forwardMm=-20, leftMm=-10`). */
        val MIBOT9_MEASURED = LidarMountExtrinsics(
            forwardM = -0.020,
            leftM = -0.010,
            yawOffsetRad = 0.0,
            directionSign = 1,
        )
    }
}

/**
 * One LiDAR beam transformed into the sweep's reference chassis frame, after
 * applying [LidarMountExtrinsics] and optional constant-velocity motion deskew.
 */
data class DeskewedBeam(
    val bin: Int,
    val originRobotX: Double,
    val originRobotY: Double,
    val endpointRobotX: Double,
    val endpointRobotY: Double,
    val rangeM: Double,
    val truncated: Boolean,
)

/**
 * Pre-processes a [LidarSweep] into chassis-frame beams with:
 * 1. Mounting extrinsics ([LidarMountExtrinsics]);
 * 2. Constant-velocity intra-sweep motion deskew using `sectorDtMs`,
 *    `sweepStartAtMs`, `pairedPoseLinearMps`, and `pairedPoseAngularDps`;
 * 3. Optional isolated flying-pixel (edge-grazing mixed return) rejection.
 */
object LidarSweepProcessor {

    private const val MIN_BEAMS_FOR_OUTLIER_FILTER = 16
    private const val FLYING_PIXEL_JUMP_M = 0.35
    private const val NEIGHBOR_SURFACE_GAP_M = 0.25
    private const val MIN_DESKEW_LINEAR_MPS = 0.02
    private const val MIN_DESKEW_ANGULAR_DPS = 2.0
    private const val MAX_SWEEP_SPAN_MS = 1_500L

    fun extractBeams(
        sweep: LidarSweep,
        maxRangeM: Double = LIDAR_MAX_RANGE_M,
        mount: LidarMountExtrinsics = LidarMountExtrinsics.IDENTITY,
        deskewEnabled: Boolean = true,
        filterFlyingPixels: Boolean = false,
        minRangeM: Double = 0.0,
    ): List<DeskewedBeam> {
        val ranges = sweep.rangesM ?: return emptyList()
        if (ranges.isEmpty() || !maxRangeM.isFinite() || maxRangeM <= 0.0) return emptyList()

        val validMask = BooleanArray(ranges.size)
        var validCount = 0
        for (i in ranges.indices) {
            val r = ranges[i]
            if (r.isFinite() && r > minRangeM) {
                validMask[i] = true
                validCount++
            }
        }
        if (validCount == 0) return emptyList()

        // Flying-pixel rejection: drop isolated single-bin range spikes that disagree
        // sharply with two mutually consistent immediate neighbours.
        if (filterFlyingPixels && validCount >= MIN_BEAMS_FOR_OUTLIER_FILTER && ranges.size == LIDAR_BIN_COUNT) {
            val reject = BooleanArray(ranges.size)
            for (i in ranges.indices) {
                if (!validMask[i]) continue
                val prev = (i - 1 + ranges.size) % ranges.size
                val next = (i + 1) % ranges.size
                if (!validMask[prev] || !validMask[next]) continue
                val rc = ranges[i]
                val rp = ranges[prev]
                val rn = ranges[next]
                if (rc > maxRangeM || rp > maxRangeM || rn > maxRangeM) continue
                if (abs(rp - rn) <= NEIGHBOR_SURFACE_GAP_M &&
                    abs(rc - rp) > FLYING_PIXEL_JUMP_M &&
                    abs(rc - rn) > FLYING_PIXEL_JUMP_M
                ) {
                    reject[i] = true
                }
            }
            for (i in ranges.indices) {
                if (reject[i]) validMask[i] = false
            }
        }

        val sectorDt = if (deskewEnabled) sweep.sectorDtMs else null
        val startMs = sweep.sweepStartAtMs
        val omegaDps = sweep.pairedPoseAngularDps?.takeIf { it.isFinite() } ?: 0.0
        val linearMps = sweep.pairedPoseLinearMps?.takeIf { it.isFinite() } ?: 0.0
        val sweepSpanMs = if (startMs != null && sweep.sweepAtMs > startMs) {
            (sweep.sweepAtMs - startMs).coerceIn(1L, MAX_SWEEP_SPAN_MS)
        } else {
            null
        }
        val canDeskew = deskewEnabled &&
            sectorDt != null &&
            sectorDt.size == ranges.size &&
            sweepSpanMs != null &&
            (abs(omegaDps) >= MIN_DESKEW_ANGULAR_DPS || abs(linearMps) >= MIN_DESKEW_LINEAR_MPS)
        val omegaRadPs = Math.toRadians(omegaDps)

        val out = ArrayList<DeskewedBeam>(validCount)
        for (bin in ranges.indices) {
            if (!validMask[bin]) continue
            val rawRange = ranges[bin]
            val truncated = rawRange > maxRangeM
            val castRange = if (truncated) maxRangeM else rawRange
            val beamAngle = mount.beamAngleInRobotRad(bin)

            var ox = mount.forwardM
            var oy = mount.leftM
            var a = beamAngle
            if (canDeskew) {
                val dtFromStart = sectorDt!![bin]
                if (dtFromStart >= 0) {
                    // Paired pose is sampled at sweep end (`sweepAtMs`), so earlier sectors
                    // have negative dt relative to the reference pose.
                    val dtSec = ((dtFromStart.toLong() - sweepSpanMs!!) / 1000.0).coerceIn(-1.0, 0.5)
                    val dYaw = omegaRadPs * dtSec
                    val midYaw = dYaw * 0.5
                    val dxBody = linearMps * dtSec * cos(midYaw)
                    val dyBody = linearMps * dtSec * sin(midYaw)
                    val c = cos(dYaw)
                    val s = sin(dYaw)
                    ox = dxBody + mount.forwardM * c - mount.leftM * s
                    oy = dyBody + mount.forwardM * s + mount.leftM * c
                    a = dYaw + beamAngle
                }
            }
            val ex = ox + castRange * cos(a)
            val ey = oy + castRange * sin(a)
            out.add(DeskewedBeam(bin, ox, oy, ex, ey, rawRange, truncated))
        }
        return out
    }
}
