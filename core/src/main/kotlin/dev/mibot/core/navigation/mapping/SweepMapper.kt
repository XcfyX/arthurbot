package dev.mibot.core.navigation.mapping

import kotlin.math.abs

/**
 * One sweep's fate: accepted into the grid or dropped with a concrete reason.
 * [restartedEpoch] means the firmware boot/origin changed, so the grid and
 * odometry were reset before this sweep; the map is a new epoch.
 */
data class SweepMapResult(
    val accepted: Boolean,
    val reason: SweepDropReason?,
    val degraded: Boolean = false,
    val pose: Pose2D? = null,
    val stats: MapUpdateStats? = null,
    val restartedEpoch: Boolean = false,
    val poseRefinement: PoseRefinement? = null,
    /** Which pose the sweep was placed against; null when the sweep was dropped before that. */
    val poseSource: MappingPoseSource? = null,
)

/** Where the sweep's mapping pose came from. Never a guess: each value is a checked source. */
enum class MappingPoseSource {
    /** The firmware's same-revolution pose carried by the sweep itself. */
    PAIRED,

    /** The live `/api/odom` pose, accepted only inside the skew gate. */
    EXTERNAL,
}

/**
 * Ties the three inputs together: encoder+IMU pose, a 90-bin lidar sweep, and
 * the occupancy grid. It owns no timer and talks to no device; callers feed it
 * samples in arrival order.
 *
 * Safety boundary: this class writes evidence cells only. It never exposes a
 * motion permit, never stops anything, and never infers FREE from a missing
 * echo. A map built here is not a navigation authority.
 */
