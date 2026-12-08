package dev.mibot.core.vision.cloudvlm

import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The contract that matters for the cloud VLM is the bounded one: a per-call timeout, retries that
 * stop, a 429 that respects `Retry-After`, and an offline path that queues instead of spinning.
 * Each test therefore asserts an explicit bound rather than "it eventually worked".
 */
class VlmClientTest {

    private class RecordingDelay : VlmDelay {
        val waits = ArrayList<Long>()
        override suspend fun waitMs(ms: Long) { waits.add(ms) }
    }

    private class FakeTransport(
        private val responses: List<() -> VlmHttpResponse>,
        private val throwOfflineOn: Set<Int> = emptySet(),
    ) : VlmTransport {
        var calls = 0
        val requests = ArrayList<VlmHttpRequest>()
        override suspend fun post(request: VlmHttpRequest): VlmHttpResponse {
            requests += request
            val index = calls
            calls++
            if (index in throwOfflineOn) throw VlmTransportException(offline = true, "离线")
            val producer = responses[minOf(index, responses.lastIndex)]
            return producer()
        }
    }

    private val okBody = """{"model":"cloud-vlm","choices":[{"message":{"content":"一把白色椅子"}}]}"""

    private fun ok() = { VlmHttpResponse(200, okBody) }

    private val image = VlmImage(ByteArray(64) { 1 }, widthPx = 320, heightPx = 240)
    private val request = VlmRequest(image, "描述画面中的物体", "corr-1")

    private fun client(transport: VlmTransport, retry: VlmRetryPolicy = VlmRetryPolicy(),
        delay: VlmDelay = RecordingDelay()) = VlmHttpClient(
        CloudVlmConfig("https://vlm.example.com", "cloud-vlm", "test-key"),
        transport, retry, delay,
    )

    // ---- happy path and body shape ----------------------------------------------------------

    @Test fun `success parses the first choice text`() = runTest {
        val outcome = client(FakeTransport(listOf(ok()))).describe(request)
        assertTrue(outcome is VlmOutcome.Success)
        assertEquals("一把白色椅子", outcome.description.description)
        assertEquals(1, outcome.attempts)
    }

    @Test fun `request body is an image_url data url with the correlation header`() {
        val transport = FakeTransport(listOf(ok()))
        val built = VlmHttpClient(CloudVlmConfig("https://vlm.example.com", "cloud-vlm", "k"),
            transport).buildRequest(request)
        assertEquals("https://vlm.example.com/v1/chat/completions", built.url)
        assertEquals("corr-1", built.headers["X-Correlation-Id"])
        assertEquals("Bearer k", built.headers["Authorization"])
        assertTrue(built.bodyJson.contains("\"image_url\""))
        assertTrue(built.bodyJson.contains("data:image/jpeg;base64,"))
        assertTrue(built.bodyJson.contains("\"model\":\"cloud-vlm\""))
    }

    @Test fun `api key is never printed by toString`() {
        val config = CloudVlmConfig("https://vlm.example.com", "cloud-vlm", "super-secret")
        assertFalse(config.toString().contains("super-secret"))
        assertTrue(config.toString().contains("hasApiKey=true"))
    }

