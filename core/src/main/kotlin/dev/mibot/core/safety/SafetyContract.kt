package dev.mibot.core.safety

import dev.mibot.core.skills.Skill
import dev.mibot.core.skills.isNavigation
import dev.mibot.core.state.WorldState

enum class SafetyRisk { UNKNOWN, CLEAR, BLOCKED }
enum class EvidenceSource { SIMULATED, CAMERA_2D, QUALIFIED_SENSOR }

/** Explicit observations, never an LLM claim. QUALIFIED_SENSOR does not open physical execution in Stage 2A. */
data class MotionEvidence(
    val version: Long, val observedAtMs: Long, val expiresAtMs: Long,
    val source: EvidenceSource, val healthy: Boolean,
    val front: SafetyRisk = SafetyRisk.UNKNOWN, val rear: SafetyRisk = SafetyRisk.UNKNOWN,
    val people: SafetyRisk = SafetyRisk.UNKNOWN, val support: SafetyRisk = SafetyRisk.UNKNOWN,
    val target: SafetyRisk = SafetyRisk.UNKNOWN
)

data class SafetyContext(
    val world: WorldState, val epoch: Long, val requestEpoch: Long, val bodySession: Long,
    val nowMs: Long, val deadlineMs: Long, val foreground: Boolean = true,
    val motionStopLatch: Boolean = false, val evidence: MotionEvidence? = null
)

/** In-process grant, not a serial token. Runtime owns issuance/consumption, and never accepts an external grant. */
data class Permit internal constructor(
    val skill: Skill, val epoch: Long, val bodySession: Long,
    val evidence: MotionEvidence?, val expiresAtMs: Long, val simulated: Boolean,
    val cameraRequired: Boolean = false
)

sealed interface SafetyDecision {
    data class Deny(val reason: String) : SafetyDecision
    data class Allow(val permit: Permit) : SafetyDecision
}

fun Skill.isMotion(): Boolean = this is Skill.Move || this is Skill.Rotate ||
    this is Skill.LookDirection || isNavigation()
