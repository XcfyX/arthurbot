package dev.mibot.core.motion

import dev.mibot.core.body.SimulatedBody
import dev.mibot.core.link.RobotPose
import dev.mibot.core.state.Pose
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI

/**
 * The one place a count-goal body is built, for either kind of endpoint.
 *
 * The choice of endpoint is the choice of *evidence*, so it is made once, here, and named in the type:
 * [simulated] answers from arithmetic, [hil] answers from a real link in front of a body whose output is
 * still cut. Nothing downstream can turn one into the other, and neither is physical.
 *
 * **Both report `BodyType.MOCK` with `pose.simulated = true`, including [hil].** That is not an
 * oversight: [MotionSource.simulated] already means "not physical", `COUNT_TARGET_HARDWARE_QUALIFIED`
 * stays false, and [CountGoalBodyService] refuses a [MotionSource.PHYSICAL] endpoint at construction.
 * A body whose wheels the firmware would still cut, driven by placeholder calibration, must not be
 * described to any consumer as a real one — so the honest label is the conservative one.
 *
 * A HIL run is **HIL evidence**: it proves the Runtime talks to a real link and correlates real
 * replies. It is not device acceptance, and it does not raise the calibration gate.
 *
 * An authoritative pose changes *where the pose comes from*, not what this body is: the result still
 * reports `BodyType.MOCK` with `pose.simulated = true`, and nothing about it authorises motion. The
 * label is conservative on purpose — a body whose wheels the firmware would still cut is not made
 * physical by a better position source.
 */
object CountGoalBodyFactory {
    /**
     * The software body: [SimulatedCountGoalEndpoint], deterministic, no transport.
     *
     * Kept here so both selections are reachable through one entry, but the behaviour and the fixed
     * simulated identity are [SimulatedBodyFactory]'s — there is one simulated model, not two.
     */
    fun simulated(
        clock: () -> Long = { System.nanoTime() / 1_000_000 },
    ): SimulatedBody = SimulatedBodyFactory.create(countGoal = true, monotonicMs = clock)

    /**
     * The HIL body: a real link, [MotionSource.HIL], output still cut by the firmware.
     *
     * @param transport the link, which must correlate replies by sequence number.
     * @param identity the firmware boot/session/epoch the goal is authorised under. Every reply is
     *   checked against all three; a reply from another boot or session is discarded, not used.
     */
    fun hil(
        transport: CountGoalFrameTransport,
        identity: CountGoalIdentity,
        calibration: DistanceCounts.Calibration = DistanceCounts.Calibration(),
        replyTimeoutMs: Long = HilCountGoalEndpoint.DEFAULT_REPLY_TIMEOUT_MS,
        clock: () -> Long = { System.nanoTime() / 1_000_000 },
        /**
         * Optional ESP-authoritative pose, e.g. a mapping of the shared `RobotStateStore` snapshot.
         * Given, the body reports position from here only and never from its own commanded motion.
         */
        authoritativePose: StateFlow<Pose>? = null,
        authorityScope: CoroutineScope? = null,
    ): CountGoalBodyService = CountGoalBodyService(
        endpoint = HilCountGoalEndpoint(transport, identity, replyTimeoutMs, clock),
        identity = identity,
        calibration = calibration,
        clock = clock,
        authoritativePose = authoritativePose,
        authorityScope = authorityScope,
    )

    /**
     * Map an ESP pose sample into the body vocabulary, with unit conversion and nothing else.
     *
     * Millimetres become metres, degrees become radians; no filtering, smoothing or dead-reckoning is
     * added here, because an authority that is quietly improved is no longer an authority. A sample is
     * marked valid only when ESP itself says it is valid. ESP's `estimated` flag is retained as the
     * `esp.pose.estimated` source label, never promoted to an absolute measurement. A missing, invalid
     * or stale sample stays `valid = false` — the caller's store already fences boot changes, and an
     * unknown pose must read as unknown rather than as zero.
     */
    fun espAuthoritativePose(pose: RobotPose?, stale: Boolean = false): Pose {
        val source = if (pose?.estimated == true) "esp.pose.estimated" else "esp.pose"
        if (pose == null || stale || !pose.valid) return Pose(valid = false, source = source)
        val x = pose.xMm ?: return Pose(valid = false, source = source)
        val y = pose.yMm ?: return Pose(valid = false, source = source)
        val heading = pose.headingDeg ?: return Pose(valid = false, source = source)
        if (!listOf(x, y, heading).all(Double::isFinite)) return Pose(valid = false, source = source)
        return Pose(
            xM = x / 1000.0,
            yM = y / 1000.0,
            headingRad = heading * PI / 180.0,
            simulated = true,
            valid = true,
            source = source,
        )
    }
}
