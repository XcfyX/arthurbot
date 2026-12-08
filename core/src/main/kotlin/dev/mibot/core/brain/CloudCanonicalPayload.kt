package dev.mibot.core.brain

import com.google.gson.Gson
import dev.mibot.core.perception.perceptionSnapshot

/** Frozen prompt reused unchanged; cloud receives only this bounded context, never local protocol options. */
object CloudCanonicalPayload {
    fun encode(contract: ProductBrainContract, request: BrainRequest, model: String, nowMs: Long = System.nanoTime() / 1_000_000): String {
        // Any OpenAI-compatible model ID is accepted now; only emptiness, length and control
        // characters are refused. The old four-model whitelist is no longer an admission gate.
        require(CloudEndpoint.isValidModel(model) && request.userInput.length <= 240) { "MODEL_OR_INPUT_INVALID" }
        val w = request.world
        val camera = w.perceptionSnapshot(nowMs)
        val context = mapOf(
            "userInput" to request.userInput,
            "capabilityBoundary" to "Canonical v1.2. STOP/report_battery/wait<=60s; move<=100cm/rotate/go_to Mock only. No physical drive, PWM, resume, arm. Unsupported observation skills rejected. Never invent observations/completion. Camera2D is not clearance.",
            "phoneBatteryPercent" to w.phone.batteryPercent,
            "bodyType" to w.body.bodyType.name, "poseSimulated" to w.body.pose.simulated,
            "motionStopLatch" to w.safety.motionStopLatch,
            "cameraValidity" to camera.camera.validity.name,
            "personVisible" to camera.primaryPerson?.let { true })
        return Gson().toJson(mapOf("model" to model, "messages" to listOf(
            mapOf("role" to "system", "content" to contract.prompt),
            mapOf("role" to "user", "content" to Gson().toJson(context))),
            "stream" to false, "max_tokens" to 256)).also { require(it.toByteArray().size <= 24_576) }
    }
}
