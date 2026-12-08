package dev.mibot.runtime.scale

import dev.mibot.core.events.EventJournal
import dev.mibot.core.scale.ScaleNarration
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 用 Mi9 上已经跑着的端侧大模型（llama.cpp，127.0.0.1:18311）把结构化摘要写成播报文本。
 *
 * 和机器人主任务的关系：
 * - 独立的提示词，不用指令解析的 GBNF，也不用 System Prompt v2；
 * - 只有一个推理槽，发请求前先看 `/slots`，主任务在跑就排队等，不打断、不取消；
 * - 等不到空闲或生成超时就退回模板句，绝不阻塞称重流程。
 */
class ScaleNarrator(
    private val journal: EventJournal,
    /** 服务没起来时拉一把（App 里已部署的那条链路）；为空表示只做本地探测。 */
    private val ensureModel: (suspend () -> Boolean)? = null,
) {

    data class Narration(val text: String, val source: String, val detail: String)

    private companion object {
        const val BASE = "http://127.0.0.1:18311"
        const val IDLE_WAIT_MS = 40_000L
        const val START_WAIT_MS = 20_000L
        const val GENERATION_TIMEOUT_MS = 30_000
        /** 只放行任意文本，挡住服务端默认的指令解析 GBNF；播报自己的格式约束在 validate 里。 */
        const val FREE_TEXT_GRAMMAR = "root ::= .*"
    }

    private val mutex = Mutex()
    private val modelState = kotlinx.coroutines.flow.MutableStateFlow("idle")
    val model: kotlinx.coroutines.flow.StateFlow<String> = modelState

    private fun mutableState(value: String) { modelState.value = value }
    @Volatile private var modelId: String? = null

    /** 真实路径：先请模型写，再严格校验；句子数不对重试一次，其余不合格直接退回模板。 */
    suspend fun narrate(facts: ScaleNarration.Facts): Narration = mutex.withLock {
        var reason: String? = null
        for (attempt in 0 until 2) {
            val raw = runCatching { generate(facts) }.getOrElse { error ->
                journal.record("scale", "NarrationUnavailable", error = error.message)
                null
            }
            if (raw.isNullOrBlank()) {
                reason = "模型不可用"
                break
            }
            val clean = ScaleNarration.sanitize(raw)
            val verdict = ScaleNarration.validate(clean, facts.allowed)
            if (verdict.ok) {
                journal.record("scale", "NarrationCheck", state = "PASS", result = clean)
                return@withLock Narration(clean, "model", if (attempt == 0) "MODEL" else "MODEL_RETRY")
            }
            reason = verdict.reason
            journal.record("scale", "NarrationCheck", state = "REJECT", error = verdict.reason, result = clean)
            // 只有“句子数不对”值得再要一次；数字是编的就别再让它编。
            if (verdict.reason?.contains("句子数") != true) break
            journal.record("scale", "NarrationRetry", state = "SENTENCE_COUNT")
        }
        journal.record("scale", "NarrationFallback", state = "TEMPLATE", result = facts.template)
        Narration(facts.template, "template", reason ?: "校验不过")
    }

    /** 校验并落地：模型文本过校验就用它，否则退回模板。注入测试也走这条路径。 */
    fun accept(facts: ScaleNarration.Facts, raw: String, label: String): Narration {
        val clean = ScaleNarration.sanitize(raw)
        val verdict = ScaleNarration.validate(clean, facts.allowed)
        if (verdict.ok) {
            journal.record("scale", "NarrationCheck", state = "PASS", result = clean)
            return Narration(clean, "model", label)
        }
        journal.record("scale", "NarrationCheck", state = "REJECT", error = verdict.reason, result = clean)
        journal.record("scale", "NarrationFallback", state = "TEMPLATE", result = facts.template)
        return Narration(facts.template, "template", verdict.reason ?: "校验不过")
    }

    private suspend fun generate(facts: ScaleNarration.Facts): String? = withContext(Dispatchers.IO) {
        if (!serverUp()) {
            journal.record("scale", "NarrationModelStarting")
            mutableState("starting")
            val started = ensureModel?.invoke() == true && waitForServer(START_WAIT_MS)
            if (!started) {
                journal.record("scale", "NarrationModelUnavailable", state = "START_FAILED")
                mutableState("unavailable")
                return@withContext null
            }
        }
        if (!waitForIdleSlot()) {
            journal.record("scale", "NarrationQueue", state = "BUSY_TIMEOUT")
            return@withContext null
        }
        val model = modelId ?: models().firstOrNull() ?: return@withContext null
        modelId = model
        val payload = JSONObject()
            .put("model", model)
            .put("messages", JSONArray().apply {
                put(JSONObject().put("role", "system").put("content", ScaleNarration.systemPrompt()))
                put(JSONObject().put("role", "user").put("content", facts.prompt))
            })
            .put("temperature", 0.4)
            .put("max_tokens", 220)
            .put("stream", false)
            // 服务是按主任务的 GBNF（mibot_canonical_v12）启动的，不传 grammar 就会把播报
            // 压成 {"mode":"noop"} 那种指令 JSON；空字符串不生效，必须给一个只放行任意文本的语法。
            .put("grammar", FREE_TEXT_GRAMMAR)
        val response = post("/v1/chat/completions", payload.toString()) ?: run {
            // A restarted llama-server may expose a different model id. Do not keep a cached id
            // that the new server will reject forever; the next call re-reads /v1/models.
            modelId = null
            return@withContext null
        }
        val text = runCatching {
            JSONObject(response).getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").getString("content")
        }.getOrNull()
        if (text.isNullOrBlank()) {
            modelId = null
            null
        } else text.trim()
    }

    private fun serverUp(): Boolean {
        val health = get("/health") ?: return false
        return runCatching { JSONObject(health).optString("status") == "ok" }.getOrDefault(false)
    }

    private fun waitForServer(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (serverUp()) return true
            Thread.sleep(500L)
        }
        return false
    }

    private fun waitForIdleSlot(): Boolean {
        val deadline = System.currentTimeMillis() + IDLE_WAIT_MS
        var waited = false
        while (System.currentTimeMillis() < deadline) {
            val slots = runCatching { JSONArray(get("/slots") ?: return false) }.getOrNull()
                ?: return false
            val busy = (0 until slots.length()).any { slots.getJSONObject(it).optBoolean("is_processing", false) }
            if (!busy) {
                if (waited) journal.record("scale", "NarrationQueue", state = "SLOT_FREE")
                return true
            }
            if (!waited) journal.record("scale", "NarrationQueue", state = "WAITING_MAIN_TASK")
            waited = true
            Thread.sleep(700L)
        }
        return false
    }

    private fun models(): List<String> = runCatching {
        val root = JSONObject(get("/v1/models") ?: return emptyList())
        // 标准 OpenAI 兼容是 data[]，这台 llama-server 回的是 models[]，两个都认。
        val data = root.optJSONArray("data") ?: root.optJSONArray("models") ?: return emptyList()
        (0 until data.length()).mapNotNull { i ->
            val item = data.optJSONObject(i) ?: return@mapNotNull null
            item.optString("id").takeIf { it.isNotBlank() }
                ?: item.optString("model").takeIf { it.isNotBlank() }
                ?: item.optString("name").takeIf { it.isNotBlank() }
        }
    }.getOrDefault(emptyList())

    private fun get(path: String): String? = http(path, null)

    private fun post(path: String, body: String): String? = http(path, body)

    private fun http(path: String, body: String?): String? {
        val connection = URL(BASE + path).openConnection() as HttpURLConnection
        connection.connectTimeout = 1_500
        connection.readTimeout = if (body == null) 2_500 else GENERATION_TIMEOUT_MS
        connection.requestMethod = if (body == null) "GET" else "POST"
        connection.instanceFollowRedirects = false
        return try {
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json")
                connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            if (connection.responseCode !in 200..299) return null
            connection.inputStream.use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (error: Exception) {
            null
        } finally {
            runCatching { connection.disconnect() }
        }
    }
}
