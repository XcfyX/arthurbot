package dev.mibot.host

import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.HostCommand
import dev.mibot.host.protocol.HostEventView
import dev.mibot.host.protocol.TelemetryFrame
import java.io.OutputStream

/** Host identity reported by `/api/v1/health`. Never contains secrets or model keys. */
data class HostIdentity(val appVersion: String, val buildSha: String, val bootMs: Long)

/**
 * The only way the host server reaches the robot.
 *
 * The app implements this; the server never touches Android, WorldState or the ESP clients directly.
 * Keeping the boundary this narrow is what lets the entire server be exercised offline with a fake
 * bridge, and it makes "the host has no second motor path" checkable by reading one interface.
 *
 * Contract notes:
 * - [nowMs] must be monotonic and must never go backwards.
 * - [telemetry] must report unknown as `null`; it must not invent samples.
 * - [execute] may answer asynchronously. An answer of ACCEPTED is not a completion claim.
 *   Implementations must run work off the calling thread and must never block the server's reader.
 */
interface HostBridge {
    fun nowMs(): Long

    fun identity(): HostIdentity

    fun telemetry(): TelemetryFrame

    /** Handles a camera read already authorized by the host's pairing-issued camera credential. */
    fun cameraRead(bearerToken: String, jpeg: Boolean): dev.mibot.host.http.HttpResponse? = null

    /** Handles an authenticated, bounded camera-only multipart stream; null means stream owns socket. */
    fun cameraStream(bearerToken: String, output: OutputStream, active: () -> Boolean): dev.mibot.host.http.HttpResponse? =
        dev.mibot.host.http.HttpResponse.json(404, "{\"reason\":\"NOT_FOUND\"}")

    /** Paired LAN viewers may request a signed, video-only internet credential from the robot. */
    fun remoteViewerCredential(viewerId: String, publicJwk: String): String? = null

    /**
     * Authenticated, read-only page from the ESP's own stored trajectory.
     * Never drives motors, infers odometry, or returns a simulated path.
     * Null means this Host implementation has no trajectory source.
     */
    fun robotTrajectoryPage(after: Long, limit: Int): dev.mibot.host.http.HttpResponse? = null

    /** Read-only firmware task history, independent of the remote driver seat. */
    fun robotTaskHistory(): dev.mibot.host.http.HttpResponse? = null

    /** Most recent journal entries, oldest first. Used for WebSocket replay and increments. */
    fun recentEvents(limit: Int): List<HostEventView>

    /**
     * Applies a command through the app's existing control entry points. [respond] may be invoked
     * once, either synchronously or later; the server answers ACCEPTED if no answer arrives in time.
     */
    fun execute(command: HostCommand, respond: (CommandOutcome) -> Unit)

    /** Step-pad ceiling the connected body accepts, so consoles can clamp before sending. */
    fun maxMagnitude(): Int = dev.mibot.host.protocol.HostProtocol.MAX_MAGNITUDE
}
