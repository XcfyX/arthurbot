package dev.mibot.core.link

import kotlin.math.abs

/** One transport's live condition, as observed by the transport layer itself. */
data class LinkObservation(
    val link: LinkId,
    val connected: Boolean = false,
    val authenticated: Boolean = false,
    /** Round-trip time of the most recent acknowledged control frame; null means never measured. */
    val rttMs: Long? = null,
    /** Consecutive control-ack timeouts since the last success. */
    val ackTimeouts: Int = 0,
    /** Recent failures inside the scoring horizon (session loss, socket error, GATT error). */
    val recentFailures: Int = 0,
    /** Timestamp of the last accepted telemetry frame, or null when none arrived. */
    val telemetryAtMs: Long? = null,
)

enum class LinkState { ELIGIBLE, DEGRADED, UNAVAILABLE }

data class LinkScore(val link: LinkId, val score: Int, val state: LinkState, val reasons: List<String>)

data class LinkDecision(
    val selected: LinkId?,
    val scores: List<LinkScore>,
    val switched: Boolean,
    /** True when the operator preference could not be honoured and the other link was used. */
    val fallback: Boolean,
    val reason: String,
)

/**
 * Chooses which transport carries the **motion control channel**.
 *
 * The manager never owns motion, sessions or safety: it only ranks two transports and answers
 * "which one should send the next control frame". Both transports keep running regardless of the
 * decision, so state, telemetry and diagnostics continue on the non-selected link — that is the
 * whole point of a parallel dual link rather than a mutually exclusive failover.
 *
 * Hysteresis: an incumbent that is still eligible is kept until a challenger beats it by
 * [minScoreGain] and has held that lead for [hysteresisMs], so a momentarily better RTT cannot
 * flap the control channel.
 */
class DualLinkManager(
    private val freshMs: Long = 2_000,
    private val rttBudgetMs: Long = 250,
    private val hysteresisMs: Long = 1_500,
    private val minScoreGain: Int = 15,
) {
    private var current: LinkId? = null
    private var pending: LinkId? = null
    private var pendingSinceMs: Long = 0

    fun score(observation: LinkObservation, nowMs: Long): LinkScore {
        val reasons = mutableListOf<String>()
        if (!observation.connected) return LinkScore(observation.link, 0, LinkState.UNAVAILABLE, listOf("未连接"))
        if (!observation.authenticated) return LinkScore(observation.link, 0, LinkState.UNAVAILABLE, listOf("未认证"))

        var score = 50
        var degraded = false

        val telemetryAt = observation.telemetryAtMs
        if (telemetryAt == null) {
            degraded = true; score -= 30; reasons += "无遥测"
        } else {
            val age = nowMs - telemetryAt
            if (age > freshMs) { degraded = true; score -= 30; reasons += "遥测过期 ${age}ms" }
            else if (age > freshMs / 2) { score -= 10; reasons += "遥测偏旧 ${age}ms" }
            else score += 10
        }

        val rtt = observation.rttMs
        when {
            rtt == null -> { score -= 5; reasons += "RTT 未测" }
            rtt <= rttBudgetMs -> score += 15
            rtt <= rttBudgetMs * 2 -> { score += 5; reasons += "RTT 偏高 ${rtt}ms" }
            else -> { degraded = true; score -= 20; reasons += "RTT 超预算 ${rtt}ms" }
        }

        if (observation.ackTimeouts > 0) {
            val penalty = (observation.ackTimeouts.coerceAtMost(3)) * 8
            score -= penalty
            reasons += "ACK 超时 ×${observation.ackTimeouts}"
            if (observation.ackTimeouts >= 3) degraded = true
        }
        if (observation.recentFailures > 0) {
            score -= (observation.recentFailures.coerceAtMost(3)) * 10
            reasons += "近期故障 ×${observation.recentFailures}"
        }
        if (reasons.isEmpty()) reasons += "健康"
        return LinkScore(observation.link, score.coerceAtLeast(0), if (degraded) LinkState.DEGRADED else LinkState.ELIGIBLE, reasons)
    }

    fun decide(observations: List<LinkObservation>, preference: LinkPreference, nowMs: Long): LinkDecision {
        val scores = observations.map { score(it, nowMs) }
        val eligible = scores.filter { it.state == LinkState.ELIGIBLE }
        if (eligible.isEmpty()) {
            resetPending()
            // Read the incumbent before clearing it: with `current = null` first, `switched` could
            // never report the first frame of a whole-link outage (Q8, found in the Round 6 audit).
            val previous = current
            current = null
            val degraded = scores.any { it.state == LinkState.DEGRADED }
            return LinkDecision(null, scores, switched = previous != null, fallback = false,
                reason = if (degraded) "两条链路均降级，禁止运动" else "无可用链路")
        }

        val best = eligible.maxByOrNull { it.score }!!
        val preferred = when (preference) {
            LinkPreference.AUTO -> null
            LinkPreference.PREFER_BLE -> LinkId.BLE
            LinkPreference.PREFER_WIFI -> LinkId.WIFI
        }

        // A manual preference is a preference, not a lock: requirement 6 (the healthy link takes
        // over when the current one fails) applies here too, and the decision reports the fallback.
        val target: LinkId
        var fallback = false
        if (preferred != null) {
            val chosen = eligible.firstOrNull { it.link == preferred }
            if (chosen != null) target = chosen.link
            else { target = best.link; fallback = true }
        } else {
            val incumbent = eligible.firstOrNull { it.link == current }
            target = if (incumbent != null && incumbent.score + minScoreGain >= best.score) incumbent.link else best.link
        }

        if (current == null) {
            resetPending()
            current = target
            return LinkDecision(target, scores, switched = true, fallback = fallback,
                reason = (if (fallback) "首选链路不可用，" else "") + "初始选择 $target")
        }

        if (target == current) {
            resetPending()
            return LinkDecision(current, scores, switched = false, fallback = fallback, reason = "保持 $current")
        }

        // An explicit operator preference is a command, not a flapping signal, so it takes effect at
        // once. Hysteresis exists to damp automatic re-ranking and therefore only applies to AUTO.
        if (preference != LinkPreference.AUTO) {
            val previous = current
            resetPending()
            current = target
            return LinkDecision(target, scores, switched = true, fallback = fallback,
                reason = "按操作员选择从 $previous 切换到 $target")
        }

        // Q8: an incumbent that has fallen out of `eligible` (DEGRADED or UNAVAILABLE) must not be kept
        // for the hysteresis window. Hysteresis damps re-ranking between two *usable* links; holding a
        // dead incumbent for hysteresisMs is exactly the 1.5 s the operator feels as "stopped early".
        if (eligible.none { it.link == current }) {
            val previous = current
            resetPending()
            current = target
            return LinkDecision(target, scores, switched = true, fallback = fallback,
                reason = "原链路 $previous 已失效，立即切换 $target")
        }

        // Challenger must hold its lead for the hysteresis window before the channel moves.
        if (pending != target) { pending = target; pendingSinceMs = nowMs }
        if (nowMs - pendingSinceMs < hysteresisMs) {
            return LinkDecision(current, scores, switched = false, fallback = fallback,
                reason = "候选 $target 观察中 ${nowMs - pendingSinceMs}ms")
        }
        val previous = current
        current = target
        resetPending()
        return LinkDecision(target, scores, switched = true, fallback = fallback,
            reason = "由 $previous 切换到 $target")
    }

    /** Diagnostics for the console; does not change the decision. */
    fun snapshot(): Map<String, Any?> = mapOf("current" to current?.name, "pending" to pending?.name)

    private fun resetPending() { pending = null; pendingSinceMs = 0 }
}

