package dev.mibot.host

import dev.mibot.host.protocol.AckStatus
import dev.mibot.host.protocol.CommandOutcome
import dev.mibot.host.protocol.DriverTelemetry
import dev.mibot.host.protocol.HostCommand
import dev.mibot.host.protocol.HostEventView
import dev.mibot.host.protocol.TelemetryFrame
import java.util.concurrent.CopyOnWriteArrayList

/** A bridge that records commands and answers deterministically, so the server is testable alone. */
class FakeBridge(private val clock: () -> Long = { System.nanoTime() / 1_000_000 }) : HostBridge {
    val commands = CopyOnWriteArrayList<HostCommand>()

    @Volatile var autoRespond: (HostCommand) -> CommandOutcome = { CommandOutcome(AckStatus.DONE, "fake-done") }

    @Volatile var events: List<HostEventView> = emptyList()
    @Volatile var trajectoryPayload: String? = null
    @Volatile var taskHistoryPayload: String? = null

    override fun robotTaskHistory(): dev.mibot.host.http.HttpResponse? =
        taskHistoryPayload?.let { dev.mibot.host.http.HttpResponse.json(200, it) }


    override fun robotTrajectoryPage(after: Long, limit: Int): dev.mibot.host.http.HttpResponse? =
        trajectoryPayload?.let { dev.mibot.host.http.HttpResponse.json(200, it) }


    @Volatile var frame: TelemetryFrame = TelemetryFrame.unknown(0, DriverTelemetry(false, null, null, 0, 120, 600, 300))

    override fun nowMs(): Long = clock()

    override fun identity() = HostIdentity(appVersion = "test", buildSha = "UNKNOWN", bootMs = 1_000)

    override fun telemetry(): TelemetryFrame = frame.copy(atMs = clock())

    override fun recentEvents(limit: Int): List<HostEventView> = events.takeLast(limit)

    override fun execute(command: HostCommand, respond: (CommandOutcome) -> Unit) {
        commands += command
        respond(autoRespond(command))
    }
}

/** Advanceable clock so timeout branches need no sleeping. */
class TestClock(private var value: Long = 0) {
    fun now(): Long = value
    fun advance(ms: Long) { value += ms }
}
