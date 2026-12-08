package dev.mibot.runtime.navigation

import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.StopCallerTag
import org.json.JSONObject

/**
 * App-side adapters for [ExploreCoordinator]. They keep the coordinator free of
 * Android and HTTP types so its state machine is JVM-testable, while all real
 * I/O still goes through the existing NavHttpClient and VisionEspTransport.
 */
internal class NavExploreSensors(
    private val client: NavHttpClient,
    /**
     * The coordinator's own monotonic clock, used only when an older firmware
     * omits `/api/odom sampledAtMs`; the sample time is then reconstructed as
     * `now() - ageMs` instead of inventing a second ESP tick.
     */
    private val now: () -> Long,
) : ExploreSensorSource {

    override suspend fun ensureLidarStarted(): ExploreLidarStart =
        when (val result = client.startLidar()) {
            is LidarStartResult.Started -> ExploreLidarStart.Started(result.code)
            is LidarStartResult.Failed -> ExploreLidarStart.Failed(result.code, result.detail)
        }

    override suspend fun readOdom(): ExploreOdom? {
        val pose = client.fetchOdomPose() ?: return null
        val ageMs = pose.ageMs
        if (ageMs != null && ageMs < 0L) return null
        // Prefer the firmware's own sample tick (`/api/odom sampledAtMs`); it is
        // the same clock as `/api/lidar sweepAt`, so SweepGate compares like with
        // like. If that field is absent on an older firmware, fall back to the
        // coordinator clock minus ageMs (documented in the delivery report).
        val sampledAtMs = pose.sampledAtMs?.takeIf { it in 1L..0xffffffffL }
            ?: (now() - (ageMs ?: 0L)).coerceAtLeast(1L)
        return ExploreOdom(
            pose = dev.mibot.core.navigation.mapping.Pose2D(
                xM = pose.xMm / 1000.0,
                yM = pose.yMm / 1000.0,
                yawRad = Math.toRadians(pose.headingDeg),
            ),
            sampledAtMs = sampledAtMs,
            boot = pose.boot,
            originId = pose.originId,
        )
    }

    override suspend fun readLidarDocument(): String? = client.fetchLidarDocument()

    override suspend fun readLidarMapInfo(): LidarMapInfo? = client.fetchLidarMapInfo()
}

internal class VisionExploreTransport(
    private val transport: VisionEspTransport,
) : ExploreTransport {

    override fun linkState(): ExploreLinkState {
        val state = transport.snapshot()
        return ExploreLinkState(
            connected = state.connected,
            ready = state.ready,
            stopped = state.stopped,
            fault = state.fault,
            armed = state.armed,
            holding = state.holding,
            foreignOwner = state.foreignOwner,
            identityConflict = state.identityConflict,
            boot = state.boot,
            stopCounter = state.stopCounter,
            firmwareBootId = state.firmwareBootId,
        )
    }

    override suspend fun reconcilePending(): Boolean = transport.reconcilePending()

    override suspend fun sendGoalOnce(id: Int, command: String): EspTaskSubmission =
        transport.sendGoalOnce(id, command)

    override suspend fun readGoalById(id: Int): JSONObject? = transport.readGoalById(id)

    override suspend fun readGoalStatusEvidence(): ExploreGoalEvidence? = transport.goalEvidence()

    override fun completeGoal(id: Int) = transport.completeGoal(id)

    override fun stop(callerTag: StopCallerTag, explicitGlobalStop: Boolean) =
        transport.stop(callerTag, explicitGlobalStop)
}
