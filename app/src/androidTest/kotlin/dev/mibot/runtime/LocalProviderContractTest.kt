package dev.mibot.runtime

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.brain.*
import dev.mibot.core.state.*
import dev.mibot.runtime.brain.loadProductBrainContract
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.launch
import org.junit.*
import org.junit.runner.RunWith

/** Offline: APK assets -> actual product provider -> strict parser, no server needed. */
@RunWith(AndroidJUnit4::class)
class LocalProviderContractTest {
    @Test fun loopbackRedirectNeverReachesAnotherServer() = runBlocking {
        val source = okhttp3.mockwebserver.MockWebServer()
        val destination = okhttp3.mockwebserver.MockWebServer()
        source.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        destination.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        source.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(307).setHeader("Location", destination.url("/must-not-follow")))
        try {
            val provider = dev.mibot.runtime.brain.LocalBrainProvider(InstrumentationRegistry.getInstrumentation().targetContext, source.port)
            val failure = runCatching { provider.probe() }.exceptionOrNull()
            Assert.assertEquals("HTTP 307", failure?.message)
            Assert.assertEquals(1, source.requestCount)
            Assert.assertEquals(0, destination.requestCount)
        } finally { source.shutdown(); destination.shutdown() }
    }
    @Test fun bundledFrozenAssetsFeedCanonicalProvider() = runBlocking {
        val contract = loadProductBrainContract(InstrumentationRegistry.getInstrumentation().targetContext)
        val provider = ProductBrainProvider(contract, { """{"mode":"reply","say":"我已到达厨房"}""" })
        val decision = provider.nextDecision(BrainRequest("问候", WorldState(), emptyList()))
        Assert.assertNull(decision.nextAction)
        Assert.assertEquals(BrainFeedbackMode.REPLY, decision.feedback!!.mode)
        Assert.assertEquals("我已到达厨房", decision.feedback!!.text)
        Assert.assertTrue(decision.complete)
    }
    @Test fun busySlotRejectsBeforeAnyCompletionPost() = runBlocking {
        val server = java.net.ServerSocket(0, 3, java.net.InetAddress.getByName("127.0.0.1"))
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            repeat(3) {
                server.accept().use { socket ->
                    val request = socket.getInputStream().bufferedReader().readLine()
                    requests.add(request)
                    val body = when {
                        request.contains("/health") -> """{"status":"ok"}"""
                        request.contains("/v1/models") -> """{"data":[{"id":"Qwen3-1.7B-Q4_K_M.gguf"}]}"""
                        else -> """[{"is_processing":true}]"""
                    }.toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    socket.getOutputStream().write(body)
                    socket.getOutputStream().flush()
                }
            }
        }
        try {
            val provider = dev.mibot.runtime.brain.LocalBrainProvider(InstrumentationRegistry.getInstrumentation().targetContext, server.localPort)
            val failure = runCatching { provider.nextDecision(BrainRequest("问候", WorldState(), emptyList())) }.exceptionOrNull()
            Assert.assertTrue("Busy must fail closed: $failure", failure?.message?.contains("busy or cancelling") == true)
            Assert.assertFalse(requests.any { it.startsWith("POST") })
            Assert.assertEquals(3, requests.size)
        } finally { server.close(); worker.join(1000) }
    }

    @Test fun stalledHealthProbeFailsPromptlyWithoutCompletionPost() = runBlocking {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val release = java.util.concurrent.CountDownLatch(1)
        var request: String? = null
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            server.accept().use { socket ->
                request = socket.getInputStream().bufferedReader().readLine()
                release.await(10, java.util.concurrent.TimeUnit.SECONDS)
            }
        }
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            val provider = dev.mibot.runtime.brain.LocalBrainProvider(InstrumentationRegistry.getInstrumentation().targetContext, server.localPort)
            val failure = runCatching { provider.probe() }.exceptionOrNull()
            Assert.assertTrue("Stalled health must time out: $failure", failure is java.net.SocketTimeoutException)
            Assert.assertTrue("Health borrowed the long inference deadline", android.os.SystemClock.elapsedRealtime() - started < 5000)
        } finally { release.countDown(); server.close(); worker.join(1000) }
        Assert.assertEquals("GET /health HTTP/1.1", request)
    }

    @Test fun changedModelAfterReadyProbeRejectsBeforeCompletionPost() = runBlocking {
        val server = java.net.ServerSocket(0, 5, java.net.InetAddress.getByName("127.0.0.1"))
        val requests = java.util.Collections.synchronizedList(mutableListOf<String>())
        var modelReads = 0
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            repeat(5) {
                server.accept().use { socket ->
                    val request = socket.getInputStream().bufferedReader().readLine()
                    requests.add(request)
                    val body = when {
                        request.contains("/health") -> """{"status":"ok"}"""
                        request.contains("/v1/models") -> {
                            modelReads++
                            if (modelReads == 1) """{"data":[{"id":"Qwen3-1.7B-Q4_K_M.gguf"}]}"""
                            else """{"data":[{"id":"different-model.gguf"}]}"""
                        }
                        else -> """[{"is_processing":false}]"""
                    }.toByteArray(Charsets.UTF_8)
                    socket.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    socket.getOutputStream().write(body)
                    socket.getOutputStream().flush()
                }
            }
        }
        try {
            val provider = dev.mibot.runtime.brain.LocalBrainProvider(InstrumentationRegistry.getInstrumentation().targetContext, server.localPort)
            provider.probe()
            val failure = runCatching { provider.nextDecision(BrainRequest("问候", WorldState(), emptyList())) }.exceptionOrNull()
            Assert.assertTrue("Changed server model must fail closed: $failure", failure?.message?.contains("Unexpected product model") == true)
            Assert.assertFalse(requests.any { it.startsWith("POST") })
            Assert.assertEquals(5, requests.size)
        } finally { server.close(); worker.join(1000) }
    }

    @Test fun cancellationFromMainReturnsBeforeStalledSocketCloses() = runBlocking {
        val server = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val accepted = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val worker = kotlin.concurrent.thread(isDaemon = true) {
            runCatching { server.accept().use { socket -> socket.getInputStream().bufferedReader().readLine(); accepted.countDown(); release.await(10, java.util.concurrent.TimeUnit.SECONDS) } }
        }
        val provider = dev.mibot.runtime.brain.LocalBrainProvider(InstrumentationRegistry.getInstrumentation().targetContext, server.localPort)
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch { provider.probe() }
        try {
            Assert.assertTrue(accepted.await(3, java.util.concurrent.TimeUnit.SECONDS))
            val started = android.os.SystemClock.elapsedRealtime()
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { job.cancel() }
            job.join()
            Assert.assertTrue("Cancellation blocked Main", android.os.SystemClock.elapsedRealtime() - started < 1000)
        } finally { release.countDown(); server.close(); worker.join(1000) }
    }
}
