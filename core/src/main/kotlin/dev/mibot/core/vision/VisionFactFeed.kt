package dev.mibot.core.vision

import dev.mibot.core.events.EventJournal

/**
 * Publishes [VisionFacts] into the existing [EventJournal] so the console/diagnostics path can consume
 * them without polling WorldState.
 *
 * The journal is a bounded diagnostics ring (512 entries here), and the camera runs at 2-4 Hz, so
 * "publish every frame" would evict the whole history in about two minutes — including the transition
 * into `unknown`, which is the part that matters. It therefore records only:
 *
 * - a known/unknown transition (camera stop, staleness, recovery, permission loss),
 * - a change in the observed label multiset,
 * - a heartbeat every [heartbeatMs] while the answer stays the same, so "still seeing this" stays visible.
 *
 * This is a sink, not a second source of truth: it never caches facts, never re-emits last-known objects
 * during a gap, and never turns an [VisionFacts.unknownReason] into a guess.
 */
class VisionFactFeed(private val journal: EventJournal, private val heartbeatMs: Long = 5_000,
    private val module: String = "vision") {
    init {
        require(module.isNotBlank() && module.length <= 40)
        require(heartbeatMs in 500..60_000)
    }
    private var lastKnown: Boolean? = null
    private var lastSignature: String? = null
    private var lastSource: VisionSource? = null
    private var lastPublishedAtMs: Long? = null

    /** Returns true when something was recorded. Cheap and silent when nothing changed. */
    fun publish(facts: VisionFacts): Boolean {
        val known = facts.known
        val signature = facts.facts?.groupingBy { it.label }?.eachCount()
            ?.entries?.sortedBy { it.key }?.joinToString(",") { "${it.key}=${it.value}" } ?: "unknown:${facts.unknownReason}"
        val transition = known != lastKnown || facts.source != lastSource || signature != lastSignature
        val heartbeat = lastPublishedAtMs?.let { facts.evaluatedAtMs - it >= heartbeatMs } ?: true
        if (!transition && !heartbeat) return false
        lastKnown = known
        lastSignature = signature
        lastSource = facts.source
        lastPublishedAtMs = facts.evaluatedAtMs
        val payload = facts.facts.orEmpty()
            .joinToString(";") { "${it.label}@%.2f".format(it.confidence) }
        val frameAge = facts.frameTimestampMs?.let { facts.evaluatedAtMs - it }
        journal.record(module, if (known) "VisionFacts" else "VisionUnknown",
            state = "source=${facts.source} frame=${facts.frameId ?: "null"} frameAgeMs=${frameAge ?: "null"} " +
                "count=${facts.facts?.size ?: "null"} reason=${facts.unknownReason ?: "null"} " +
                "labels=[${if (known) payload else "null"}]",
            result = facts.provider, error = facts.unknownReason?.name)
        return true
    }

    /** Forget the previous answer, e.g. when a camera session restarts and the first frame must be reported. */
    fun reset() { lastKnown = null; lastSignature = null; lastSource = null; lastPublishedAtMs = null }
}
