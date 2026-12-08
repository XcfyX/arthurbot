package dev.mibot.core.safety

import dev.mibot.core.skills.ExecutionValidator
import dev.mibot.core.skills.Skill
import dev.mibot.core.skills.isGimbalMotion
import dev.mibot.core.skills.isNavigation
import dev.mibot.core.state.BodyType
import dev.mibot.core.state.SystemState

/** Stage 2A grants bounded simulation only; observations cannot enable physical output. */
object SafetyValidator {
    /**
     * The explicit observation a **simulated** body contributes when no sensor evidence exists.
     *
     * A software body has no camera or depth source, so it cannot produce measured evidence; what it
     * can state is that its world is simulated, time-bounded and clear for its own model. Making it
     * explicit keeps the validator fail-closed — nothing authorises motion without an attributed,
     * expiring observation — while leaving the bounded simulation path usable. It is never accepted
     * for a non-simulated body and never raises `simulated = false`.
     */
    fun simulatedEvidence(nowMs: Long, deadlineMs: Long = Long.MAX_VALUE): MotionEvidence {
        val lifetimeEnd = if (nowMs > Long.MAX_VALUE - 16_000) Long.MAX_VALUE else nowMs + 16_000
        val cap = if (deadlineMs > Long.MAX_VALUE - 1_000) Long.MAX_VALUE else deadlineMs + 1_000
        return MotionEvidence(
            version = 1, observedAtMs = nowMs, expiresAtMs = minOf(cap, lifetimeEnd),
            source = EvidenceSource.SIMULATED, healthy = true,
            front = SafetyRisk.CLEAR, rear = SafetyRisk.CLEAR, people = SafetyRisk.CLEAR,
            support = SafetyRisk.CLEAR, target = SafetyRisk.CLEAR,
        )
    }

    fun evaluate(skill: Skill, context: SafetyContext): SafetyDecision {
        val simulated = context.world.body.bodyType == BodyType.MOCK
        fun allow() = SafetyDecision.Allow(Permit(skill, context.epoch, context.bodySession,
            context.evidence, minOf(context.deadlineMs,
                if (context.nowMs > Long.MAX_VALUE - 15_000) Long.MAX_VALUE else context.nowMs + 15_000,
                context.evidence?.expiresAtMs ?: Long.MAX_VALUE), simulated,
            cameraRequired = context.world.perception.cameraRunning))
        fun deny(reason: String) = SafetyDecision.Deny(reason)

        if (skill == Skill.Stop) return allow()
        ExecutionValidator.validate(skill, context.world)?.let { return deny(it) }
        if (context.nowMs < 0 || context.deadlineMs <= context.nowMs) return deny("DEADLINE_EXPIRED")
        /*
         * 云台偏航（canonical v1.3）走自己的否决点，而不是底盘那一套：
         * 前台、非 BOOT/SLEEP/FAULT/EMERGENCY、未落 STOP 锁存、epoch 未被抢占、软限位（ExecutionValidator
         * 已按 ±180 收口，设备软限位在 GazeService 里拒绝而不钳位）。
         *
         * 为什么**不**套底盘检查：底盘要求 MockBody（PHYSICAL_DISABLED）、身体连接、前向净空与证据快照，
         * 这些都不描述一个固定在车身上的云台；把云台一起挡掉正是本单要修的问题。
         * `armed` 在本仓只有 AI 工具层（SafetyGate 的 GateContext）有真实字段，这四个工具在那里都是
         * REQUIRES_ARMED；Runtime 侧没有独立 armed 状态，这里以"同一条 in-process permit（authorizeMotion）
         * + epoch + 锁存"作为授权判据，见结果报告中的偏差说明。
         */
        if (skill.isGimbalMotion()) {
            if (context.epoch != context.requestEpoch) return deny("EPOCH_CHANGED")
            if (context.motionStopLatch) return deny("STOP_LATCHED")
            if (!context.foreground) return deny("BACKGROUND")
            if (context.world.system.runtimeState in setOf(
                    SystemState.BOOT, SystemState.SLEEP, SystemState.FAULT, SystemState.EMERGENCY)) {
                return deny("SYSTEM_STATE_FORBIDS_GIMBAL")
            }
            return allow()
        }
        if (!skill.isMotion()) return allow()
        if (context.epoch != context.requestEpoch) return deny("EPOCH_CHANGED")
        if (context.motionStopLatch) return deny("STOP_LATCHED")
        if (!context.foreground) return deny("BACKGROUND")
        if (!simulated) return deny("PHYSICAL_DISABLED")
        val pose = context.world.body.pose
        // A pose that names a source has to be a live `valid` sample; a source-less model pose is
        // the bounded simulation's own state, which `simulated` already qualifies.
        if (!pose.simulated || (pose.source != null && !pose.valid) ||
            !pose.xM.isFinite() || !pose.yM.isFinite() || !pose.headingRad.isFinite()) {
            return deny("INVALID_SIMULATED_POSE")
        }
        if (skill is Skill.GoTo && (!skill.location.simulated || !skill.location.xM.isFinite() ||
                !skill.location.yM.isFinite())) return deny("INVALID_SIMULATED_TARGET")
        val camera = context.world.perception
        if (camera.cameraRunning || camera.cameraHealthy != null || camera.cameraAvailable != null ||
            camera.lastFrameAtMs != null || camera.error != null) {
            val frameAt = camera.lastFrameAtMs
            if (!camera.cameraRunning || camera.cameraHealthy != true || camera.cameraAvailable == false || camera.error != null || frameAt == null ||
                frameAt < 0 || frameAt > context.nowMs || context.nowMs - frameAt > 2_200) {
                return deny("CAMERA_UNHEALTHY_OR_STALE")
            }
        }
        // Fail-closed: a motion grant needs explicit observations. "Nobody measured" is not the
        // same as "measured clear", so a null observation can never authorise a motion skill.
        val evidence = context.evidence ?: return deny("EVIDENCE_MISSING")
        if (evidence.version < 0 || evidence.observedAtMs < 0 || evidence.observedAtMs > context.nowMs ||
            evidence.expiresAtMs <= context.nowMs || evidence.expiresAtMs <= evidence.observedAtMs) {
            return deny("EVIDENCE_INVALID_OR_STALE")
        }
        if (!evidence.healthy) return deny("EVIDENCE_UNHEALTHY")
        if (evidence.source == EvidenceSource.CAMERA_2D) return deny("CAMERA_2D_NOT_MOTION_AUTHORITY")
        if (evidence.people != SafetyRisk.CLEAR) return deny("PEOPLE_NOT_CLEAR")
        if (evidence.support != SafetyRisk.CLEAR) return deny("SUPPORT_NOT_CLEAR")
        val rearOnly = skill is Skill.BackAway || skill is Skill.Move && skill.distanceM < 0
        val frontOnly = skill is Skill.Move && skill.distanceM > 0
        if (!rearOnly && evidence.front != SafetyRisk.CLEAR) return deny("FRONT_NOT_CLEAR")
        if (!frontOnly && evidence.rear != SafetyRisk.CLEAR) return deny("REAR_NOT_CLEAR")
        if (skill.isNavigation() && skill !is Skill.BackAway && skill !is Skill.RotateTo &&
            evidence.target != SafetyRisk.CLEAR) return deny("TARGET_NOT_CLEAR")
        return allow()
    }

