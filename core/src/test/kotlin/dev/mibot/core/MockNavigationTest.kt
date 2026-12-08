package dev.mibot.core

import dev.mibot.core.body.*
import dev.mibot.core.events.EventJournal
import dev.mibot.core.skills.*
import dev.mibot.core.state.*
import dev.mibot.core.voice.SpeechOutputService
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import kotlin.math.PI
import kotlin.test.*

@OptIn(ExperimentalCoroutinesApi::class)
class MockNavigationTest {
    private fun world(body: BodyService) = WorldStateStore(WorldState(system = SystemInfo(SystemState.READY), body = body.state.value))

    @Test fun goToUsesObservedRotatedPoseAndReportsSimulatedArrival() = runTest {
        val body = MockBodyService(.001, monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val world = world(body)
        val navigation = MockNavigation(world, body, EventJournal())
        val result = navigation.execute(Skill.GoTo(NavLocation("模拟桌边", .3, .4)))
        assertEquals(ActionResult.SUCCESS, result.result)
        assertEquals(NavigationStatus.ARRIVED, world.value.navigation.status)
        assertEquals(.3, body.state.value.pose.xM, .03)
        assertEquals(.4, body.state.value.pose.yM, .03)
        assertTrue(world.value.navigation.simulated)
        assertEquals(body.state.value.pose, world.value.body.pose)
    }

    @Test fun unknownVisualTargetsAndPhysicalLocationsNeverBecomeMetricMotion() = runTest {
        val body = MockBodyService(.001, monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val world = world(body)
        world.update { it.copy(navigation = NavigationInfo(lastKnownTargets = listOf(NavTarget("person1", "person", direction = Direction.LEFT)))) }
        val navigation = MockNavigation(world, body, EventJournal())
        for (skill in listOf(Skill.Approach("person1"), Skill.Follow("missing"), Skill.GoTo(NavLocation("物理桌边", .2, 0.0, false))))
            assertEquals(ActionResult.UNAVAILABLE, navigation.execute(skill).result)
        assertEquals(0.0, body.state.value.pose.xM)
        assertEquals(ActionResult.BLOCKED, navigation.execute(Skill.GoTo(NavLocation("远处", 2.1, 0.0))).result)
        assertEquals(ActionResult.UNAVAILABLE, MockNavigation(world(UsbEsp32BodyService()), UsbEsp32BodyService(), EventJournal()).execute(Skill.Explore).result)
    }

    @Test fun targetFollowTakesOneBoundedStepAndBackAwayUsesCurrentHeading() = runTest {
        val body = MockBodyService(.001, monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val world = world(body)
        world.update { it.copy(navigation = NavigationInfo(lastKnownTargets = listOf(NavTarget("mock1", "模拟目标", NavLocation("模拟目标", 1.0, 0.0))))) }
        val navigation = MockNavigation(world, body, EventJournal())
        assertEquals(ActionResult.SUCCESS, navigation.execute(Skill.Follow("mock1")).result)
        assertEquals(.3, body.state.value.pose.xM, .0001)
        assertEquals(NavigationStatus.IDLE, world.value.navigation.status)
        assertEquals(ActionResult.SUCCESS, navigation.execute(Skill.RotateTo(PI / 2)).result)
        assertEquals(ActionResult.SUCCESS, navigation.execute(Skill.BackAway(.1)).result)
        assertEquals(-.1, body.state.value.pose.yM, .0001)
        assertEquals(ActionResult.UNAVAILABLE, navigation.execute(Skill.Search("mock1")).result)
        assertTrue(world.value.navigation.detail.contains("不能确认找到"))
    }

    @Test fun obstacleDisconnectedAndEmergencyBlockMockNavigation() = runTest {
        val body = MockBodyService(.001, monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val world = world(body)
        val navigation = MockNavigation(world, body, EventJournal())
        body.setObstacle(true)
        assertEquals(ActionResult.BLOCKED, navigation.execute(Skill.Explore).result)
        body.setObstacle(false); body.disconnect()
        assertEquals(ActionResult.BLOCKED, navigation.execute(Skill.Explore).result)
        body.connect(); world.update { it.copy(system = SystemInfo(SystemState.EMERGENCY)) }
        assertEquals(ActionResult.BLOCKED, navigation.execute(Skill.BackAway()).result)
        assertEquals(Pose(valid = true, source = "sim.body"), body.state.value.pose)
    }

    @Test fun stopCancelsGoalWithoutLateMovementAndOldCleanupCannotReplaceNewGoal() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val world = world(body)
        val navigation = MockNavigation(world, body, EventJournal())
        val first = launch { navigation.execute(Skill.GoTo(NavLocation("第一目标", .8, 0.0))) }
        runCurrent()
        first.cancel(); body.stop()
        val second = async { navigation.execute(Skill.GoTo(NavLocation("第二目标", .1, 0.0))) }
        runCurrent()
        assertEquals("第二目标", world.value.navigation.target?.label)
        assertEquals(NavigationStatus.MOVING, world.value.navigation.status)
        advanceUntilIdle()
        assertTrue(first.isCancelled)
        assertEquals(ActionResult.SUCCESS, second.await().result)
        assertEquals(.1, body.state.value.pose.xM, .0001)
        assertEquals("第二目标", world.value.navigation.target?.label)
        assertEquals(NavigationStatus.ARRIVED, world.value.navigation.status)
    }

    @Test fun navigationTimeoutIsTerminalAndDoesNotRetryOrInventArrival() = runTest {
        val delegate = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); delegate.connect()
        var dispatches = 0
        val body = object : BodyService by delegate {
            override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { dispatches++; delay(20_000); return ActionResult.SUCCESS }
        }
        val world = world(body)
        val result = MockNavigation(world, body, EventJournal()).execute(Skill.GoTo(NavLocation("超时目标", .1, 0.0)))
        assertEquals(ActionResult.TIMEOUT, result.result)
        assertEquals(1, dispatches)
        assertEquals(NavigationStatus.FAILED, world.value.navigation.status)
        assertEquals(0.0, body.state.value.pose.xM)
    }

    @Test fun successfulPrimitiveWithoutObservedProgressCannotReportArrival() = runTest {
        val delegate = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); delegate.connect()
        var dispatches = 0
        val body = object : BodyService by delegate {
            override suspend fun move(distanceM: Double, speedMps: Double): ActionResult { dispatches++; return ActionResult.SUCCESS }
        }
        val world = world(body)
        val result = MockNavigation(world, body, EventJournal()).execute(Skill.GoTo(NavLocation("无进展目标", .1, 0.0)))
        assertEquals(ActionResult.BLOCKED, result.result)
        assertEquals(8, dispatches)
        assertEquals(NavigationStatus.BLOCKED, world.value.navigation.status)
        assertEquals(0.0, body.state.value.pose.xM)
    }

    @Test fun parametersRejectNonFiniteInputsAndOversizedTargets() {
        val world = WorldState(system = SystemInfo(SystemState.READY), body = BodyInfo(bodyConnected = true))
        for (value in listOf(Double.NaN, Double.POSITIVE_INFINITY, -.1, 0.0, .31))
            assertNotNull(ExecutionValidator.validate(Skill.BackAway(value), world))
        for (value in listOf(Double.NaN, Double.NEGATIVE_INFINITY, PI + .1))
            assertNotNull(ExecutionValidator.validate(Skill.RotateTo(value), world))
        assertNotNull(ExecutionValidator.validate(Skill.Approach(""), world))
        assertNotNull(ExecutionValidator.validate(Skill.Follow("x".repeat(101)), world))
        assertFailsWith<IllegalArgumentException> { NavLocation("nan", Double.NaN, 0.0) }
        assertFailsWith<IllegalArgumentException> { NavigationInfo(lastKnownTargets = List(17) { NavTarget("$it", "target") }) }
    }

    @Test fun inspectUsesFreshSuccessfulObservationsAndKeepsAutonomousModeSilent() = runTest {
        val body = MockBodyService(monotonicMs = { testScheduler.currentTime }, isSimulated = true); body.connect()
        val world = world(body)
        var spoken = 0
        val voice = object : SpeechOutputService {
            override suspend fun speak(text: String): Boolean { spoken++; return true }
            override fun stop() {}
        }
        val executor = SkillExecutor(world, body, voice, EventJournal(), monotonicMs = { testScheduler.currentTime })
        world.update { it.copy(task = it.task.copy(autonomous = true), perception = it.perception.copy(cameraRunning = true)) }
        assertEquals(ActionResult.UNAVAILABLE, executor.execute(Skill.Inspect).result)
        world.observe(PerceptionObservation(1, 0, listOf(DetectedObject("cup", .8, BoundingBox(.1, .1, .3, .4))), 10, "test"))
        val observed = executor.execute(Skill.Inspect)
        assertEquals(ActionResult.SUCCESS, observed.result)
        assertTrue(observed.detail.contains("cup"))
        assertEquals(0, spoken)
        advanceTimeBy(2300)
        assertEquals(ActionResult.UNAVAILABLE, executor.execute(Skill.Inspect).result)
        assertEquals(0, spoken)
    }
}
