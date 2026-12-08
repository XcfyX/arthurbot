package dev.mibot.core.motion

import dev.mibot.core.link.RobotPose
import dev.mibot.core.state.ActionResult
import dev.mibot.core.state.BodyState
import dev.mibot.core.state.Pose
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.math.PI
import kotlin.test.*

/**
 * ESP-authoritative pose mode: position comes from the link, never from the command.
 *
 * Still software evidence. The authority here is a hand-driven flow, so a pass says the adapter stops
 * estimating and stays honest about unknown samples — not that a body moved.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CountGoalAuthoritativePoseTest {
    private val identity = CountGoalIdentity(boot = 71, session = 7, epoch = 1)

    private val espAtOneMetre = robotPose(xMm = 1000.0, yMm = 500.0, headingDeg = 90.0)

    private fun robotPose(
        xMm: Double? = 0.0,
        yMm: Double? = 0.0,
        headingDeg: Double? = 0.0,
        valid: Boolean = true,
        estimated: Boolean = false,
    ) = RobotPose(
        valid = valid, reason = null, xMm = xMm, yMm = yMm, headingDeg = headingDeg,
        speedMmS = 0.0, distanceMm = 0.0, estimated = estimated, calibrated = false, slipSuspected = false,
    )

    @Test fun aCompletedGoalDoesNotAdvanceThePoseWhenEspIsAuthoritative() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val authority = MutableStateFlow(Pose())
        val body = CountGoalBodyService(
            endpoint, identity, clock = { testScheduler.currentTime },
            authoritativePose = authority, authorityScope = backgroundScope,
        )
        assertTrue(body.poseAuthoritative)
        body.connect()
        runCurrent()
        authority.value = CountGoalBodyFactory.espAuthoritativePose(espAtOneMetre)
        runCurrent()
        val move = async { body.move(0.2, 0.15) }
        advanceUntilIdle()
        assertEquals(ActionResult.SUCCESS, move.await())
        assertEquals(MotionTaskState.COMPLETED, body.lastOutcome?.state)
        // The goal completed, but the commanded 0.2 m is not where the robot is: ESP said 1.0 m and the
        // pose still says exactly that.
        val pose = body.state.value.pose
        assertEquals(1.0, pose.xM, 1e-9)
        assertEquals(0.5, pose.yM, 1e-9)
        assertEquals(PI / 2, pose.headingRad, 1e-12)
        assertTrue(pose.valid)
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
        body.disconnect()
    }

    @Test fun espMillimetresAndDegreesBecomeMetresAndRadiansUnchanged() {
        val pose = CountGoalBodyFactory.espAuthoritativePose(espAtOneMetre)
        assertTrue(pose.valid)
        assertEquals(1.0, pose.xM, 1e-12)
        assertEquals(0.5, pose.yM, 1e-12)
        assertEquals(PI / 2, pose.headingRad, 1e-12)
        // An authority label is not a physical claim, and `simulated` survives it.
        assertTrue(pose.simulated)
        assertEquals("esp.pose", pose.source)
    }

    @Test fun estimatedEspPoseIsUsableButLabelledEstimated() {
        val pose = CountGoalBodyFactory.espAuthoritativePose(espAtOneMetre.copy(estimated = true))
        assertTrue(pose.valid)
        assertEquals(1.0, pose.xM, 1e-12)
        assertEquals(0.5, pose.yM, 1e-12)
        assertEquals(PI / 2, pose.headingRad, 1e-12)
        assertTrue(pose.simulated)
        // Dead-reckoned ESP odometry is named as such, never as absolute measurement.
        assertEquals("esp.pose.estimated", pose.source)
    }

    @Test fun invalidStaleOrIncompleteEspSamplesAreUnknownNotZero() {
        val robot = espAtOneMetre
        val cases = listOf(
            CountGoalBodyFactory.espAuthoritativePose(robot.copy(valid = false)),
            CountGoalBodyFactory.espAuthoritativePose(null),
            CountGoalBodyFactory.espAuthoritativePose(robot, stale = true),
            CountGoalBodyFactory.espAuthoritativePose(robot.copy(xMm = null)),
            CountGoalBodyFactory.espAuthoritativePose(robot.copy(yMm = null)),
            CountGoalBodyFactory.espAuthoritativePose(robot.copy(headingDeg = null)),
            CountGoalBodyFactory.espAuthoritativePose(robot.copy(xMm = Double.NaN)),
            CountGoalBodyFactory.espAuthoritativePose(robot.copy(yMm = Double.POSITIVE_INFINITY)),
            CountGoalBodyFactory.espAuthoritativePose(robot.copy(headingDeg = Double.NEGATIVE_INFINITY)),
        )
        for (pose in cases) {
            assertFalse(pose.valid, "must not claim validity for ${pose.source}")
            assertEquals(0.0, pose.xM)
            assertEquals(0.0, pose.yM)
            assertEquals(0.0, pose.headingRad)
            assertTrue(pose.simulated)
            assertNotNull(pose.source)
        }
    }

    @Test fun anAuthorityThatGoesInvalidClearsThePoseInsteadOfFreezingIt() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val authority = MutableStateFlow(Pose())
        val body = CountGoalBodyService(
            endpoint, identity, clock = { testScheduler.currentTime },
            authoritativePose = authority, authorityScope = backgroundScope,
        )
        body.connect()
        runCurrent()
        authority.value = CountGoalBodyFactory.espAuthoritativePose(espAtOneMetre)
        runCurrent()
        assertTrue(body.state.value.pose.valid)
        // Link dropped / boot changed: the store says "no live sample" and the body must agree.
        authority.value = Pose(valid = false, source = "esp.pose")
        runCurrent()
        val pose = body.state.value.pose
        assertFalse(pose.valid)
        assertEquals(0.0, pose.xM)
        assertEquals(0.0, pose.yM)
        assertTrue(pose.simulated)
        body.disconnect()
    }

    @Test fun disconnectDropsAuthorityValidity() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val authority = MutableStateFlow(Pose())
        val body = CountGoalBodyService(
            endpoint, identity, clock = { testScheduler.currentTime },
            authoritativePose = authority, authorityScope = backgroundScope,
        )
        body.connect()
        runCurrent()
        authority.value = CountGoalBodyFactory.espAuthoritativePose(espAtOneMetre)
        runCurrent()
        body.disconnect()
        val pose = body.state.value.pose
        assertFalse(pose.valid)
        assertEquals(0.0, pose.xM)
        assertEquals(0.0, pose.yM)
        assertEquals(0.0, pose.headingRad)
        assertEquals("esp.pose", pose.source)
        assertTrue(pose.simulated)
        assertFalse(body.state.value.bodyConnected)
    }

    @Test fun disconnectStopsTheAcceptedGoalAndDropsAuthorityValidity() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val authority = MutableStateFlow(Pose())
        val body = CountGoalBodyService(
            endpoint, identity, clock = { testScheduler.currentTime },
            authoritativePose = authority, authorityScope = backgroundScope,
        )
        body.connect()
        authority.value = CountGoalBodyFactory.espAuthoritativePose(espAtOneMetre)
        runCurrent()
        val move = async { body.move(0.2, 0.15) }
        runCurrent()
        assertEquals(BodyState.MOVING, body.state.value.motionState)

        body.disconnect()
        advanceUntilIdle()

        assertEquals(ActionResult.CANCELLED, move.await())
        assertEquals(MotionTaskState.CANCELLED, body.lastOutcome?.state)
        assertFalse(body.state.value.bodyConnected)
        assertFalse(body.state.value.pose.valid)
    }

    @Test fun explicitStopCancelsAndStopsTheAcceptedGoal() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(
            endpoint, identity, clock = { testScheduler.currentTime },
            authoritativePose = MutableStateFlow(Pose()), authorityScope = backgroundScope,
        )
        body.connect()
        val move = async { body.move(0.2, 0.15) }
        runCurrent()
        val stopCounter = endpoint.stopCounter()

        body.stop()
        advanceUntilIdle()

        assertEquals(ActionResult.CANCELLED, move.await())
        assertEquals(MotionTaskState.CANCELLED, body.lastOutcome?.state)
        assertEquals(stopCounter + 1L, endpoint.stopCounter())
        assertEquals(BodyState.STOPPED, body.state.value.motionState)
    }

    @Test fun theSoftwareBranchStillAdvancesThePoseByTheCommand() = runTest {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { testScheduler.currentTime })
        val body = CountGoalBodyService(endpoint, identity, clock = { testScheduler.currentTime })
        assertFalse(body.poseAuthoritative)
        body.connect()
        val move = async { body.move(0.2, 0.15) }
        advanceUntilIdle()
        assertEquals(ActionResult.SUCCESS, move.await())
        assertEquals(0.2, body.state.value.pose.xM, 1e-9)
        assertTrue(body.state.value.pose.simulated)
    }

    @Test fun aProviderWithoutAScopeIsRefused() {
        val endpoint = SimulatedCountGoalEndpoint(identity, clock = { 0 })
        assertFailsWith<IllegalArgumentException> {
            CountGoalBodyService(endpoint, identity, authoritativePose = MutableStateFlow(Pose()))
        }
    }
}
