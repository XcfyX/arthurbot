package dev.mibot.runtime.navigation

import dev.mibot.core.navigation.facade.NavigationConfig
import dev.mibot.core.navigation.mapping.Pose2D
import dev.mibot.core.navigation.planning.FrontierOptions
import dev.mibot.core.navigation.planning.PlanOptions
import dev.mibot.runtime.esp.EspTaskSubmission
import dev.mibot.runtime.esp.EspTaskSubmissionState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
 * Coordinator state-machine tests with a synthetic sweep source and a fake
 * persisted finite-goal transport. No device, no motor, no Android service.
 */
class ExploreCoordinatorTest {

    @Test fun `normal progression sends a goal and closes it after ESP reports FINISHED`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = true)
        val coordinator = coordinator(scope, clock, transport, normalConfig(), rangeMm = 1_000)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            val status = coordinator.awaitStatus { it.lastGoalResult.isNotBlank() }
            assertTrue("at least one finite goal must be sent", status.goalsSent >= 1)
            assertTrue(transport.sent.get() >= 1)
            assertTrue("a FINISHED task must be closed, not replayed", transport.completions.get() >= 1)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a map whose whole area is already observed completes without sending anything`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = true)
        val coordinator = coordinator(scope, clock, transport, noFrontierConfig(), rangeMm = 3_500)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            val status = coordinator.awaitStatus { it.phase == ExplorePhase.COMPLETE }
            // A 1x1 map whose only cell is marked FREE by the first pose has observedFraction 1.0:
            // the frontier explorer reports COVERAGE_COMPLETE before any goal can be sent.
            assertEquals("COVERAGE_COMPLETE", status.reason)
            assertEquals("no finite goal may be sent without a frontier", 0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `operator stop ends the round immediately and never sends another goal`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = false)
        val coordinator = coordinator(scope, clock, transport, normalConfig(), rangeMm = 1_000)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            coordinator.awaitStatus { it.goalsSent >= 1 }
            coordinator.stop()
            val status = coordinator.status.value
            assertEquals(ExplorePhase.STOPPED, status.phase)
            assertEquals("OPERATOR_STOP", status.reason)
            assertTrue("operator stop must use the existing STOP path", transport.stops.get() >= 1)
            assertEquals("operator stop must be attributed EXPLORE_CANCEL",
                dev.mibot.runtime.esp.StopCallerTag.EXPLORE_CANCEL, transport.lastStopTag)
            assertEquals("one in-flight goal, then no more", 1, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a link drop pauses dispatch and the same round resumes after reconnect`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = false)
        val gate = FakeGate(open = false)
        val coordinator = coordinator(scope, clock, transport, normalConfig(), rangeMm = 1_000, gate = gate)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            // Keep the sensor reads closed until the link is already down, so the
            // pause is observed before any goal can be dispatched.
            transport.connected = false
            gate.open = true
            val paused = coordinator.awaitStatus { it.phase == ExplorePhase.PAUSED }
            assertEquals("LINK_LOST", paused.reason)
            assertEquals("no goal may be dispatched while the link is down", 0, transport.sent.get())

            transport.connected = true
            val resumed = coordinator.awaitStatus {
                it.phase == ExplorePhase.RUNNING && it.goalsSent >= 1
            }
            assertTrue("the round continues after reconnect", resumed.goalsSent >= 1)
            assertTrue(transport.sent.get() >= 1)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `sweeps that are never accepted time out as LIDAR_NO_VALID_SWEEP, never COMPLETE`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = true)
        // Every bin reports range 0: the document parses, but the mapper gate
        // drops each frame as NO_VALID_RANGE, so sweepsAccepted stays 0 forever.
        val coordinator = coordinator(scope, clock, transport, normalConfig(), rangeMm = 0)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            val status = coordinator.awaitStatus { it.phase == ExplorePhase.FAILED }
            assertEquals(ExplorePhase.FAILED, status.phase)
            assertEquals("LIDAR_NO_VALID_SWEEP", status.reason)
            assertEquals("no finite goal may be sent without an accepted sweep",
                0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `an accepted sweep whose frontier clusters are all excluded fails as NO_REACHABLE_FRONTIER`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = true)
        // minClusterCells exceeds the whole 21x21 grid, so a sweep is accepted
        // (sweepsAccepted > 0) and the frontier set is non-empty, but every
        // cluster is filtered out -> ALL_CLUSTERS_EXCLUDED, never COMPLETE.
        val coordinator = coordinator(scope, clock, transport,
            allClustersExcludedConfig(), rangeMm = 1_000)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            val status = coordinator.awaitStatus { it.phase == ExplorePhase.FAILED }
            assertEquals(ExplorePhase.FAILED, status.phase)
            assertEquals("NO_REACHABLE_FRONTIER", status.reason)
            assertEquals("no goal may be sent when no cluster is reachable",
                0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `an UNKNOWN submission reconciles to the active goal instead of a blind resend`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = true)
        transport.submissionState = EspTaskSubmissionState.UNKNOWN
        transport.provideEvidence = true
        val coordinator = coordinator(scope, clock, transport, normalConfig(), rangeMm = 1_000)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            val status = coordinator.awaitStatus { it.lastGoalResult.isNotBlank() }
            assertEquals("the same goal was reconciled, never resent",
                0, transport.sent.get())
            assertTrue("the reconciled goal is closed after ESP reports FINISHED",
                transport.completions.get() >= 1)
            assertTrue(status.goalsSent >= 1)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `a stopCounter jump during reconciliation ends the round as ESP_STOP`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = false)
        transport.submissionState = EspTaskSubmissionState.UNKNOWN
        transport.provideEvidence = true
        transport.evidenceStopCounter = 9L
        val coordinator = coordinator(scope, clock, transport, normalConfig(), rangeMm = 1_000)
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            val status = coordinator.awaitStatus { it.phase == ExplorePhase.STOPPED }
            assertEquals("ESP_STOP", status.reason)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    // ------------------------------------------------------------------ WO-Q3
    // The 2026-12-03 W6 bug: the handshake released the start path while both links still carried
    // the pre-STOP counter; the first post-settlement sample then differed from the locked baseline
    // and ended the round as ESP_STOP with goalsSent = 0.
    //
    // Both cases below leave the goal RUNNING on purpose. The fake sensors advance the fake clock
    // ~110 ms per poll, so with `goalPollMs = 1` the 5 s goal budget expires inside 100 ms of real
    // time and the round ends as GOAL_TIMEOUT (FAILED) before the stopCounter assertions can run —
    // a genuine race that showed up as two red tests on 2026-12-05. These two cases are about the
    // stopCounter comparison only, so the budget is pushed out of reach instead of raced.

    @Test fun `WO-Q3 a settled final stopCounter never fires ESP_STOP on a lagging sample`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = false)
        // The link still caches the pre-handshake value while the settled final (+2) baseline is locked.
        transport.stopCounter = 10L
        val coordinator = coordinator(
            scope, clock, transport, normalConfig(), rangeMm = 1_000,
            goalTimeoutMs = NO_GOAL_TIMEOUT_FOR_THIS_TEST,
        )
        try {
            assertTrue("the settled handshake value is the baseline",
                coordinator.start(12L))
            val status = coordinator.awaitStatus { it.goalsSent >= 1 }
            assertEquals("GOAL_SENT", status.reason)
            // The old `!=` comparison would have reported ESP_STOP on the 10 before any goal.
            // The firmware counter then walks 11 -> 12 as both links' STOPs land; neither intermediate
            // value may be mistaken for a new STOP once the final one was locked as the baseline.
            transport.stopCounter = 11L
            delay(100L)
            assertEquals("an intermediate +1 value is not a STOP", ExplorePhase.RUNNING,
                coordinator.status.value.phase)
            transport.stopCounter = 12L
            delay(200L)
            assertEquals("a lower stale value is not a STOP", ExplorePhase.RUNNING,
                coordinator.status.value.phase)
            assertTrue("the round must actually dispatch goals", transport.sent.get() >= 1)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `WO-Q3 a same-boot cross-link lag never fires ESP_STOP on selection flip`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = false)
        // AUTO_BLE: Wi-Fi already saw 12, the BLE cache still holds 10; the aggregator keeps 12.
        val aggregator = dev.mibot.core.link.StopCounterAggregator()
        transport.stopCounter = aggregator.observe(9L, listOf(12L, 10L))
        assertEquals(12L, transport.stopCounter)
        val coordinator = coordinator(
            scope, clock, transport, normalConfig(), rangeMm = 1_000,
            goalTimeoutMs = NO_GOAL_TIMEOUT_FOR_THIS_TEST,
        )
        try {
            assertTrue(coordinator.start(transport.stopCounter))
            coordinator.awaitStatus { it.goalsSent >= 1 }
            // The selected task link flips to the lagging BLE sample: only its 10 is fresh now.
            transport.stopCounter = aggregator.observe(9L, listOf<Long?>(null, 10L))
            assertEquals("the cross-link value never rewinds", 12L, transport.stopCounter)
            // And even a raw lagging value below the settled baseline is not a new STOP.
            transport.stopCounter = 10L
            delay(200L)
            assertEquals(ExplorePhase.RUNNING, coordinator.status.value.phase)
            assertTrue(coordinator.status.value.reason != "ESP_STOP")
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `WO-Q3 a real external STOP above the settled baseline ends the round at once`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = false)
        transport.stopCounter = 12L
        val coordinator = coordinator(
            scope, clock, transport, normalConfig(), rangeMm = 1_000,
            goalTimeoutMs = NO_GOAL_TIMEOUT_FOR_THIS_TEST,
        )
        try {
            assertTrue(coordinator.start(12L))
            coordinator.awaitStatus { it.goalsSent >= 1 }
            transport.stopCounter = 13L
            val stopped = coordinator.awaitStatus { it.phase == ExplorePhase.STOPPED }
            assertEquals("ESP_STOP", stopped.reason)
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    @Test fun `WO-Q3 a missing settled counter refuses the start fail-closed`() = runBlocking {
        val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
        val clock = FakeClock(1_000L)
        val transport = FakeTransport(finishGoals = false)
        val coordinator = coordinator(scope, clock, transport, normalConfig(), rangeMm = 1_000)
        try {
            org.junit.Assert.assertFalse(coordinator.start(null))
            assertEquals(ExplorePhase.FAILED, coordinator.status.value.phase)
            assertEquals("STOP_COUNTER_NOT_SETTLED", coordinator.status.value.reason)
            assertEquals("nothing may be dispatched", 0, transport.sent.get())
        } finally {
            coordinator.close()
            scope.cancel()
        }
    }

    // ------------------------------------------------------------------ helpers

    private fun coordinator(
        scope: CoroutineScope,
        clock: FakeClock,
        transport: ExploreTransport,
        config: NavigationConfig,
        rangeMm: Int,
        gate: FakeGate = FakeGate(open = true),
        goalTimeoutMs: Long = 5_000L,
    ): ExploreCoordinator = ExploreCoordinator(
        scope = scope,
        sensors = FakeSensors(clock, rangeMm, gate),
        transport = transport,
        now = clock::now,
        preflight = { null },
        stopConfirmed = { true },
        authorityToken = { 7L },
        config = config,
        sensorPollMs = 1L,
        goalPollMs = 1L,
        linkRetryMs = 1L,
        maxGoals = 10,
        goalTimeoutMs = goalTimeoutMs,
        firstPoseTimeoutMs = 2_000L,
        firstSweepTimeoutMs = 2_000L,
    )

    /**
     * A small 10 m x 10 m map at 0.5 m/cell, with the robot sitting exactly on the
     * centre of its own cell. The robot's own cell is never written by the mapper, so
     * the first free cells beside it form a frontier 0.5 m away — beyond both the
     * coordinator's 0.30 m "already at the frontier" radius and its 0.15 m waypoint
     * floor, so a goal is actually dispatched.
     */
    private fun normalConfig() = NavigationConfig(
        width = 21,
        height = 21,
        resolutionM = 0.5,
        originXM = -5.25,
        originYM = -5.25,
        frontierOptions = FrontierOptions(passabilityRadiusM = 0.0, minClusterCells = 1),
        // Test-only: allow the planner to route through unknown cells so the
        // synthetic map cannot fail merely because the free ring is thin.
        planOptions = PlanOptions(robotRadiusM = 0.0, unknownTraversable = true),
    )

    /** One-cell map: no cell can ever become FREE, so there is no frontier. */
    private fun noFrontierConfig() = NavigationConfig(
        width = 1,
        height = 1,
        resolutionM = 1.0,
        originXM = -0.5,
        originYM = -0.5,
        frontierOptions = FrontierOptions(
            passabilityRadiusM = 0.0,
            countMapEdgesAsUnknown = false,
        ),
        planOptions = PlanOptions(robotRadiusM = 0.0),
    )

    /** Same synthetic map as [normalConfig], but no cluster can ever be big enough. */
    private fun allClustersExcludedConfig() = normalConfig().copy(
        frontierOptions = FrontierOptions(passabilityRadiusM = 0.0, minClusterCells = 1_000),
    )

    private suspend fun ExploreCoordinator.awaitStatus(
        predicate: (ExploreStatus) -> Boolean,
    ): ExploreStatus = withTimeout(5_000L) { status.first(predicate) }

    private class FakeClock(start: Long) {
        private val value = AtomicLong(start)
        fun now(): Long = value.get()
        fun advance(ms: Long): Long = value.addAndGet(ms)
    }

    private class FakeGate(open: Boolean) {
        @Volatile var open: Boolean = open
    }

    private class FakeSensors(
        private val clock: FakeClock,
        private val rangeMm: Int,
        private val gate: FakeGate,
    ) : ExploreSensorSource {
        override suspend fun ensureLidarStarted(): ExploreLidarStart =
            ExploreLidarStart.Started("LIDAR_START_QUEUED_HTTP")

        private suspend fun awaitOpen() {
            while (!gate.open) delay(1L)
        }

        override suspend fun readOdom(): ExploreOdom {
            awaitOpen()
            val atMs = clock.advance(10L)
            return ExploreOdom(Pose2D.IDENTITY, atMs, 1L, 1L)
        }

        override suspend fun readLidarDocument(): String {
            awaitOpen()
            val sweepAtMs = clock.advance(100L)
            return lidarDocument(sweepAtMs, rangeMm)
        }
    }

    private class FakeTransport(private val finishGoals: Boolean) : ExploreTransport {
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
        /** What the next submission returns; UNKNOWN exercises the WP-C2 reconciler. */
        @Volatile var submissionState = EspTaskSubmissionState.ACCEPTED
        /** When true, the read-only STATUS evidence below is available. */
        @Volatile var provideEvidence = false
        @Volatile var evidenceStopCounter: Long? = 1L
        val sent = AtomicInteger()
        val completions = AtomicInteger()
        val stops = AtomicInteger()
        @Volatile var lastStopTag: dev.mibot.runtime.esp.StopCallerTag? = null
        @Volatile var lastSentGoalId: Int = 0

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
            if (submissionState == EspTaskSubmissionState.ACCEPTED) sent.incrementAndGet()
            return EspTaskSubmission(submissionState, id, boot, "FAKE", submissionState.name)
        }

        override suspend fun readGoalById(id: Int): JSONObject =
            JSONObject()
                .put("found", true)
                .put("id", id)
                .put("state", if (finishGoals) "FINISHED" else "RUNNING")
                .put("success", finishGoals)
                .put("reason", if (finishGoals) "REACHED" else "RUNNING")

        override suspend fun readGoalStatusEvidence(): ExploreGoalEvidence? =
            if (!provideEvidence) null else ExploreGoalEvidence(
                bootId = boot,
                stopCounter = evidenceStopCounter,
                activeGoalId = lastSentGoalId.toLong(),
            )

        override fun completeGoal(id: Int) {
            completions.incrementAndGet()
        }

        override fun stop(callerTag: dev.mibot.runtime.esp.StopCallerTag, explicitGlobalStop: Boolean) {
            lastStopTag = callerTag
            stops.incrementAndGet()
        }
    }

}