    /** Re-evaluation can revoke a grant, but cannot renew its original lifetime. */
    fun revalidate(permit: Permit, skill: Skill, context: SafetyContext): String? {
        if (permit.skill != skill) return "SKILL_CHANGED"
        if (permit.epoch != context.epoch || permit.epoch != context.requestEpoch) return "EPOCH_CHANGED"
        if (permit.bodySession != context.bodySession) return "BODY_SESSION_CHANGED"
        // A refreshed observation is still the same safety fact. Revoking on a version/timestamp
        // bump would withdraw every ordinary grant on the next frame; only a changed risk picture
        // (or a regression to an older sample) is a real evidence change.
        if (!sameSafetyContent(permit.evidence, context.evidence)) return "EVIDENCE_CHANGED"
        if (context.evidence != null && permit.evidence != null && (context.evidence.version < permit.evidence.version ||
                context.evidence.observedAtMs < permit.evidence.observedAtMs)) return "EVIDENCE_CHANGED"
        if (permit.simulated != (context.world.body.bodyType == BodyType.MOCK)) return "BODY_TYPE_CHANGED"
        if (permit.cameraRequired && !context.world.perception.cameraRunning) return "CAMERA_DISCONNECTED"
        if (permit.evidence?.expiresAtMs?.let { context.nowMs >= it } == true) return "EVIDENCE_INVALID_OR_STALE"
        if (context.nowMs < 0 || context.nowMs >= permit.expiresAtMs) return "PERMIT_EXPIRED"
        return when (val decision = evaluate(skill, context)) {
            is SafetyDecision.Deny -> decision.reason
            is SafetyDecision.Allow -> null
        }
    }

    /**
     * Whether two observations describe the same safety picture.
     *
     * Timestamps and the version are freshness metadata, not content: the caller re-checks freshness
     * against `nowMs` on every evaluation. Source, health and every risk class are the facts the
     * permit was issued for.
     */
    private fun sameSafetyContent(a: MotionEvidence?, b: MotionEvidence?): Boolean = when {
        a == null && b == null -> true
        a == null || b == null -> false
        else -> a.source == b.source && a.healthy == b.healthy && a.front == b.front &&
            a.rear == b.rear && a.people == b.people && a.support == b.support && a.target == b.target
    }
}
