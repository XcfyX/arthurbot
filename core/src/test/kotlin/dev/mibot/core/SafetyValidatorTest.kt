package dev.mibot.core

import dev.mibot.core.safety.*
import dev.mibot.core.skills.Skill
import dev.mibot.core.state.*
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.assertFailsWith

class SafetyValidatorTest {
    private val move = Skill.Move(.1)
    private val world = WorldState(system = SystemInfo(SystemState.READY),
        body = BodyInfo(bodyConnected = true, pose = Pose(valid = true)))
    private val clear = MotionEvidence(1, 9_000, 30_000, EvidenceSource.SIMULATED, true,
        front = SafetyRisk.CLEAR, rear = SafetyRisk.CLEAR, people = SafetyRisk.CLEAR,
        support = SafetyRisk.CLEAR, target = SafetyRisk.CLEAR)
    private val context = SafetyContext(world, epoch = 3, requestEpoch = 3, bodySession = 7,
        nowMs = 10_000, deadlineMs = 40_000, evidence = clear)

    private fun permit(skill: Skill = move, ctx: SafetyContext = context): Permit =
        assertIs<SafetyDecision.Allow>(SafetyValidator.evaluate(skill, ctx)).permit
    private fun denied(ctx: SafetyContext = context, skill: Skill = move, reason: String? = null) {
        val denial = assertIs<SafetyDecision.Deny>(SafetyValidator.evaluate(skill, ctx))
        if (reason != null) assertEquals(reason, denial.reason)
    }
    private fun evidence(e: MotionEvidence, skill: Skill = move) = denied(context.copy(evidence = e), skill)

    @Test fun stopAlwaysAllowsEvenWhenEveryMotionGateFails() {
        val ctx = context.copy(world = WorldState(system = SystemInfo(SystemState.EMERGENCY),
            body = BodyInfo(bodyType = BodyType.USB)), requestEpoch = -1, nowMs = -1,
            deadlineMs = -2, foreground = false, motionStopLatch = true,
            evidence = clear.copy(healthy = false))
        assertEquals(false, permit(Skill.Stop, ctx).simulated)
        assertEquals(true, permit(Skill.Stop).simulated)
    }

    @Test fun mockWithoutEvidenceIsDenied() {
        // Fail-closed: no observation is not an observation. The old "allow without evidence"
        // fallback let a motion grant exist with nobody having measured the surroundings.
        denied(context.copy(evidence = null), reason = "EVIDENCE_MISSING")
    }

    @Test fun mockWithEvidenceIsOnlyBoundedSimulation() {
        val grant = permit()
        assertTrue(grant.simulated)
        assertEquals(clear, grant.evidence)
        assertEquals(move, grant.skill)
        assertEquals(3L, grant.epoch)
        assertEquals(7L, grant.bodySession)
        assertEquals(25_000L, grant.expiresAtMs)
    }

    @Test fun deadlineAndEvidenceCapLifetime() {
        assertEquals(10_100L, permit(ctx = context.copy(deadlineMs = 10_100)).expiresAtMs)
        assertEquals(10_200L, permit(ctx = context.copy(evidence = clear.copy(expiresAtMs = 10_200))).expiresAtMs)
        denied(context.copy(deadlineMs = 10_000))
        denied(context.copy(nowMs = -1))
    }

    @Test fun lifetimeAdditionDoesNotOverflow() {
        assertEquals(Long.MAX_VALUE, permit(ctx = context.copy(nowMs = Long.MAX_VALUE - 10,
            deadlineMs = Long.MAX_VALUE,
            evidence = clear.copy(observedAtMs = 0, expiresAtMs = Long.MAX_VALUE))).expiresAtMs)
    }

    @Test fun staleEpochDenied() = denied(context.copy(requestEpoch = 2), reason = "EPOCH_CHANGED")
    @Test fun stopLatchDenied() = denied(context.copy(motionStopLatch = true), reason = "STOP_LATCHED")
    @Test fun backgroundDenied() = denied(context.copy(foreground = false), reason = "BACKGROUND")
    @Test fun disconnectedDenied() = denied(context.copy(world = world.copy(body = world.body.copy(bodyConnected = false))))
    @Test fun obstacleDenied() = denied(context.copy(world = world.copy(body = world.body.copy(obstacleBlocked = true))))

