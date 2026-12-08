package dev.mibot.runtime.brain

import android.content.Context
import dev.mibot.core.brain.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.coroutines.EmptyCoroutineContext

fun loadProductBrainContract(context: Context): ProductBrainContract {
    fun asset(name: String) = context.assets.open("brain/$name").use { it.readBytes().toString(Charsets.UTF_8) }
    // canonical v1.2 (2026-11-22): the default runtime contract is the frozen v1.2 triple. v1/v1.1 stay
    // byte-identical in assets for the legacy decoder fixtures; ProductBrainContract certifies either triple.
    // canonical v1.3 (G-Brain Step 2, 2026-11-29) is registered and certified too
    // (MIBOT_PRODUCT_SYSTEM_PROMPT_V13.md / SKILL_SET_FROZEN_V13.json / mibot_canonical_v13.gbnf) but is NOT
    // the default: switching it is a separate decision that must come with a model actually served that
    // prompt and grammar (see docs/leader + the v1.3 frozen-assets sheet).
    return ProductBrainContract(asset("MIBOT_PRODUCT_SYSTEM_PROMPT_V12.md"), asset("SKILL_SET_FROZEN_V12.json"), asset("mibot_canonical_v12.gbnf"))
}

/** Loopback product client. Service deployment/ownership remains an explicit Stage3B operation. */
class LocalBrainProvider(context: Context, private val port: Int = 18311) : BrainProvider {
    companion object {
        // First real cold prefill exceeded 25s; remain bounded below Runtime's 90s task deadline.
        const val REQUEST_TIMEOUT_MS = 60_000L
        /** Product models the owned loopback server may legitimately load (2026-11-23: v2 fix1 exports). */
        val ACCEPTED_MODELS = setOf(
            "Qwen3-1.7B-Q4_K_M.gguf",               // v1 seed model, kept for rollback
            "mibot-qwen3-1.7b-v1-q8_0.gguf",        // v1 q8_0, kept for rollback
            "mibot-qwen3-1.7b-v2-q8_0.gguf",        // v2 fix1 q8_0
            "mibot-qwen3-1.7b-v2-q4_k_m.gguf",      // v2 fix1 q4_k_m
        )
    }
    override val name = "local-llama"
    /** Answers are canonical JSON decoded by [ProductBrainProvider]: the Runtime may use its canonical path. */
    override val speaksCanonical: Boolean = true
    @Volatile override var modelName: String? = null
        private set
    private val baseUrl = "http://127.0.0.1:$port"
    private val contract = loadProductBrainContract(context)
    private val product = ProductBrainProvider(contract, { payload ->
        // A restarted server may have loaded another model; cached UI identity grants no authority.
        probe()
        val request = JSONObject(payload).put("model", modelName).toString()
        wireLog("REQ", request)
        val response = JSONObject(http("/v1/chat/completions", request))
        val raw = response.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        wireLog("RAW", raw)
        raw
    })
    init { require(port in 1024..65535) }
    /**
     * Debug-only wire trace: the exact UTF-8 text handed to the loopback server and its exact answer,
     * chunked below logcat's per-line limit. Never compiled into a release build (BuildConfig.DEBUG false),
     * and observation only — it cannot alter the request or the decision.
     */
    private fun wireLog(label: String, text: String) {
        if (!dev.mibot.runtime.BuildConfig.DEBUG) return
        var start = 0
        while (start < text.length) {
            val end = minOf(start + 3000, text.length)
            android.util.Log.d("MiBotBrainWire", "$label[${start}]${text.substring(start, end)}")
            start = end
        }
    }
    suspend fun probe(): String {
        check(JSONObject(http("/health")).optString("status") == "ok") { "Server is not ready" }
        val id = JSONObject(http("/v1/models")).getJSONArray("data").getJSONObject(0).getString("id")
        val file = id.substringAfterLast('/')
        check(file in ACCEPTED_MODELS) { "Unexpected product model: $file" }
        requireIdleSlot()
        modelName = id
        return id
    }
    /** Operational one-token cache prefill only; never parsed or executed as a decision. */
    suspend fun warmPrefix() {
        probe()
        val payload = JSONObject(product.requestPayload(BrainRequest("", dev.mibot.core.state.WorldState(), emptyList())))
            .put("model", modelName).put("max_tokens", 1)
        val user = payload.getJSONArray("messages").getJSONObject(1)
        // Reuse exact serialized prefix; changing observations are not startup work.
        user.put("content", user.getString("content").substringBefore(",\"observedState\":") + "}")
        http("/v1/chat/completions", payload.toString())
    }
    private suspend fun requireIdleSlot() {
        val slots = org.json.JSONArray(http("/slots"))
        check(slots.length() == 1 && !slots.getJSONObject(0).getBoolean("is_processing")) {
            "Product model busy or cancelling; retry a new request after ready"
        }
    }
    override suspend fun infer(request: BrainRequest): BrainResult = product.infer(request)
    override suspend fun nextDecision(request: BrainRequest): BrainDecision = product.nextDecision(request)
    private suspend fun http(path: String, payload: String? = null): String = suspendCancellableCoroutine { continuation ->
        val connection = URL(baseUrl + path).openConnection() as HttpURLConnection
        connection.connectTimeout = 2500
        connection.readTimeout = if (payload == null) 2500 else REQUEST_TIMEOUT_MS.toInt()
        connection.requestMethod = if (payload == null) "GET" else "POST"
        // Product observations stay on this owned loopback service, even if it returns a redirect.
        connection.instanceFollowRedirects = false
        // Android disconnect may wait for an active socket read. Never block STOP's main thread.
        continuation.invokeOnCancellation {
            Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable { runCatching { connection.disconnect() } })
        }
        Dispatchers.IO.dispatch(EmptyCoroutineContext, Runnable {
            try {
                if (!continuation.isActive) return@Runnable
                if (payload != null) {
                    connection.doOutput = true; connection.setRequestProperty("Content-Type", "application/json")
                    connection.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                }
                check(connection.responseCode in 200..299) { "HTTP ${connection.responseCode}" }
                val response = connection.inputStream.use { stream ->
                    val bytes = java.io.ByteArrayOutputStream()
                    val buffer = ByteArray(4096)
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        check(bytes.size() + count <= 65_536) { "Response exceeds limit" }
                        bytes.write(buffer, 0, count)
                    }
                    bytes.toString("UTF-8")
                }
                if (continuation.isActive) continuation.resume(response)
            } catch (e: Exception) { if (continuation.isActive) continuation.resumeWithException(e) }
            finally { runCatching { connection.disconnect() } }
        })
    }
}
