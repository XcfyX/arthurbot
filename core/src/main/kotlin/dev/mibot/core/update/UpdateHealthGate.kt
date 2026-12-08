package dev.mibot.core.update

/**
 * Safety reading of `dev.mibot.runtime.update-health`.
 *
 * Every value is nullable because a ContentResolver Bundle omits keys it cannot provide. A missing
 * field is unknown. It must never be folded into the safe-looking default of `false` (taskActive) or
 * `true` (gates/lease) that the old fail-open checks used.
 */
data class UpdateHealthReading(
    val version: Long? = null,
    val runtimePresent: Boolean? = null,
    val activityReady: Boolean? = null,
    val physicalGateClosed: Boolean? = null,
    val stopConfirmed: Boolean? = null,
    val leaseRevoked: Boolean? = null,
    val taskActive: Boolean? = null,
    val dataSchema: Int? = null,
    val ageMs: Long? = null,
)

/**
 * One fail-closed gate for forward installs and last-good rollbacks, plus the post-install health
 * verdict. The updater calls the same functions from both root operations, so a recovery install
 * cannot skip prepare/STOP, physical gate, lease release or idle-task checks.
 */
object UpdateHealthGate {
    /** Same bound as the runtime's `activityReady` heartbeat: a stale reading is not a stop confirmation. */
    const val MAX_AGE_MS = 2000L

    /** The four install gates in the documented order. Returns the first blocking reason, or null. */
    fun installGate(health: UpdateHealthReading): String? = when {
        health.ageMs == null || health.ageMs !in 0..MAX_AGE_MS -> "HEALTH_STALE"
        health.stopConfirmed == null -> "STOP_STATE_UNKNOWN"
        !health.stopConfirmed -> "STOP_NOT_CONFIRMED"
        health.physicalGateClosed == null -> "PHYSICAL_GATE_UNKNOWN"
        !health.physicalGateClosed -> "PHYSICAL_GATE_OPEN"
        health.leaseRevoked == null -> "LEASE_STATE_UNKNOWN"
        !health.leaseRevoked -> "MOTION_LEASE_HELD"
        health.taskActive == null -> "TASK_STATE_UNKNOWN"
        health.taskActive -> "ACTIVE_TASK_PAUSED"
        else -> null
    }

    /** Three consecutive healthy readings require open gates plus the expected version and rendered UI. */
    fun healthy(expectedVersion: Long, health: UpdateHealthReading): String? {
        installGate(health)?.let { return it }
        if (health.version == null) return "HEALTH_VERSION_UNKNOWN"
        if (health.version != expectedVersion) return "HEALTH_VERSION_MISMATCH"
        if (health.runtimePresent == null) return "RUNTIME_STATE_UNKNOWN"
        if (!health.runtimePresent) return "RUNTIME_ABSENT"
        if (health.activityReady == null) return "UI_STATE_UNKNOWN"
        if (!health.activityReady) return "UI_NOT_READY"
        return null
    }

    /** The data schema is required for both operations; equality is only known for a forward manifest. */
    fun dataSchemaGate(dataSchema: Int?, expected: Int?): String? = when {
        dataSchema == null || dataSchema !in 1..100 -> "DATA_SCHEMA_UNKNOWN"
        expected != null && dataSchema != expected -> "DATA_SCHEMA_MISMATCH"
        else -> null
    }
}