    @Test fun forbiddenSystemStatesDenied() {
        for (state in listOf(SystemState.BOOT, SystemState.SLEEP, SystemState.FAULT, SystemState.EMERGENCY)) {
            denied(context.copy(world = world.copy(system = SystemInfo(state))))
        }
    }

    @Test fun physicalDisabledWithSimulatedEvidence() {
        denied(context.copy(world = world.copy(body = world.body.copy(bodyType = BodyType.USB)),
            evidence = clear), reason = "PHYSICAL_DISABLED")
    }

    @Test fun qualifiedSensorDoesNotEnablePhysicalExecution() {
        denied(context.copy(world = world.copy(body = world.body.copy(bodyType = BodyType.USB)),
            evidence = clear.copy(source = EvidenceSource.QUALIFIED_SENSOR)), reason = "PHYSICAL_DISABLED")
    }

    @Test fun physicalDisabledWithoutEvidence() {
        denied(context.copy(world = world.copy(body = world.body.copy(bodyType = BodyType.USB))), reason = "PHYSICAL_DISABLED")
    }

    @Test fun physicalPoseCannotMasqueradeAsMock() {
        denied(context.copy(world = world.copy(body = world.body.copy(pose = Pose(simulated = false)))))
    }

    @Test fun nonfinitePoseDenied() {
        for (pose in listOf(Pose(xM = Double.NaN), Pose(yM = Double.POSITIVE_INFINITY),
            Pose(headingRad = Double.NEGATIVE_INFINITY))) {
            denied(context.copy(world = world.copy(body = world.body.copy(pose = pose))))
        }
    }

    @Test fun finitePoseStillNeedsToBeALiveValidSample() {
        // A pose that names where it came from (esp.pose / esp.telemetry) must be `valid`; a sample
        // that says "I am from the ESP but not currently valid" cannot authorise motion.
        denied(context.copy(world = world.copy(body = world.body.copy(
            pose = Pose(valid = false, source = "esp.pose")))), reason = "INVALID_SIMULATED_POSE")
        denied(context.copy(world = world.copy(body = world.body.copy(
            pose = Pose(xM = 1.0, simulated = false, valid = true)))), reason = "INVALID_SIMULATED_POSE")
    }

    @Test fun invalidMotionParametersDenied() {
        for (skill in listOf(Skill.Move(0.0), Skill.Move(Double.NaN), Skill.Move(1.01),
            Skill.Move(.1, Double.NaN), Skill.Move(.1, .26), Skill.Move(.1, .01),
            Skill.Rotate(0.0), Skill.Rotate(Double.POSITIVE_INFINITY), Skill.Rotate(PI + .1),
            Skill.LookDirection(Double.NaN), Skill.BackAway(-.1), Skill.BackAway(.31),
            Skill.RotateTo(Double.NaN), Skill.RotateTo(PI + .1), Skill.Approach(""),
            Skill.Follow(" "), Skill.Search("x".repeat(101)))) denied(skill = skill)
    }

    @Test fun nonmotionRetainsExistingParameterValidation() {
        denied(skill = Skill.Wait(60_001))
        denied(skill = Skill.Speak("x".repeat(501)))
        permit(Skill.ReportBattery, context.copy(world = WorldState(), foreground = false, motionStopLatch = true))
    }

    @Test fun evidenceWithNegativeVersionDenied() = evidence(clear.copy(version = -1))
    @Test fun evidenceWithNegativeObservationDenied() = evidence(clear.copy(observedAtMs = -1))
    @Test fun evidenceFromFutureDenied() = evidence(clear.copy(observedAtMs = 10_001))
    @Test fun expiredEvidenceDenied() = evidence(clear.copy(expiresAtMs = 10_000))
    @Test fun invertedEvidenceTimestampsDenied() = evidence(clear.copy(observedAtMs = 9_000, expiresAtMs = 8_000))
    @Test fun unhealthyEvidenceDenied() = evidence(clear.copy(healthy = false))
    @Test fun camera2dNeverIssuesMotionGrant() = evidence(clear.copy(source = EvidenceSource.CAMERA_2D))

