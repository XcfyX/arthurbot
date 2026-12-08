package dev.mibot.runtime

import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.brain.*
import dev.mibot.core.state.*
import dev.mibot.runtime.brain.*
import kotlinx.coroutines.*
import okhttp3.mockwebserver.*
import org.json.JSONObject
import org.junit.*
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

/** Synthetic credentials, disposable emulator and localhost only; never contacts inai or a Mi9. */
class CloudProviderContractTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    @Before fun guard() { Assume.assumeTrue(android.os.Build.HARDWARE in listOf("ranchu", "goldfish")) }
    private val syntheticKey = "synthetic-emulator-only-key"
    private fun body(content: String = """{"mode":"reply","say":"synthetic reply"}""", model: String = CloudModels.DEFAULT): String =
        JSONObject().put("model", model).put("choices", org.json.JSONArray().put(JSONObject().put("finish_reason", "stop")
            .put("message", JSONObject().put("role", "assistant").put("content", content))))
            .put("usage", JSONObject().put("prompt_tokens", 42).put("completion_tokens", 8).put("total_tokens", 50)).toString()
    private fun server(): MockWebServer = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
    private fun provider(server: MockWebServer, model: String = CloudModels.DEFAULT, timeout: Long = 1000) =
        CloudBrainProvider(context, model, { syntheticKey }, "http://127.0.0.1:${server.port}/v1/chat/completions", timeout)
    private fun request() = BrainRequest("本次合成语义请求", WorldState(), listOf("DO_NOT_UPLOAD_MEMORY"))

    @Test fun compatibleChunkedPostStrictCanonicalAndAllowlistedUsage() = runBlocking {
        val s = server()
        try {
            s.enqueue(MockResponse().setChunkedBody(body(), 31))
            val p = provider(s)
            val d = p.nextDecision(request())
            Assert.assertEquals(BrainFeedbackMode.REPLY, d.feedback!!.mode)
            val wire = s.takeRequest(1, TimeUnit.SECONDS)!!
            Assert.assertEquals("POST /v1/chat/completions HTTP/1.1", wire.requestLine)
            Assert.assertEquals("Bearer $syntheticKey", wire.getHeader("Authorization"))
            val text = wire.body.readUtf8(); val payload = JSONObject(text)
            Assert.assertEquals(CloudModels.DEFAULT, payload.getString("model"))
            Assert.assertEquals(setOf("model", "messages", "stream", "max_tokens"), payload.keys().asSequence().toSet())
            Assert.assertFalse(text.contains("DO_NOT_UPLOAD_MEMORY")); Assert.assertFalse(text.contains(syntheticKey))
            Assert.assertEquals(50L, p.status.value.totalTokens)
            Assert.assertEquals(1, p.status.value.calls)
            p.nextDecision(request().copy(step = 1)); Assert.assertEquals(1, s.requestCount)
        } finally { s.shutdown() }
    }
    @Test fun verifiedModelsAreSuggestionsAndAnyWellFormedModelIdIsAccepted() = runBlocking {
        val s = server()
        try {
            for (model in CloudModels.verified) {
                s.enqueue(MockResponse().setBody(body(model = model)))
                Assert.assertTrue(provider(s, model).nextDecision(request()).complete)
                Assert.assertEquals(model, JSONObject(s.takeRequest().body.readUtf8()).getString("model"))
            }
            // VC11: the old whitelist is a suggestion list, not an admission gate. A vendor model the
            // app has never heard of is dispatched as-is; only an empty or control-character id is refused.
            s.enqueue(MockResponse().setBody(body(model = "gpt-6-terra")))
            Assert.assertTrue(provider(s, "gpt-6-terra").nextDecision(request()).complete)
            Assert.assertTrue(runCatching { provider(s, "") }.isFailure)
            Assert.assertTrue(runCatching { provider(s, "bad\u0000model") }.isFailure)
            Assert.assertEquals(5, s.requestCount)
        } finally { s.shutdown() }
    }
    @Test fun authenticationRateLimitServerErrorsAndRedirectNeverRetryOrLeak() = runBlocking {
        val s = server(); val other = server()
        try {
            for (code in listOf(401, 429, 503, 307)) {
                s.enqueue(MockResponse().setResponseCode(code).setHeader("Location", other.url("/leak")).setBody(syntheticKey + " raw provider echo"))
                val p = provider(s)
                val e = runCatching { p.nextDecision(request()) }.exceptionOrNull()
                Assert.assertEquals("HTTP_$code", e?.message)
                Assert.assertEquals(1, p.status.value.calls)
                Assert.assertFalse(p.status.value.toString().contains(syntheticKey))
            }
            Assert.assertEquals(4, s.requestCount); Assert.assertEquals(0, other.requestCount)
        } finally { s.shutdown(); other.shutdown() }
    }
    @Test fun malformedCanonicalModelMismatchAndOversizedResponsesFailClosed() = runBlocking {
        val s = server()
        try {
            for (text in listOf(body("""{"mode":"noop","mode":"reply","say":"duplicate"}"""), body(model = "gpt-6-terra"),
                body("""{"mode":"act","action":{"skill":"pwm","args":{}}}"""), body("```json\n{\"mode\":\"noop\"}\n```"),
                "x".repeat(16_385))) {
                s.enqueue(MockResponse().setChunkedBody(text, 300))
                val p = provider(s)
                Assert.assertTrue(runCatching { p.nextDecision(request()) }.isFailure)
                Assert.assertNotEquals("CANONICAL_RECEIVED", p.status.value.outcome)
                Assert.assertEquals(1, p.status.value.calls)
            }
            Assert.assertEquals(5, s.requestCount)
        } finally { s.shutdown() }
    }
    @Test fun physicalProposalRemainsRejectedThroughExistingCanonicalCapabilityBoundary() = runBlocking {
        val s = server()
        try {
            s.enqueue(MockResponse().setBody(body("""{"mode":"act","action":{"skill":"move_forward","args":{"distance_cm":40}}}""")))
            val world = WorldState().let { it.copy(body = it.body.copy(bodyType = BodyType.USB)) }
            val d = provider(s).nextDecision(request().copy(world = world))
            Assert.assertNull(d.nextAction); Assert.assertEquals(BrainFeedbackMode.REJECTED, d.feedback!!.mode)
        } finally { s.shutdown() }
    }
    @Test fun stopCancellationAndSocketDeadlineHaveNoRetryOrLateReady() = runBlocking {
        val s = server()
        try {
            s.enqueue(MockResponse().setBody(body()).setBodyDelay(2, TimeUnit.SECONDS))
            val p = provider(s, timeout = 1000)
            val job = launch(Dispatchers.Default) { p.nextDecision(request()) }
            Assert.assertNotNull(withContext(Dispatchers.IO) { s.takeRequest(1, TimeUnit.SECONDS) })
            job.cancelAndJoin(); delay(50)
            Assert.assertEquals("CANCELLED", p.status.value.outcome)
            s.enqueue(MockResponse().setBody(body()).setBodyDelay(2, TimeUnit.SECONDS))
            val timeout = provider(s, timeout = 150)
            Assert.assertTrue(runCatching { timeout.nextDecision(request()) }.isFailure)
            Assert.assertEquals("CLOUD_TIMEOUT", timeout.status.value.outcome)
            Assert.assertEquals(2, s.requestCount)
        } finally { s.shutdown() }
    }
    @Test fun endpointAndMissingKeyAreRejectedBeforeNetwork() = runBlocking {
        val s = server()
        try {
            val p = CloudBrainProvider(context, CloudModels.DEFAULT, { null }, "http://127.0.0.1:${s.port}/v1/chat/completions")
            Assert.assertTrue(runCatching { p.nextDecision(request()) }.isFailure)
            Assert.assertEquals(0, s.requestCount); Assert.assertEquals(0, p.status.value.calls)
            // A cloud key is not a LAN credential: https anywhere, cleartext only to loopback.
            Assert.assertNotNull(CloudBrainProvider(context, CloudModels.DEFAULT, { syntheticKey }, "https://other.invalid/v1/chat/completions"))
            Assert.assertTrue(runCatching { CloudBrainProvider(context, CloudModels.DEFAULT, { syntheticKey }, "http://192.168.1.9/v1/chat/completions") }.isFailure)
            Assert.assertTrue(runCatching { CloudBrainProvider(context, CloudModels.DEFAULT, { syntheticKey }, "ftp://other.invalid/v1") }.isFailure)
            Assert.assertTrue(runCatching { CloudBrainProvider(context, CloudModels.DEFAULT, { syntheticKey }, "  ") }.isFailure)
            Assert.assertEquals(0, s.requestCount)
        } finally { s.shutdown() }
    }
    @Test fun providerCanonicalKeyEchoNeverReachesFeedbackOrDiagnostics() = runBlocking {
        val s = server()
        try {
            s.enqueue(MockResponse().setBody(body(JSONObject().put("mode", "reply").put("say", syntheticKey).toString())))
            val p = provider(s)
            Assert.assertEquals("SENSITIVE_RESPONSE", runCatching { p.nextDecision(request()) }.exceptionOrNull()?.message)
            Assert.assertFalse(p.status.value.toString().contains(syntheticKey))
        } finally { s.shutdown() }
    }
    @Test fun keystoreCipherPersistsAcrossInstancesRejectsTamperAndForgetsWithoutPlaintext() {
        val folder = File(context.noBackupFilesDir, "synthetic-key-fixture").apply { mkdirs() }
        val fixtureContext = object : ContextWrapper(context) { override fun getNoBackupFilesDir() = folder }
        try {
            val store = CloudKeyStore(fixtureContext)
            store.save(syntheticKey)
            Assert.assertTrue(store.configured()); Assert.assertEquals(syntheticKey, CloudKeyStore(fixtureContext).read())
            val file = File(folder, "cloud-brain-key.v1")
            Assert.assertFalse(file.readBytes().toString(Charsets.ISO_8859_1).contains(syntheticKey))
            val bytes = file.readBytes(); bytes[bytes.lastIndex] = (bytes.last().toInt() xor 1).toByte(); file.writeBytes(bytes)
            Assert.assertFalse(CloudKeyStore(fixtureContext).configured())
            store.forget(); Assert.assertNull(store.read())
        } finally { File(folder, "cloud-brain-key.v1").delete(); folder.delete() }
    }
}
