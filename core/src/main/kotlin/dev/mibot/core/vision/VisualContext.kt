package dev.mibot.core.vision

import com.google.gson.JsonObject
import dev.mibot.core.state.Direction
import kotlin.math.abs

/**
 * The visual context handed to the language model, and the honest way to phrase it.
 *
 * The single rule this file enforces: **the model is told what was seen and when, and is never told
 * that anything is safe.** Concretely:
 *  - Every entry carries its observation age. A model that reads "chair, 4.2s old" can reason about
 *    whether it still trusts it; a model that reads just "chair" cannot.
 *  - When nothing was observed, the model is told exactly that — not given an empty object list that
 *    it may interpret as "the room is empty".
 *  - Directional and distance wording is constrained to what the underlying data supports. A 2D box
 *    yields "画面左侧", never "左边 1.2 米".
 */

/**
 * Compact, self-describing visual context for one model turn.
 *
 * @param sceneSummary one-line summary; always disclaims certainty.
 * @param objects object entries with direction and confidence.
 * @param people person entries with image-space motion trend.
 * @param ageMs age of the underlying observation, or null when nothing was ever observed.
 * @param observed true only when a real frame was analysed for this turn.
 * @param freshness FRESH / STALE / NEVER_OBSERVED — the model must see this word.
 * @param cameraHealth degraded-camera explanation, when applicable.
 */
data class VisualContext(
    val sceneSummary: String,
    val objects: List<VisualContextEntry>,
    val people: List<VisualContextEntry>,
    val ageMs: Long?,
    val observed: Boolean,
    val freshness: FactFreshness,
    val cameraHealth: String?,
    val trackerId: String?,
) {
    /** Serialise into the `observedState.visual` object. Deterministic key order for prefix caching. */
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("observed", observed)
        addProperty("freshness", freshness.name)
        addProperty("observationAgeMs", ageMs)
        addProperty("sceneSummary", sceneSummary)
        addProperty("trackerId", trackerId)
        addProperty("cameraHealth", cameraHealth)
        add("objects", com.google.gson.JsonArray().apply {
            objects.take(MAX_ENTRIES).forEach { add(it.toJson()) }
        })
        add("people", com.google.gson.JsonArray().apply {
            people.take(MAX_ENTRIES).forEach { add(it.toJson()) }
        })
    }

    companion object { const val MAX_ENTRIES = 8 }
}

/** One object as the model sees it. No metric distance is present because none is established. */
data class VisualContextEntry(
    val className: String,
    val confidence: Double,
    val direction: Direction,
    val touchesGroundPlane: Boolean,
    val approachTrend: Double?,
    val trendWindowMs: Long?,
) {
    fun toJson(): JsonObject = JsonObject().apply {
        addProperty("class", className)
        addProperty("confidence", (confidence * 100).toInt())
        addProperty("direction", direction.name.lowercase())
        addProperty("onGroundPlane", touchesGroundPlane)
        // Wording matters: this is an image-space trend, not a speed and not a time-to-collision.
        if (approachTrend != null && abs(approachTrend) >= APPROACH_EPSILON) {
            addProperty("imageSpaceTrend", if (approachTrend > 0) "appears_larger" else "appears_smaller")
            addProperty("trendWindowMs", trendWindowMs)
            addProperty("trendIsMetric", false)
        }
    }

    companion object { const val APPROACH_EPSILON = 0.05 }
}

/**
 * Build the model-facing context from facts. Pure and total: every input state maps to an honest
 * description, including "I have never looked".
 */
fun visualContextFor(facts: VisualSceneFacts, nowMs: Long): VisualContext {
    val freshness = facts.freshness(nowMs)
    val age = facts.observedAtMs?.let { (nowMs - it).coerceAtLeast(0) }
    if (freshness != FactFreshness.FRESH) {
        val summary = when (freshness) {
            FactFreshness.NEVER_OBSERVED -> "本轮没有可用的视觉观察：相机尚未提供画面。无法回答关于环境的问题；未知就是未知。"
            else -> "本轮没有可用的视觉观察：最近一次画面已过期（${age ?: 0}ms 前）。过期画面不能用来描述当前环境；未知就是未知。"
        }
        return VisualContext(summary, emptyList(), emptyList(), age, false, freshness,
            facts.camera.health.name.lowercase(), null)
    }
    val motionByClass = facts.motion.groupBy { it.className.lowercase() }
    fun entry(fact: ObjectFact): VisualContextEntry {
        val trend = motionByClass[fact.className.lowercase()]?.maxByOrNull { abs(it.relativeApproach ?: 0.0) }
        return VisualContextEntry(fact.className, fact.confidence, fact.direction, fact.touchesGroundPlane,
            trend?.relativeApproach, trend?.elapsedMs)
    }
    val people = facts.personFacts.map(::entry)
    val others = facts.detectedObjects.filterNot { it.className.equals("person", ignoreCase = true) }.map(::entry)
    return VisualContext(
        sceneSummary = facts.sceneSummary,
        objects = others,
        people = people,
        ageMs = age,
        observed = true,
        freshness = freshness,
        cameraHealth = null,
        trackerId = facts.trackerId,
    )
}

/** A context for the case where perception is not wired in at all. */
fun noVisualContext(reason: String): VisualContext = VisualContext(
    sceneSummary = "本轮没有可用的视觉观察：$reason。未知就是未知；没有观察不能推断前方安全。",
    objects = emptyList(), people = emptyList(), ageMs = null, observed = false,
    freshness = FactFreshness.NEVER_OBSERVED, cameraHealth = null, trackerId = null)