    @Test fun peopleMustBeExplicitlyClear() {
        for (risk in listOf(SafetyRisk.UNKNOWN, SafetyRisk.BLOCKED)) evidence(clear.copy(people = risk))
    }

    @Test fun tableEdgeOrUnknownSupportDenied() {
        for (risk in listOf(SafetyRisk.UNKNOWN, SafetyRisk.BLOCKED)) evidence(clear.copy(support = risk))
    }

    @Test fun forwardChecksFrontOnly() {
        evidence(clear.copy(front = SafetyRisk.BLOCKED))
        evidence(clear.copy(front = SafetyRisk.UNKNOWN))
        permit(ctx = context.copy(evidence = clear.copy(rear = SafetyRisk.BLOCKED)))
    }

    @Test fun negativeMoveChecksRearOnly() {
        val back = Skill.Move(-.1)
        evidence(clear.copy(rear = SafetyRisk.BLOCKED), back)
        permit(back, context.copy(evidence = clear.copy(front = SafetyRisk.BLOCKED)))
    }

    @Test fun backAwayNeedsRearButNoTarget() {
        evidence(clear.copy(rear = SafetyRisk.UNKNOWN), Skill.BackAway())
        permit(Skill.BackAway(), context.copy(evidence = clear.copy(front = SafetyRisk.BLOCKED,
            target = SafetyRisk.UNKNOWN)))
    }

    @Test fun rotationAndLookCheckBothSidesWithoutTarget() {
        for (skill in listOf(Skill.Rotate(.1), Skill.LookDirection(-.1), Skill.RotateTo(.1))) {
            evidence(clear.copy(front = SafetyRisk.BLOCKED), skill)
            evidence(clear.copy(rear = SafetyRisk.UNKNOWN), skill)
            permit(skill, context.copy(evidence = clear.copy(target = SafetyRisk.UNKNOWN)))
        }
    }

    @Test fun targetNavigationRequiresClearTargetAndBothDirections() {
        for (skill in listOf(Skill.GoTo(NavLocation("desk", 1.0, 0.0)), Skill.Approach("person"),
            Skill.Search("person"), Skill.Follow("person"), Skill.Explore)) {
            evidence(clear.copy(target = SafetyRisk.UNKNOWN), skill)
            evidence(clear.copy(target = SafetyRisk.BLOCKED), skill)
            evidence(clear.copy(front = SafetyRisk.UNKNOWN), skill)
            evidence(clear.copy(rear = SafetyRisk.BLOCKED), skill)
            permit(skill, context.copy(evidence = clear))
        }
    }

    @Test fun goToRequiresFiniteSimulatedTarget() {
        permit(Skill.GoTo(NavLocation("desk", 1.0, 0.0)))
        denied(skill = Skill.GoTo(NavLocation("desk", 1.0, 0.0, simulated = false)), reason = "INVALID_SIMULATED_TARGET")
        assertFailsWith<IllegalArgumentException> { NavLocation("desk", Double.NaN, 0.0) }
        assertFailsWith<IllegalArgumentException> { NavLocation("desk", 0.0, Double.POSITIVE_INFINITY) }
        denied(context.copy(evidence = null), skill = Skill.GoTo(NavLocation("desk", 1.0, 0.0)),
            reason = "EVIDENCE_MISSING")
    }

    @Test fun enabledCameraMustHaveHealthyTimelyFrame() {
        val good = PerceptionInfo(cameraRunning = true, cameraHealthy = true, lastFrameAtMs = 10_000)
        for (camera in listOf(good.copy(cameraHealthy = false), good.copy(cameraHealthy = null),
            good.copy(cameraAvailable = false), good.copy(lastFrameAtMs = null),
            good.copy(lastFrameAtMs = -1), good.copy(lastFrameAtMs = 10_001), good.copy(lastFrameAtMs = 7_799))) {
            denied(context.copy(world = world.copy(perception = camera)), reason = "CAMERA_UNHEALTHY_OR_STALE")
        }
        permit(ctx = context.copy(world = world.copy(perception = good.copy(lastFrameAtMs = 7_800))))
    }

