package dev.mibot.core.navigation.facade

import dev.mibot.core.navigation.mapping.DeadReckoningOdometry
import dev.mibot.core.navigation.mapping.GaussNewtonLimits
import dev.mibot.core.navigation.mapping.LidarMountExtrinsics
import dev.mibot.core.navigation.mapping.PersistenceMapConfig
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.SweepGateLimits
import dev.mibot.core.navigation.planning.BlockageLimits
import dev.mibot.core.navigation.planning.FrontierOptions
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.core.navigation.planning.RecoveryConfig

/**
 * Odometry tuning for the facade's dead-reckoning baseline.
 *
 * Every default here mirrors `DeadReckoningOdometry` and is a firmware constant
 * or a placeholder, never a calibration result (contract §10.2).
 */
data class NavigationOdometryConfig(
    val countsPerMeter: Double = DeadReckoningOdometry.DEFAULT_COUNTS_PER_METER,
    val trackWidthM: Double = DeadReckoningOdometry.DEFAULT_TRACK_WIDTH_M,
    val maxGapMs: Long = DeadReckoningOdometry.DEFAULT_MAX_GAP_MS,
    /** Pose the odometry baseline starts at (the map frame origin is (0,0) by default). */
    val initialPose: Pose2D = Pose2D.IDENTITY,
)

/**
 * Everything the navigation facade needs to be constructed.
 *
 * [originXM]/[originYM] default to a grid centred on the odometry origin, so the
 * robot starts in the middle of the map instead of on its south-west corner.
 * The grid is axis-aligned; the persistent format only allows zero origin yaw.
 */
data class NavigationConfig(
    /**
     * 400 x 400 at 5 cm = 20 m x 20 m, centred on the odometry origin (+/-10 m).
     * The previous 200 x 200 covered only +/-5 m, so a chassis that drove 5 m out
     * of the origin had every sweep silently dropped (Q2).
     */
    val width: Int = 400,
    val height: Int = 400,
    val resolutionM: Double = 0.05,
    val originXM: Double? = null,
    val originYM: Double? = null,
    val odometry: NavigationOdometryConfig = NavigationOdometryConfig(),
    val sweepGateLimits: SweepGateLimits = SweepGateLimits(),
    val planOptions: PlanOptions = PlanOptions(),
    val frontierOptions: FrontierOptions = FrontierOptions(),
    val blockageLimits: BlockageLimits = BlockageLimits(),
    val recoveryConfig: RecoveryConfig = RecoveryConfig(),
    /**
     * Places each sweep with [GaussNewtonScanMatcher] and keeps the resulting
     * `map <- odom` correction across sweeps.
     *
     * **Default is false on purpose (2026-12-04).** A field A/B on the real robot
     * showed the correction path producing two inconsistent poses inside one round
     * (`poseAfter.yaw=433.28` vs the next `poseBefore.yaw=336.81` for a straight
     * 800 mm move with `headingErrorDeg=-0.09`), which rotated the map and left every
     * frontier failing the clearance check:
     *
     * - matcher ON : 2 goals sent, 1.6% observed, `clearancePass=0`
     * - matcher OFF: 12 goals sent, 3.0% observed, six consecutive `RUN_DONE`
     *
     * The matcher itself converges on synthetic data; the defect is that only some
     * paths read the corrected pose. Re-enable only after that is fixed and
     * re-measured — see `docs/navigation/EXPLORATION_CAPABILITY_AUDIT_20261204.md` §12.
     */
    val scanMatchingEnabled: Boolean = false,
    /** Tuning for the matcher; only read when [scanMatchingEnabled] is true. */
    val gaussNewtonLimits: GaussNewtonLimits = GaussNewtonLimits(),
    /** LiDAR mounting extrinsics relative to chassis base_link. Defaults to IDENTITY for unit-test compatibility. */
    val lidarMount: LidarMountExtrinsics = LidarMountExtrinsics.IDENTITY,
    /** Compensate intra-sweep rotational/translational distortion using per-sector timestamps and paired velocity. */
    val deskewEnabled: Boolean = true,
    /** Reject isolated single-sector flying-pixel range jumps before scan matching and map integration. */
    val filterFlyingPixels: Boolean = false,
    /**
     * Cap on stationary sweeps written at the same anchor pose (within 1.5 cm / 1.5 deg) to prevent
     * log-odds over-saturation during dwells. 0 disables the cap.
     */
    val maxStationarySweepsAtAnchor: Int = 0,
    /**
     * Full-sweep frames arriving closer together than this are dropped before
     * parsing. 0 disables throttling; the compact telemetry summary is never
     * throttled because it is cheap bookkeeping only.
     */
    val minFrameIntervalMs: Long = 0,
    /** Records the first accepted odometry pose as the return-home reference. */
    val recordHomeOnFirstPose: Boolean = true,
    /** Enables 2D SE(2) EKF pose fusion inside SweepMapper with chi-square outlier gating. */
    val ekfPoseFusionEnabled: Boolean = false,
    /** Enables submap keyframe collection and Branch-and-Bound SE(2) pose-graph loop closure. */
    val poseGraphSlamEnabled: Boolean = false,
    /** Enables dual-time-scale PersistenceOccupancyGrid tracking and rolling snapshot rollback. */
    val persistenceMapEnabled: Boolean = false,
    /** Tuning for [PersistenceOccupancyGrid] when [persistenceMapEnabled] is true. */
    val persistenceMapConfig: PersistenceMapConfig = PersistenceMapConfig(),
) {
    init {
        require(width in 1..4096 && height in 1..4096) { "grid must be 1..4096 cells per side" }
        require(width.toLong() * height.toLong() <= 16_000_000L) { "grid too large" }
        require(resolutionM.isFinite() && resolutionM in 0.02..1.0) {
            "resolution must be within 0.02..1.0 m"
        }
        require(minFrameIntervalMs >= 0L) { "minFrameIntervalMs must be >= 0" }
        require(maxStationarySweepsAtAnchor >= 0) { "maxStationarySweepsAtAnchor must be >= 0" }
    }

    val effectiveOriginXM: Double
        get() = originXM ?: (-(width / 2.0) * resolutionM)

    val effectiveOriginYM: Double
        get() = originYM ?: (-(height / 2.0) * resolutionM)
}