/**
 * A goal budget no test run can reach. The fake sensors move the fake clock ~110 ms per poll
 * while the real poll interval is 1 ms, so fake time runs ~100x faster than wall time; cases
 * that keep a goal RUNNING only to assert something else must not race the 5 s default budget.
 */
private const val NO_GOAL_TIMEOUT_FOR_THIS_TEST = 600_000L

/** The firmware `/api/lidar` shape: 90 bins, first at 2°, 4° step.
 *  Bins 0..19 (2°..78°) report no echo, which leaves a real UNKNOWN wedge and therefore a
 *  frontier; every other bin hits a wall at [rangeMm]. */
private fun lidarDocument(sweepAtMs: Long, rangeMm: Int): String = buildString {
    append("{\"sweepAt\":").append(sweepAtMs)
    append(",\"boot\":1,\"originId\":1,\"session\":1,\"epoch\":1")
    append(",\"health\":\"FRESH_COMPLETE_SWEEP\",\"fresh\":true,\"enabled\":true")
    append(",\"coveragePct\":100,\"ageMs\":0,\"revolutions\":10,\"points\":[")
    for (bin in 0 until 90) {
        if (bin > 0) append(',')
        append('[').append(2.0 + 4.0 * bin).append(',')
        append(if (bin >= 20 && rangeMm > 0) rangeMm else 0).append(']')
    }
    append("]}")
}