/**
 * Rejects telemetry that must not overwrite newer state.
 *
 * Both transports deliver the same ESP telemetry, so a frame is only accepted when it advances the
 * sample identity inside the current boot. Equal timestamps are treated as duplicates regardless of
 * arrival order, and a stale frame from the slower link can never replace a newer one.
 */
class TelemetryDeduper {
    private var boot: Long = Long.MIN_VALUE
    private var lastSampleAtMs: Long = Long.MIN_VALUE
    private var lastFrom: LinkId? = null
    var accepted: Long = 0; private set
    var rejectedDuplicate: Long = 0; private set
    var rejectedStale: Long = 0; private set

    sealed class Verdict {
        object Accept : Verdict()
        object Duplicate : Verdict()
        data class Stale(val behindByMs: Long) : Verdict()
    }

    fun offer(bootValue: Long, sampleAtMs: Long, from: LinkId): Verdict {
        if (bootValue != boot) {
            // A new boot retires every earlier sample identity.
            boot = bootValue; lastSampleAtMs = sampleAtMs; lastFrom = from; accepted++
            return Verdict.Accept
        }
        if (sampleAtMs > lastSampleAtMs) {
            lastSampleAtMs = sampleAtMs; lastFrom = from; accepted++
            return Verdict.Accept
        }
        if (sampleAtMs == lastSampleAtMs) { rejectedDuplicate++; return Verdict.Duplicate }
        rejectedStale++
        return Verdict.Stale(lastSampleAtMs - sampleAtMs)
    }

    fun reset() { boot = Long.MIN_VALUE; lastSampleAtMs = Long.MIN_VALUE; lastFrom = null }

    fun snapshot(): Map<String, Any?> = mapOf(
        "accepted" to accepted, "duplicate" to rejectedDuplicate, "stale" to rejectedStale,
        "lastSampleAtMs" to (if (lastSampleAtMs == Long.MIN_VALUE) null else lastSampleAtMs),
        "lastFrom" to lastFrom?.name,
    )
}