    @Test fun permitRejectsChangedSkillEpochOrSession() {
        val grant = permit()
        assertEquals("SKILL_CHANGED", SafetyValidator.revalidate(grant, Skill.Move(.2), context))
        assertEquals("EPOCH_CHANGED", SafetyValidator.revalidate(grant, move, context.copy(epoch = 4, requestEpoch = 4)))
        assertEquals("EPOCH_CHANGED", SafetyValidator.revalidate(grant, move, context.copy(requestEpoch = 4)))
        assertEquals("BODY_SESSION_CHANGED", SafetyValidator.revalidate(grant, move, context.copy(bodySession = 8)))
    }

    @Test fun completeEvidenceIsBoundToPermit() {
        val ctx = context.copy(evidence = clear)
        val grant = permit(ctx = ctx)
        val changedContent = listOf(
            clear.copy(source = EvidenceSource.QUALIFIED_SENSOR), clear.copy(healthy = false),
            clear.copy(front = SafetyRisk.BLOCKED), clear.copy(rear = SafetyRisk.UNKNOWN),
            clear.copy(people = SafetyRisk.BLOCKED), clear.copy(support = SafetyRisk.UNKNOWN),
            clear.copy(target = SafetyRisk.UNKNOWN))
        for (changed in changedContent) assertEquals("EVIDENCE_CHANGED",
            SafetyValidator.revalidate(grant, move, ctx.copy(evidence = changed)))
        // No observation at all is also not the permit's observation.
        assertEquals("EVIDENCE_CHANGED", SafetyValidator.revalidate(grant, move, ctx.copy(evidence = null)))
        // A refresh (new version and timestamps, same risk picture) is not a change: the old
        // whole-record equality withdrew every grant as soon as the next frame arrived.
        val refreshed = clear.copy(version = 2, observedAtMs = 9_500, expiresAtMs = 31_000)
        assertNull(SafetyValidator.revalidate(grant, move, ctx.copy(nowMs = 10_500, evidence = refreshed)))
        // An older sample is a regression, not a refresh.
        assertEquals("EVIDENCE_CHANGED", SafetyValidator.revalidate(grant, move,
            ctx.copy(evidence = clear.copy(version = 0, observedAtMs = 8_000))))
        assertNull(SafetyValidator.revalidate(grant, move, ctx.copy(evidence = clear.copy())))
    }

    @Test fun originalPermitCannotBeExtendedByNewDeadline() {
        val ctx = context.copy(deadlineMs = 10_100)
        val grant = permit(ctx = ctx)
        assertNull(SafetyValidator.revalidate(grant, move, ctx.copy(nowMs = 10_099, deadlineMs = 40_000)))
        assertEquals("PERMIT_EXPIRED", SafetyValidator.revalidate(grant, move, ctx.copy(nowMs = 10_100, deadlineMs = 40_000)))
        assertEquals(10_100L, grant.expiresAtMs)
    }

    @Test fun revalidationChecksCurrentWorldAndSafetyConditions() {
        val grant = permit()
        for (changed in listOf(context.copy(motionStopLatch = true), context.copy(foreground = false),
            context.copy(deadlineMs = 10_000),
            context.copy(world = world.copy(body = world.body.copy(bodyConnected = false))),
            context.copy(world = world.copy(body = world.body.copy(obstacleBlocked = true))),
            context.copy(world = world.copy(system = SystemInfo(SystemState.EMERGENCY))),
            context.copy(world = world.copy(body = world.body.copy(pose = Pose(xM = Double.NaN)))),
            context.copy(world = world.copy(perception = PerceptionInfo(cameraRunning = true))))) {
            assertNotNull(SafetyValidator.revalidate(grant, move, changed))
        }
    }

    @Test fun mockPermitCannotSwitchToUsb() {
        assertEquals("BODY_TYPE_CHANGED", SafetyValidator.revalidate(permit(), move,
            context.copy(world = world.copy(body = world.body.copy(bodyType = BodyType.USB)))))
    }
}

