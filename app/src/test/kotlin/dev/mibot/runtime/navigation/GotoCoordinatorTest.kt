package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.facade.NavigationConfig
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.mapping.PoseMath
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspTaskSubmissionState
import dev.mibot.runtime.esp.StopCallerTag
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Fixed-goal execution chain tests: synthetic sweep + odometry and a fake persisted
 * finite-goal transport. No device, no motor, no Android service.
 */
class GotoCoordinatorTest {

    @Test fun `a reachable selected point is driven to within the 300 mm arrival radius`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis)
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(0.5)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.ARRIVED, done.phase)
            assertEquals("ARRIVED", done.reason)
            assertTrue("at least one finite goal", done.goalsSent >= 1)
            assertTrue(transport.sent.get() >= 1)
            assertTrue("finished goals must be closed, not replayed", transport.completions.get() >= 1)
            assertTrue(done.distanceToGoalM != null && done.distanceToGoalM!! <= 0.30)
            assertTrue("a MOVE may never exceed the 800 mm uncalibrated cap",
                transport.commands.none { it.startsWith("MOVE") && moveMm(it) > 800 })
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `already inside 300 mm ends as ARRIVED without sending any goal`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis)
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(0.0)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.ARRIVED, done.phase)
            assertEquals("no finite goal may be sent when arrival is already a fact",
                0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `an unknown goal is refused before any target is sent`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis)
        // 1 m lidar: a 3 m goal has never been observed.
        val coordinator = coordinator(scope, clock, transport, chassis, rangeMm = 1_000)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(3.0)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.FAILED, done.phase)
            assertEquals("GOAL_UNKNOWN", done.reason)
            assertEquals("no goal may be sent for an unknown target", 0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a real step failure stops the chain with GOAL_FAILED`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis).apply {
            finishGoals = true
            finishSuccess = false
            applySteps = false
        }
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(0.5)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.FAILED, done.phase)
            assertEquals("GOAL_FAILED", done.reason)
            assertEquals("a fixed goal is not retried after a real failure", 1, transport.sent.get())
            assertTrue("a failed run sends a tagged STOP", transport.stops.get() >= 1)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `operator stop cancels a running goal and never sends another`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis).apply { finishGoals = false }
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(0.5)))
            coordinator.awaitStatus { it.goalsSent >= 1 }
            coordinator.stop()
            val status = coordinator.status.value
            assertEquals(GotoPhase.STOPPED, status.phase)
            assertEquals("OPERATOR_STOP", status.reason)
            assertEquals("operator stop must use the existing cancel tag",
                StopCallerTag.EXPLORE_CANCEL, transport.lastStopTag)
            assertEquals("one in-flight goal, then no more", 1, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `an ESP stopCounter advance ends the chain as ESP_STOP`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis).apply { finishGoals = false }
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(0.5)))
            coordinator.awaitStatus { it.goalsSent >= 1 }
            transport.stopCounter = 2L
            val status = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.STOPPED, status.phase)
            assertEquals("ESP_STOP", status.reason)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `an UNKNOWN submission reconciles to the active goal instead of a blind resend`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis).apply {
            submissionState = EspTaskSubmissionState.UNKNOWN
            provideEvidence = true
        }
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(0.5)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.ARRIVED, done.phase)
            assertEquals("the same goal was reconciled, never resent", 0, transport.sent.get())
            assertTrue("the reconciled goal is closed after ESP reports FINISHED",
                transport.completions.get() >= 1)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `turn and move primitives stay within the 90 degree and 800 mm caps`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis)
        val coordinator = coordinator(scope, clock, transport, chassis, rangeMm = 2_500)
        try {
            // 180 degrees behind the chassis: it must turn in <=90 degree steps, then move.
            assertTrue(coordinator.start(transport.stopCounter, target(-1.4)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals("status=$done commands=${transport.commands}", GotoPhase.ARRIVED, done.phase)
            val turns = transport.commands.filter { it.startsWith("ROT") }
            val moves = transport.commands.filter { it.startsWith("MOVE") }
            assertTrue("a turn is required: ${transport.commands}", turns.isNotEmpty())
            assertTrue("a move is required: ${transport.commands}", moves.isNotEmpty())
            assertTrue("every turn must be <= 90 degrees",
                turns.all { kotlin.math.abs(turnDeg(it)) <= 90 })
            assertTrue("every move must be <= 800 mm",
                moves.all { moveMm(it) <= 800 })
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a home target recorded in an older odometry epoch is refused`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis)
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            assertTrue(coordinator.start(
                transport.stopCounter,
                target(0.5, remembered = true, boot = 99L, originId = 1L),
            ))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.FAILED, done.phase)
            assertEquals("HOME_EPOCH_CHANGED", done.reason)
            assertEquals("no goal may be sent in a foreign epoch", 0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a remembered home without an odometry epoch identity is refused`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis)
        val coordinator = coordinator(scope, clock, transport, chassis)
        try {
            // remembered = true but neither boot nor originId: coordinates from an
            // unknown epoch. Guessing is forbidden; the chain must refuse before sending.
            assertTrue(coordinator.start(transport.stopCounter, target(0.5, remembered = true)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.FAILED, done.phase)
            assertEquals("HOME_EPOCH_UNKNOWN", done.reason)
            assertEquals("no goal may be sent without an epoch identity", 0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a goal that never finishes times out into a tagged STOP`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        val transport = FakeTransport(chassis).apply {
            finishGoals = false // stays RUNNING forever
            onRead = { clock.advance(1_000L) } // the wall clock moves while polling
        }
        val coordinator = coordinator(scope, clock, transport, chassis, goalTimeoutMs = 3_000L)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(0.5)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.FAILED, done.phase)
            assertEquals("GOAL_TIMEOUT", done.reason)
            assertTrue("a timed-out goal sends a tagged STOP", transport.stops.get() >= 1)
            assertEquals("a timed-out goal is never retried", 1, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a goal-limit cap ends the chain instead of looping forever`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val chassis = FakeChassis()
        // Successful steps that never actually move the chassis: the planner keeps
        // re-issuing goals, so only maxGoals can stop it.
        val transport = FakeTransport(chassis).apply { applySteps = false }
        val coordinator = coordinator(scope, clock, transport, chassis, maxGoals = 3)
        try {
            assertTrue(coordinator.start(transport.stopCounter, target(1.0)))
            val done = coordinator.awaitStatus { it.phase.isTerminal }
            assertEquals(GotoPhase.FAILED, done.phase)
            assertEquals("GOAL_LIMIT", done.reason)
            assertEquals("the cap bounds the number of finite goals", 3, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun target(
        x: Double,
        remembered: Boolean = false,
        boot: Long? = null,
        originId: Long? = null,
    ): GotoTarget = GotoTarget(
        xM = x,
        yM = 0.0,
        label = "选中点",
        rememberedStandingPose = remembered,
        boot = boot,
        originId = originId,
    )

    private fun coordinator(
        scope: CoroutineScope,
        clock: FakeClock,
        transport: ExploreTransport,
        chassis: FakeChassis,
        rangeMm: Int = 2_000,
        maxGoals: Int = 20,
        goalTimeoutMs: Long = 5_000L,
    ): GotoCoordinator = GotoCoordinator(
        scope = scope,
        sensors = FakeSensors(clock, rangeMm, chassis),
        transport = transport,
        now = clock::now,
        preflight = { null },
        stopConfirmed = { true },
        authorityToken = { 7L },
        config = NavigationConfig(
            width = 21,
            height = 21,
            resolutionM = 0.5,
            originXM = -5.25,
            originYM = -5.25,
            planOptions = PlanOptions(robotRadiusM = 0.20),
        ),
        sensorPollMs = 1L,
        goalPollMs = 1L,
        linkRetryMs = 1L,
        maxGoals = maxGoals,
        goalTimeoutMs = goalTimeoutMs,
        firstPoseTimeoutMs = 2_000L,
        firstSweepTimeoutMs = 2_000L,
    )

    private suspend fun GotoCoordinator.awaitStatus(
        predicate: (GotoStatus) -> Boolean,
    ): GotoStatus = withTimeout(8_000L) { status.first(predicate) }

    private fun moveMm(command: String): Int =
        command.split(' ').getOrNull(1)?.toIntOrNull() ?: 0

    private fun turnDeg(command: String): Int =
        command.split(' ').getOrNull(1)?.toIntOrNull() ?: 0

    private class FakeClock(start: Long) {
        private val value = AtomicLong(start)
        fun now(): Long = value.get()
        fun advance(ms: Long): Long = value.addAndGet(ms)
    }

    private class FakeChassis {
        @Volatile var pose: Pose2D = Pose2D.IDENTITY
    }

    private class FakeSensors(
        private val clock: FakeClock,
        private val rangeMm: Int,
        private val chassis: FakeChassis,
    ) : ExploreSensorSource {
        override suspend fun ensureLidarStarted(): ExploreLidarStart =
            ExploreLidarStart.Started("LIDAR_START_QUEUED_HTTP")

        override suspend fun readOdom(): ExploreOdom {
            val atMs = clock.advance(10L)
            return ExploreOdom(chassis.pose, atMs, 1L, 1L)
        }

        override suspend fun readLidarDocument(): String {
            val sweepAtMs = clock.advance(100L)
            return gotoLidarDocument(sweepAtMs, rangeMm)
        }
    }

    private class FakeTransport(
        private val chassis: FakeChassis,
        @Volatile var finishGoals: Boolean = true,
        @Volatile var finishSuccess: Boolean = true,
        @Volatile var applySteps: Boolean = true,
    ) : ExploreTransport {
        @Volatile var connected = true
        @Volatile var ready = true
        @Volatile var stopped = true
        @Volatile var fault = false
        @Volatile var armed = false
        @Volatile var holding = false
        @Volatile var foreignOwner = false
        @Volatile var identityConflict = false
        @Volatile var boot: Long? = 1L
        @Volatile var stopCounter: Long? = 1L
        @Volatile var submissionState = EspTaskSubmissionState.ACCEPTED
        @Volatile var provideEvidence = false
        @Volatile var evidenceStopCounter: Long? = 1L
        /** Called on every goal poll, so a test can move the wall clock while polling. */
        @Volatile var onRead: (() -> Unit)? = null
        val sent = AtomicInteger()
        val completions = AtomicInteger()
        val stops = AtomicInteger()
        @Volatile var lastStopTag: StopCallerTag? = null
        @Volatile var lastSentGoalId: Int = 0
        val commands = java.util.Collections.synchronizedList(ArrayList<String>())

        override fun linkState(): ExploreLinkState = ExploreLinkState(
            connected = connected,
            ready = ready,
            stopped = stopped,
            fault = fault,
            armed = armed,
            holding = holding,
            foreignOwner = foreignOwner,
            identityConflict = identityConflict,
            boot = boot,
            stopCounter = stopCounter,
        )

        override suspend fun reconcilePending(): Boolean = true

        override suspend fun sendGoalOnce(id: Int, command: String): EspTaskSubmission {
            lastSentGoalId = id
            commands.add(command)
            if (applySteps) apply(command)
            if (submissionState == EspTaskSubmissionState.ACCEPTED) sent.incrementAndGet()
            return EspTaskSubmission(submissionState, id, boot, "FAKE", submissionState.name)
        }

        override suspend fun readGoalById(id: Int): JSONObject {
            onRead?.invoke()
            return JSONObject()
                .put("found", true)
                .put("id", id)
                .put("state", if (finishGoals) "FINISHED" else "RUNNING")
                .put("success", finishGoals && finishSuccess)
                .put("reason", if (!finishGoals) "RUNNING" else if (finishSuccess) "REACHED" else "BLOCKED")
        }

        override suspend fun readGoalStatusEvidence(): ExploreGoalEvidence? =
            if (!provideEvidence) null else ExploreGoalEvidence(
                bootId = boot,
                stopCounter = evidenceStopCounter,
                activeGoalId = lastSentGoalId.toLong(),
            )

        override fun completeGoal(id: Int) {
            completions.incrementAndGet()
        }

        override fun stop(callerTag: StopCallerTag, explicitGlobalStop: Boolean) {
            lastStopTag = callerTag
            stops.incrementAndGet()
        }

        private fun apply(command: String) {
            val words = command.split(' ')
            when (words.firstOrNull()) {
                "MOVE" -> {
                    val mm = words.getOrNull(1)?.toIntOrNull() ?: return
                    val distance = mm / 1000.0
                    chassis.pose = chassis.pose.copy(
                        xM = chassis.pose.xM + distance * kotlin.math.cos(chassis.pose.yawRad),
                        yM = chassis.pose.yM + distance * kotlin.math.sin(chassis.pose.yawRad),
                    )
                }
                "ROT" -> {
                    val deg = words.getOrNull(1)?.toIntOrNull() ?: return
                    chassis.pose = chassis.pose.copy(
                        yawRad = PoseMath.normalizeAngle(
                            chassis.pose.yawRad + Math.toRadians(deg.toDouble())),
                    )
                }
            }
        }
    }
}

/** A full free circle: every 90-bin echo is real, no synthetic unknown wedge. */
private fun gotoLidarDocument(sweepAtMs: Long, rangeMm: Int): String = buildString {
    append("{\"sweepAt\":").append(sweepAtMs)
    append(",\"boot\":1,\"originId\":1,\"session\":1,\"epoch\":1")
    append(",\"health\":\"FRESH_COMPLETE_SWEEP\",\"fresh\":true,\"enabled\":true")
    append(",\"coveragePct\":100,\"ageMs\":0,\"revolutions\":10,\"points\":[")
    for (bin in 0 until 90) {
        if (bin > 0) append(',')
        append('[').append(2.0 + 4.0 * bin).append(',').append(rangeMm).append(']')
    }
    append("]}")
}