    @Test fun `api key is refused over public cleartext http`() = runTest {
        val transport = FakeTransport(listOf(ok()))
        val insecure = VlmHttpClient(CloudVlmConfig("http://vlm.example.com", "cloud-vlm", "test-key"),
            transport)
        val outcome = insecure.describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.INSECURE_ENDPOINT, outcome.code)
        assertEquals(0, transport.calls)
    }

    @Test fun `loopback cleartext is still usable for a local model without leaking in toString`() {
        val transport = FakeTransport(listOf(ok()))
        val local = VlmHttpClient(CloudVlmConfig("http://127.0.0.1:8080", "cloud-vlm", "local-key"), transport)
        val built = local.buildRequest(request)
        assertEquals("Bearer local-key", built.headers["Authorization"])
        assertFalse(built.toString().contains("local-key"))
    }

    @Test fun `text-part responses are concatenated`() {
        val body = """{"choices":[{"message":{"content":[{"type":"text","text":"甲"},{"type":"text","text":"乙"}]}}]}"""
        assertEquals("甲乙", parseChatCompletions(body)?.description)
    }

    @Test fun `malformed body is a bad response, not a crash`() = runTest {
        val outcome = client(FakeTransport(listOf({ VlmHttpResponse(200, "not json") }))).describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.BAD_RESPONSE, outcome.code)
        assertEquals(1, outcome.attempts)
    }

    @Test fun `description length is one shared 4000-character contract`() {
        assertEquals(4_000, MAX_VLM_DESCRIPTION_CHARS)
        assertNotNull(VlmDescription("x".repeat(MAX_VLM_DESCRIPTION_CHARS), "cloud-vlm"))
        assertFailsWith<IllegalArgumentException> {
            VlmDescription("x".repeat(MAX_VLM_DESCRIPTION_CHARS + 1), "cloud-vlm")
        }
        val atLimit = "x".repeat(MAX_VLM_DESCRIPTION_CHARS)
        val overLimit = "x".repeat(MAX_VLM_DESCRIPTION_CHARS + 1)
        assertNotNull(parseChatCompletions("""{"choices":[{"message":{"content":"$atLimit"}}]}"""))
        assertNull(parseChatCompletions("""{"choices":[{"message":{"content":"$overLimit"}}]}"""))
    }

    @Test fun `empty description is refused`() {
        assertNull(parseChatCompletions("""{"choices":[{"message":{"content":"   "}}]}"""))
        assertNull(parseChatCompletions("""{"choices":[]}"""))
    }

    @Test fun `unconfigured endpoint fails without any transport call`() = runTest {
        val transport = FakeTransport(listOf(ok()))
        val noKey = VlmHttpClient(CloudVlmConfig("https://x.example.com", "m", null), transport)
        val outcome = noKey.describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.NOT_CONFIGURED, outcome.code)
        assertEquals(0, transport.calls)
    }

    // ---- timeouts ---------------------------------------------------------------------------

    @Test fun `a hung transport times out and does not retry forever`() = runTest {
        val transport = VlmTransport { _ ->
            // Never answers: the client's own withTimeout must cut this.
            kotlinx.coroutines.awaitCancellation()
        }
        val delay = RecordingDelay()
        val outcome = VlmHttpClient(
            CloudVlmConfig("https://vlm.example.com", "m", "k"), transport,
            VlmRetryPolicy(maxAttempts = 2), delay,
        ).describe(request.copy(timeoutMs = 500))
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.TOO_MANY_ATTEMPTS, outcome.code)
        assertEquals(2, outcome.attempts)
        assertEquals(listOf(500L), delay.waits, "one backoff between exactly two attempts")
    }

    @Test fun `a describe call is bounded by one total deadline across retries`() = runTest {
        val transport = VlmTransport { _ -> kotlinx.coroutines.awaitCancellation() }
        val outcome = VlmHttpClient(
            CloudVlmConfig("https://vlm.example.com", "m", "k"), transport,
            VlmRetryPolicy(maxAttempts = 5, maxTotalMs = 1_000), RecordingDelay(),
        ).describe(request.copy(timeoutMs = 3_000))
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.TIMEOUT, outcome.code)
        assertTrue(outcome.attempts >= 1)
        assertTrue(outcome.detail.contains("total budget"), "actual: ${outcome.detail}")
    }

    // ---- rate limiting ----------------------------------------------------------------------

    @Test fun `429 with retry-after is retried after that delay`() = runTest {
        val transport = FakeTransport(listOf(
            { VlmHttpResponse(429, "", mapOf("Retry-After" to "2")) },
            ok(),
        ))
        val delay = RecordingDelay()
        val outcome = client(transport, delay = delay).describe(request)
        assertTrue(outcome is VlmOutcome.Success)
        assertEquals(2, outcome.attempts)
        assertEquals(listOf(2_000L), delay.waits, "Retry-After seconds must be honoured, not backoff")
    }

    @Test fun `429 asking for a very long pause stops inside the call`() = runTest {
        val transport = FakeTransport(listOf({ VlmHttpResponse(429, "", mapOf("Retry-After" to "120")) }))
        val outcome = client(transport).describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.RATE_LIMITED, outcome.code)
        assertEquals(1, outcome.attempts, "a 120 s pause is not spent inside one call")
        assertEquals(120_000L, outcome.retryAfterMs)
    }

    @Test fun `client backoff is exponential and capped`() = runTest {
        val transport = FakeTransport(listOf({ VlmHttpResponse(503, "") }))
        val delay = RecordingDelay()
        val outcome = client(transport,
            VlmRetryPolicy(maxAttempts = 3, baseBackoffMs = 400, maxBackoffMs = 600), delay)
            .describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.TOO_MANY_ATTEMPTS, outcome.code)
        assertEquals(listOf(400L, 600L), delay.waits)
    }

    // ---- non-retryable ----------------------------------------------------------------------

    @Test fun `400 is not retried`() = runTest {
        val transport = FakeTransport(listOf({ VlmHttpResponse(400, "") }))
        val delay = RecordingDelay()
        val outcome = client(transport, delay = delay).describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.HTTP_ERROR, outcome.code)
        assertEquals(1, transport.calls)
        assertTrue(delay.waits.isEmpty())
    }

    @Test fun `offline is not retried inside the client`() = runTest {
        val transport = FakeTransport(listOf(ok()), throwOfflineOn = setOf(0))
        val delay = RecordingDelay()
        val outcome = client(transport, delay = delay).describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.OFFLINE, outcome.code)
        assertEquals(1, transport.calls, "offline belongs to the queue, not the retry loop")
    }

    @Test fun `oversized response body is refused`() = runTest {
        val huge = "x".repeat(100_000)
        val transport = FakeTransport(listOf({ VlmHttpResponse(200, huge) }))
        val small = VlmHttpClient(
            CloudVlmConfig("https://vlm.example.com", "m", "k", maxResponseBytes = 1_024), transport)
        val outcome = small.describe(request)
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.BAD_RESPONSE, outcome.code)
    }

    // ---- mock client ------------------------------------------------------------------------

    @Test fun `mock client answers without any network`() = runTest {
        val mock = MockVlmClient(description = "Mock 场景描述", delayScheduler = RecordingDelay())
        val outcome = mock.describe(request)
        assertTrue(outcome is VlmOutcome.Success)
        assertEquals("Mock 场景描述", outcome.description.description)
        assertEquals("mock-vlm", outcome.description.model)
    }

    @Test fun `mock results are labelled mock and parsed real results are labelled real`() = runTest {
        val mockOutcome = MockVlmClient().describe(request)
        assertTrue(mockOutcome is VlmOutcome.Success)
        assertEquals(VlmProvenance.MOCK, mockOutcome.description.provenance)
        val parsed = assertNotNull(parseChatCompletions(okBody))
        assertEquals(VlmProvenance.REAL, parsed.provenance)
    }

    @Test fun `mock client can be told to fail for offline UI paths`() = runTest {
        val failure = VlmOutcome.Failure(VlmFailureCode.OFFLINE, "无网", 1)
        val outcome = MockVlmClient(alwaysFail = failure).describe(request)
        assertEquals(failure, outcome)
    }

    // ---- image budget -----------------------------------------------------------------------

    @Test fun `an image inside the budget is uploaded as is`() {
        val image = VlmImage(ByteArray(1_000), 640, 480)
        val prepared = VlmImagePreparer().prepare(image)
        assertTrue(prepared is PreparedImage.Ready)
        assertFalse(prepared.compressed)
    }

    @Test fun `an oversize image is compressed before upload`() {
        val image = VlmImage(ByteArray(900_000), 1920, 1080)
        val compressor = ImageCompressor { source, budget ->
            VlmImage(ByteArray(120_000), 640, 360)
        }
        val prepared = VlmImagePreparer(compressor = compressor).prepare(image)
        assertTrue(prepared is PreparedImage.Ready)
        assertTrue(prepared.compressed)
        assertEquals(640, prepared.image.widthPx)
        assertTrue(prepared.image.byteCount <= VlmImageBudget().maxBytes)
    }

    @Test fun `without a compressor an oversize image is refused, never uploaded`() {
        val prepared = VlmImagePreparer().prepare(VlmImage(ByteArray(500_000), 1920, 1080))
        assertTrue(prepared is PreparedImage.Rejected)
        assertEquals(VlmFailureCode.IMAGE_TOO_LARGE, prepared.code)
    }

    @Test fun `a compressor returning null or failing is COMPRESSION_FAILED`() {
        val image = VlmImage(ByteArray(500_000), 1920, 1080)
        val nullCompiler = ImageCompressor { _, _ -> null }
        val throwing = ImageCompressor { _, _ -> throw IllegalStateException("oom") }
        assertEquals(VlmFailureCode.COMPRESSION_FAILED,
            (VlmImagePreparer(compressor = nullCompiler).prepare(image) as PreparedImage.Rejected).code)
        assertEquals(VlmFailureCode.COMPRESSION_FAILED,
            (VlmImagePreparer(compressor = throwing).prepare(image) as PreparedImage.Rejected).code)
    }

    @Test fun `a compressed image still too large is refused`() {
        val image = VlmImage(ByteArray(900_000), 1920, 1080)
        val lazy = ImageCompressor { _, _ -> VlmImage(ByteArray(400_000), 1920, 1080) }
        val prepared = VlmImagePreparer(compressor = lazy).prepare(image)
        assertTrue(prepared is PreparedImage.Rejected)
        assertEquals(VlmFailureCode.IMAGE_TOO_LARGE, prepared.code)
    }

    @Test fun `the client refuses an oversize image before calling transport`() = runTest {
        val transport = FakeTransport(listOf(ok()))
        val outcome = VlmHttpClient(CloudVlmConfig("https://vlm.example.com", "m", "k"), transport)
            .describe(VlmRequest(VlmImage(ByteArray(500_000), 1920, 1080), "描述", "c-1"))
        assertTrue(outcome is VlmOutcome.Failure)
        assertEquals(VlmFailureCode.IMAGE_TOO_LARGE, outcome.code)
        assertEquals(0, transport.calls, "no upload may happen without compression")
        assertEquals(0, outcome.attempts)
    }

    @Test fun `the client uploads the compressed image, not the original`() = runTest {
        val compressed = VlmImage(ByteArray(200) { 7 }, 640, 360)
        val transport = FakeTransport(listOf(ok()))
        val client = VlmHttpClient(
            CloudVlmConfig("https://vlm.example.com", "m", "k"), transport,
            preparer = VlmImagePreparer(compressor = ImageCompressor { _, _ -> compressed }),
        )
        val outcome = client.describe(VlmRequest(VlmImage(ByteArray(900_000), 1920, 1080), "描述", "c-1"))
        assertTrue(outcome is VlmOutcome.Success)
        val body = transport.requests.single().bodyJson
        assertTrue(body.contains("data:image/jpeg;base64," + base64Encode(compressed.bytes)),
            "the upload must carry the compressed bytes")
        assertFalse(body.contains(base64Encode(ByteArray(5) { 3 })))
    }

    @Test fun `pixel budget is enforced even under the byte cap`() {
        val budget = VlmImageBudget(maxWidthPx = 2_048, maxHeightPx = 2_048, maxPixels = 100_000)
        assertFalse(budget.fits(500, 500, 1_000), "250k pixels exceeds a 100k pixel cap")
    }

    // ---- offline queue ----------------------------------------------------------------------

    @Test fun `offline queue keeps the request and replays on recovery`() = runTest {
        val queue = OfflineVlmQueue()
        assertNull(queue.enqueue(image, "描述", "c-1", nowMs = 0))
        assertEquals(1, queue.size)
        val mock = MockVlmClient(description = "重放结果")
        val report = queue.drain(mock, nowMs = 1_000)
        assertEquals(1, report.attempted)
        assertEquals(listOf("c-1"), report.succeeded.map { it.first })
        assertEquals(0, queue.size)
    }

    @Test fun `queue expiry discards a request instead of describing a stale scene`() = runTest {
        val queue = OfflineVlmQueue(maxAgeMs = 5_000)
        queue.enqueue(image, "描述", "old", nowMs = 0)
        val report = queue.drain(MockVlmClient(), nowMs = 6_000)
        assertEquals(0, report.attempted)
        assertTrue(report.dropped.any { it.first == "old" && it.second == VlmQueueDropReason.TOO_OLD })
        assertEquals(0, queue.size)
    }

    @Test fun `queue is bounded and drops the oldest entry`() = runTest {
        val queue = OfflineVlmQueue(maxEntries = 2)
        queue.enqueue(image, "一", "c-1", nowMs = 0)
        queue.enqueue(image, "二", "c-2", nowMs = 1)
        queue.enqueue(image, "三", "c-3", nowMs = 2)
        assertEquals(2, queue.size)
        val report = queue.drain(MockVlmClient(), nowMs = 10)
        assertEquals(2, report.succeeded.size)
        assertTrue(report.succeeded.none { it.first == "c-1" }, "the oldest entry was dropped")
        assertEquals(1, queue.dropCounts()[VlmQueueDropReason.QUEUE_FULL])
    }

    @Test fun `byte budget also bounds the queue`() = runTest {
        val queue = OfflineVlmQueue(maxEntries = 10, maxBytes = 65_536)
        val big = VlmImage(ByteArray(40_000), 640, 360)
        queue.enqueue(big, "一", "c-1", nowMs = 0)
        queue.enqueue(big, "二", "c-2", nowMs = 1)
        queue.enqueue(big, "三", "c-3", nowMs = 2)
        assertTrue(queue.size <= 1)
        assertTrue(queue.storedBytes <= 65_536)
    }

    @Test fun `a permanently failing upload is dropped after the attempt budget`() = runTest {
        val queue = OfflineVlmQueue(maxAttemptsPerFrame = 2)
        queue.enqueue(image, "描述", "c-1", nowMs = 0)
        val alwaysBad = MockVlmClient(alwaysFail = VlmOutcome.Failure(VlmFailureCode.SERVER_ERROR, "500", 1))
        queue.drain(alwaysBad, nowMs = 10)
        assertEquals(1, queue.size)
        val second = queue.drain(alwaysBad, nowMs = 20)
        assertTrue(second.dropped.any { it.second == VlmQueueDropReason.TOO_MANY_ATTEMPTS })
        assertEquals(0, queue.size, "no infinite retries")
    }

    @Test fun `an unretryable failure drops immediately`() = runTest {
        val queue = OfflineVlmQueue()
        queue.enqueue(image, "描述", "c-1", nowMs = 0)
        val notConfigured = MockVlmClient(alwaysFail =
            VlmOutcome.Failure(VlmFailureCode.NOT_CONFIGURED, "未配置", 0))
        val report = queue.drain(notConfigured, nowMs = 10)
        assertTrue(report.dropped.any { it.first == "c-1" && it.second == VlmQueueDropReason.NOT_RETRYABLE })
        assertEquals(0, queue.size)
    }

    @Test fun `an oversize image cannot even be queued`() = runTest {
        val queue = OfflineVlmQueue()
        val reason = queue.enqueue(VlmImage(ByteArray(500_000), 1920, 1080), "描述", "c-1", nowMs = 0)
        assertEquals(VlmQueueDropReason.OVERSIZE, reason)
        assertEquals(0, queue.size)
    }

    @Test fun `an item too large for the queue is refused without clearing existing entries`() = runTest {
        val queue = OfflineVlmQueue(maxEntries = 10, maxBytes = 65_536)
        assertNull(queue.enqueue(image, "保留", "keep", nowMs = 0))
        // Fits the image budget (262,144 b) but cannot fit this queue's byte cap. It must not be
        // appended, evict everything (including itself), and return success.
        val tooBigForQueue = VlmImage(ByteArray(70_000), 640, 360)
        assertEquals(VlmQueueDropReason.QUEUE_FULL,
            queue.enqueue(tooBigForQueue, "新图", "new", nowMs = 1))
        assertEquals(1, queue.size, "the existing request must survive a refused new one")
        assertEquals(image.byteCount, queue.storedBytes)
        val report = queue.drain(MockVlmClient(), nowMs = 10)
        assertEquals(listOf("keep"), report.succeeded.map { it.first })
        assertTrue(report.succeeded.none { it.first == "new" })
        assertEquals(1, queue.dropCounts()[VlmQueueDropReason.QUEUE_FULL])
    }

    @Test fun `queue drain does not sleep or poll`() = runTest {
        val queue = OfflineVlmQueue()
        queue.enqueue(image, "描述", "c-1", nowMs = 0)
        val delayed = MockVlmClient(delayScheduler = RecordingDelay(), delayMs = 0)
        val report = queue.drain(delayed, nowMs = 5)
        assertEquals(1, report.attempted)
        yield()
    }
}