class SweepMapper(
    val grid: OccupancyGrid,
    val odometry: DeadReckoningOdometry = DeadReckoningOdometry(),
    var scanMatcher: ScanMatcher = IdentityScanMatcher,
    val gateLimits: SweepGateLimits = SweepGateLimits(),
    val matchLimits: ScanMatchLimits = ScanMatchLimits(),
    /**
     * Keeps a `map <- odom` correction in front of the raw odometry pose once the
     * scan matcher actually moves a sweep. Off by default: with
     * [IdentityScanMatcher] there is nothing to accumulate, and enabling it makes
     * [mappingPose] differ from the firmware pose, which callers must expect.
     */
    val poseCorrectionEnabled: Boolean = false,
    val lidarMount: LidarMountExtrinsics = LidarMountExtrinsics.IDENTITY,
    val deskewEnabled: Boolean = true,
    val filterFlyingPixels: Boolean = false,
    /**
     * When > 0, caps redundant map writes while parked at the same pose
     * (within 1.5 cm / 1.5 deg), preventing log-odds saturation from jitter.
     */
    val maxStationarySweepsAtAnchor: Int = 0,
    /**
     * Optional 2D SE(2) EKF pose tracker. When provided, scan-match corrections are fused
     * through its 3-DOF chi-square Mahalanobis gate before updating `map <- odom`.
     */
    val ekfPoseTracker: EkfPoseTracker2D? = null,
    /**
     * When true, refuses to paint sweeps onto [grid] if scan alignment against existing
     * walls is poor (likely wheel slip) and local recovery failed, or if the EKF
     * Mahalanobis gate rejected the pose jump. Prevents rotated double-wall ghosting.
     */
    val rejectMisalignedWrites: Boolean = false,
    /** Minimum mean wall-hit probability [0..1] required to write an unrefined sweep onto an established grid. */
    val minWriteMeanHitProb: Double = 0.35,
) {
    private var gateState = SweepGateState()
    private var poseAtMs: Long? = null
    private var anchorPose: Pose2D? = null
    private var stationarySweepsAtAnchor: Int = 0
    private var lastEkfRawOdom: Pose2D? = null

    /** Runtime-tunable alignment floor for rejecting misaligned writes. */
    @Volatile var minWriteMeanHitProbRuntime: Double = minWriteMeanHitProb

    /** Count of sweeps dropped before writing to the grid due to poor alignment or EKF outlier rejection. */
    var misalignedDrops: Long = 0L
        private set

    /** Count of wheel-slip jumps recovered via coarse-to-fine local Branch-and-Bound search. */
    var slipRecoveries: Long = 0L
        private set

    /**
     * `map <- odom` residual accumulated from accepted scan matches. Null means
     * "no correction yet", which is not the same as identity: callers that never
     * enable [poseCorrectionEnabled] keep it null forever.
     */
    private var mapFromOdom: Pose2D? = null

    var lastResult: SweepMapResult? = null
        private set

    /** Cumulative map-frame travel distance (m) from accepted scan-matched sweeps. */
    var fusedDistanceM: Double = 0.0
        private set

    /** Lidar-fused linear speed (m/s) estimated between consecutive accepted sweeps. */
    var fusedLinearMps: Double = 0.0
        private set

    /** Lidar-fused angular velocity (rad/s) estimated between consecutive accepted sweeps. */
    var fusedAngularRadPs: Double = 0.0
        private set

    private val trailBuffer = ArrayList<Pose2D>(256)
    private var lastFusedPose: Pose2D? = null
    private var lastFusedAtMs: Long? = null

    /** Immutable snapshot of the fused map-frame trajectory trail. */
    fun fusedTrailSnapshot(): List<Pose2D> = trailBuffer.toList()

    /** Pose of the newest accepted odometry sample, in the map frame. */
    val mappingPose: Pose2D?
        get() {
            if (poseAtMs == null) return null
            val raw = odometry.pose
            val correction = mapFromOdom ?: return raw
            return PoseMath.compose(correction, raw)
        }

    /** Newest odometry sample timestamp the grid may be placed against. */
    val mappingPoseAtMs: Long?
        get() = poseAtMs

    fun onOdometry(sample: OdometrySample): OdometryUpdate {
        val update = odometry.update(sample)
        if (update.accepted) poseAtMs = sample.atMs
        return update
    }

    /**
     * Feeds an externally authoritative pose (see
     * [DeadReckoningOdometry.syncExternalPose]). Only an accepted pose advances
     * [poseAtMs], so the sweep gate and scan matcher place the next sweep against
     * it; a refused pose leaves the mapping frame untouched.
     */
    fun onExternalPose(pose: Pose2D, atMs: Long, resetClock: Boolean = false): OdometryUpdate {
        val update = odometry.syncExternalPose(pose, atMs, resetClock)
        if (update.accepted) poseAtMs = atMs
        return update
    }

    /** Full `/api/lidar` document. A malformed document is dropped, not guessed at. */
    fun onLidarApiJson(json: String, receivedAtMs: Long): SweepMapResult {
        val sweep = try {
            LidarSweepParser.parseApi(json, receivedAtMs)
        } catch (e: RuntimeException) {
            return record(SweepMapResult(false, SweepDropReason.MALFORMED_INPUT))
        }
        return onSweep(sweep)
    }

    /** Compact WS telemetry `lidar` summary: epoch/freshness bookkeeping only. */
    fun onTelemetryLidar(json: String, receivedAtMs: Long): SweepMapResult {
        val sweep = try {
            LidarSweepParser.parseTelemetryLidar(json, receivedAtMs)
        } catch (e: RuntimeException) {
            return record(SweepMapResult(false, SweepDropReason.MALFORMED_INPUT))
        }
        return onSweep(sweep)
    }

    fun onSweep(sweep: LidarSweep): SweepMapResult {
        val restarted = applyEpochChange(sweep)
        val pairedRaw = usablePairedPose(sweep)
        val externalRaw = if (poseAtMs != null) odometry.pose else null
        val raw = pairedRaw ?: externalRaw
        val poseSource = when {
            pairedRaw != null -> MappingPoseSource.PAIRED
            externalRaw != null -> MappingPoseSource.EXTERNAL
            else -> null
        }
        // The gate below refuses a null pose as POSE_STALE; returning here keeps the
        // compiler's view of `prior` non-null without a !! on a hot path.
        val prior = raw?.let { applyCorrection(it) }
            ?: return record(SweepMapResult(
                accepted = false,
                reason = SweepDropReason.POSE_STALE,
                restartedEpoch = restarted,
                poseSource = poseSource,
            ))
        val decision = SweepGate.evaluate(
            sweep = sweep,
            pose = prior,
            poseAtMs = poseAtMs,
            state = gateState,
            limits = gateLimits,
            poseIsPaired = pairedRaw != null,
        )
        if (!decision.accepted) {
            return record(SweepMapResult(
                accepted = false,
                reason = decision.reason,
                degraded = decision.degraded,
                pose = prior,
                restartedEpoch = restarted,
                poseSource = poseSource,
            ))
        }
        // An out-of-grid pose used to be swallowed inside integrateRangeSweep, which
        // returned an empty stat set and looked exactly like a mapped frame.
        if (grid.worldToCell(prior.xM, prior.yM) == null) {
            return record(SweepMapResult(
                accepted = false,
                reason = SweepDropReason.POSE_OUT_OF_BOUNDS,
                pose = prior,
                restartedEpoch = restarted,
                poseSource = poseSource,
            ))
        }

        val refinement = scanMatcher.refine(prior, sweep, grid, matchLimits)
        val mappingPoseUsed: Pose2D = if (refinement.accepted) {
            if (refinement.recoveredViaSlipSearch) {
                slipRecoveries++
                adoptSlipRecovery(refinement.pose, raw)
                refinement.pose
            } else {
                val fused = adoptMatch(refinement.pose, raw)
                if (!fused.accepted) {
                    misalignedDrops++
                    return record(SweepMapResult(
                        accepted = false,
                        reason = SweepDropReason.EKF_REJECTED,
                        degraded = decision.degraded,
                        pose = prior,
                        restartedEpoch = restarted,
                        poseRefinement = refinement,
                        poseSource = poseSource,
                    ))
                }
                fused.pose
            }
        } else {
            val meanHit = refinement.meanHitProbability
            val misaligned = rejectMisalignedWrites &&
                grid.mutationVersion >= 3L &&
                refinement.scoredEndpoints >= 8 &&
                meanHit.isFinite() &&
                meanHit < minWriteMeanHitProbRuntime
            if (misaligned) {
                misalignedDrops++
                return record(SweepMapResult(
                    accepted = false,
                    reason = SweepDropReason.SCAN_MISALIGNED,
                    degraded = decision.degraded,
                    pose = prior,
                    restartedEpoch = restarted,
                    poseRefinement = refinement,
                    poseSource = poseSource,
                ))
            }
            prior
        }
        val skipStationaryWrite = shouldSkipStationaryWrite(mappingPoseUsed)
        val stats = if (skipStationaryWrite) {
            MapUpdateStats()
        } else if (lidarMount.isIdentity && !deskewEnabled && !filterFlyingPixels) {
            grid.integrateRangeSweep(mappingPoseUsed, sweep.rangesM)
        } else {
            val beams = LidarSweepProcessor.extractBeams(
                sweep = sweep,
                maxRangeM = grid.maxRangeM,
                mount = lidarMount,
                deskewEnabled = deskewEnabled,
                filterFlyingPixels = filterFlyingPixels,
            )
            grid.integrateBeams(mappingPoseUsed, beams)
        }
        updateFusedKinematics(mappingPoseUsed, sweep.sweepAtMs)
        gateState = gateState.copy(
            lastAcceptedSweepAtMs = sweep.sweepAtMs,
            boot = sweep.boot ?: gateState.boot,
            originId = sweep.originId ?: gateState.originId,
        )
        return record(SweepMapResult(
            accepted = true,
            reason = null,
            degraded = decision.degraded,
            pose = mappingPoseUsed,
            stats = stats,
            restartedEpoch = restarted,
            poseRefinement = refinement,
            poseSource = poseSource,
        ))
    }

    /**
     * The firmware's same-revolution pose, accepted only when it is finite, in the
     * current odometry epoch, and consistent with the live pose to within a wide
     * sanity window. The window is intentionally loose (a moving robot legitimately
     * shifts a whole sweep) — it catches unit/axis convention errors, not motion.
     */
    private fun usablePairedPose(sweep: LidarSweep): Pose2D? {
        val pose = sweep.pairedPose ?: return null
        if (!pose.isFinite) return null
        val pairedOrigin = sweep.pairedPoseOriginId
        val knownOrigin = gateState.originId
        if (pairedOrigin != null && knownOrigin != null && pairedOrigin != knownOrigin) return null
        if (poseAtMs != null) {
            val live = odometry.pose
            if (PoseMath.distance(pose, live) > PAIRED_POSE_MAX_DRIFT_M) return null
            if (abs(PoseMath.angleDelta(pose.yawRad, live.yawRad)) > PAIRED_POSE_MAX_YAW_GAP_RAD) return null
        }
        return pose
    }

    private fun applyCorrection(rawOdom: Pose2D): Pose2D {
        val correction = mapFromOdom ?: return rawOdom
        return PoseMath.compose(correction, rawOdom)
    }

    /**
     * Folds an accepted scan match back into `map <- odom`. Without this the next
     * sweep would start from the raw firmware pose again and throw the correction
     * away, so the matcher could never absorb drift beyond its own search window.
     */
    /**
     * Pure pose refinement on an already-saved occupancy grid: runs Gauss-Newton scan matching
     * and updates `map <- odom` + fused kinematics WITHOUT mutating occupancy cells.
     * Used for continuous localization on saved maps so drift never smears double walls.
     */
    fun refinePoseOnly(
        sweep: LidarSweep,
        acceptPose: ((Pose2D) -> Boolean)? = null,
    ): PoseRefinement? {
        val pairedRaw = usablePairedPose(sweep)
        val externalRaw = if (poseAtMs != null) odometry.pose else null
        val raw = pairedRaw ?: externalRaw ?: return null
        val prior = applyCorrection(raw)
        if (grid.worldToCell(prior.xM, prior.yM) == null) return null
        val refinement = scanMatcher.refine(prior, sweep, grid, matchLimits) ?: return null
        if (refinement.accepted) {
            if (acceptPose != null && !acceptPose(refinement.pose)) {
                return refinement.copy(accepted = false)
            }
            adoptMatch(refinement.pose, raw)
            updateFusedKinematics(refinement.pose, sweep.sweepAtMs)
        }
        return refinement
    }

    private data class AdoptOutcome(val accepted: Boolean, val pose: Pose2D)

    /**
     * Folds an accepted scan match back into `map <- odom` and returns the EKF-fused pose
     * (or `accepted = false` if the EKF Mahalanobis gate rejected an outlier jump).
     */
    private fun adoptMatch(observedMap: Pose2D, rawOdom: Pose2D): AdoptOutcome {
        if (!poseCorrectionEnabled) return AdoptOutcome(true, observedMap)
        val effectiveMapPose = if (ekfPoseTracker != null) {
            val prevRaw = lastEkfRawOdom
            if (prevRaw == null) {
                ekfPoseTracker.reset(observedMap)
                lastEkfRawOdom = rawOdom
                observedMap
            } else {
                ekfPoseTracker.predictFromOdomDelta(prevRaw, rawOdom)
                lastEkfRawOdom = rawOdom
                val fused = ekfPoseTracker.updatePoseMeasurement(observedMap)
                if (!fused.accepted) return AdoptOutcome(false, observedMap)
                fused.pose
            }
        } else {
            observedMap
        }
        val correction = PoseMath.compose(effectiveMapPose, PoseMath.inverse(rawOdom))
        if (!correction.isFinite) return AdoptOutcome(true, effectiveMapPose)
        mapFromOdom = correction
        return AdoptOutcome(true, effectiveMapPose)
    }

    /**
     * Adopts a verified coarse-to-fine local Branch-and-Bound slip recovery pose,
     * resetting the EKF baseline so legitimate slip jumps are not rejected by chi-square gating.
     */
    private fun adoptSlipRecovery(recoveredMap: Pose2D, rawOdom: Pose2D) {
        if (!poseCorrectionEnabled || !recoveredMap.isFinite || !rawOdom.isFinite) return
        val correction = PoseMath.compose(recoveredMap, PoseMath.inverse(rawOdom))
        if (!correction.isFinite) return
        mapFromOdom = correction
        ekfPoseTracker?.reset(recoveredMap)
        lastEkfRawOdom = rawOdom
    }

    /**
     * Binds a globally relocalized map pose to the current raw odometry pose and
     * firmware epoch without clearing the loaded occupancy grid.
     */
    fun adoptRelocalizedPose(
        mapPose: Pose2D,
        rawOdom: Pose2D,
        boot: Long? = null,
        originId: Long? = null,
        atMs: Long? = null,
    ) {
        if (!mapPose.isFinite || !rawOdom.isFinite) return
        val correction = PoseMath.compose(mapPose, PoseMath.inverse(rawOdom))
        if (!correction.isFinite) return
        if (atMs != null) {
            odometry.syncExternalPose(rawOdom, atMs, resetClock = true)
            poseAtMs = atMs
        }
        mapFromOdom = correction
        gateState = gateState.copy(
            boot = boot ?: gateState.boot,
            originId = originId ?: gateState.originId,
        )
        lastFusedPose = mapPose
        lastFusedAtMs = atMs
        if (trailBuffer.isEmpty() || PoseMath.distance(trailBuffer.last(), mapPose) >= TRAIL_MIN_STEP_M) {
            appendTrail(mapPose)
        }
    }

    private fun updateFusedKinematics(pose: Pose2D, sweepAtMs: Long) {
        if (!pose.isFinite) return
        val prev = lastFusedPose
        val prevAt = lastFusedAtMs
        if (prev != null && prevAt != null) {
            val dtS = (sweepAtMs - prevAt) / 1000.0
            val dist = PoseMath.distance(prev, pose)
            val dYaw = PoseMath.angleDelta(prev.yawRad, pose.yawRad)
            if (dtS in 0.02..2.0 && dist < 2.0) {
                fusedDistanceM += dist
                fusedLinearMps = dist / dtS
                fusedAngularRadPs = dYaw / dtS
            }
            if (dist >= TRAIL_MIN_STEP_M || abs(dYaw) >= TRAIL_MIN_YAW_RAD) {
                appendTrail(pose)
            }
        } else {
            appendTrail(pose)
        }
        lastFusedPose = pose
        lastFusedAtMs = sweepAtMs
    }

    private fun appendTrail(pose: Pose2D) {
        if (trailBuffer.size >= MAX_TRAIL_POINTS) {
            trailBuffer.removeAt(0)
        }
        trailBuffer.add(pose)
    }

    fun reset() {
        grid.reset()
        odometry.reset()
        gateState = SweepGateState()
        poseAtMs = null
        mapFromOdom = null
        lastResult = null
        fusedDistanceM = 0.0
        fusedLinearMps = 0.0
        fusedAngularRadPs = 0.0
        trailBuffer.clear()
        lastFusedPose = null
        lastFusedAtMs = null
        anchorPose = null
        stationarySweepsAtAnchor = 0
        lastEkfRawOdom = null
        ekfPoseTracker?.reset(Pose2D.IDENTITY)
        misalignedDrops = 0L
        slipRecoveries = 0L
    }

    private fun shouldSkipStationaryWrite(pose: Pose2D): Boolean {
        if (maxStationarySweepsAtAnchor <= 0) return false
        val anchor = anchorPose
        val sameAnchor = anchor != null &&
            PoseMath.distance(anchor, pose) < STATIONARY_ANCHOR_DIST_M &&
            abs(PoseMath.angleDelta(anchor.yawRad, pose.yawRad)) < STATIONARY_ANCHOR_YAW_RAD
        if (sameAnchor) {
            if (stationarySweepsAtAnchor >= maxStationarySweepsAtAnchor) return true
            stationarySweepsAtAnchor++
        } else {
            anchorPose = pose
            stationarySweepsAtAnchor = 1
        }
        return false
    }

    private fun applyEpochChange(sweep: LidarSweep): Boolean {
        val boot = sweep.boot
        val originId = sweep.originId
        if (boot == null || originId == null) return false
        val knownBoot = gateState.boot
        val knownOrigin = gateState.originId
        val changed = knownBoot != null && knownOrigin != null &&
            (boot != knownBoot || originId != knownOrigin)
        if (changed) {
            grid.reset()
            odometry.reset()
            poseAtMs = null
            mapFromOdom = null
            gateState = SweepGateState(boot = boot, originId = originId)
        } else if (knownBoot == null || knownOrigin == null ||
            gateState.lastAcceptedSweepAtMs == null
        ) {
            gateState = gateState.copy(boot = boot, originId = originId)
        }
        return changed
    }

    private fun record(result: SweepMapResult): SweepMapResult {
        lastResult = result
        return result
    }

    companion object {
        /**
         * Sanity window between the sweep's paired pose and the live pose. A moving
         * chassis shifts most of a metre per revolution, so this must stay loose;
         * it exists to reject a pose in the wrong frame/unit, not to police motion.
         */
        const val PAIRED_POSE_MAX_DRIFT_M = 3.0

        /** Same idea for heading: catches a degrees/radians mix-up, not real turning. */
        val PAIRED_POSE_MAX_YAW_GAP_RAD = Math.toRadians(90.0)

        private const val TRAIL_MIN_STEP_M = 0.03
        private val TRAIL_MIN_YAW_RAD = Math.toRadians(6.0)
        private const val MAX_TRAIL_POINTS = 2000
        private const val STATIONARY_ANCHOR_DIST_M = 0.015
        private val STATIONARY_ANCHOR_YAW_RAD = Math.toRadians(1.5)
    }
}
