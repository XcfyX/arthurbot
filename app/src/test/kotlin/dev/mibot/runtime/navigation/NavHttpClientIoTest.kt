package dev.mibot.runtime.navigation

import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import okio.BufferedSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 真机崩溃回归：9bcbc552 进地图页 1 秒后 `NetworkOnMainThreadException`，
 * 根因是「发请求在 IO、读响应体回到调用线程」。这里用一个先回头、再延迟送 body 的假 ESP 证明：
 * `fetchOdomPose` / `fetchLidarScan` / `fetchLidarMap` 的请求与 body 读取都不在调用线程上，
 * 调用线程在整轮轮询期间仍然可以继续调度协程。
 */
class NavHttpClientIoTest {

    @Test
    fun `lidar polling never reads the response body on the calling thread`() = runBlocking {
        val server = SlowHttpServer(
            delayMs = 200L,
            routes = mapOf(
                "/api/odom" to
                    """{"ok":true,"result":"ODOMETRY","valid":true,"xMm":1000,"yMm":-500,"headingDeg":90}""",
                "/api/lidar" to """{"ok":true,"points":[[2,1200],[6,0]]}""",
                // 40×40 / 100 mm：解析路径与真机 80×80 相同，只是响应体小一点。
                "/api/lidar/map" to
                    """{"ok":true,"v":"LIDAR-MAP/1","boot":9,"rev":3,"width":40,"height":40,""" +
                    """"resolutionMm":100,"frameRotationDeg":0,"mount":{"forwardMm":-30,""" +
                    """"leftMm":-10,"yawDeg":0.0,"directionSign":1},"cells":"${"1".repeat(1600)}"}""",
            ),
        )
        server.start()
        try {
            // 在 body 的 source() 上记录线程：OkHttp 的 string()/bytes() 正是从这里开始读，
            // 所以它记下的就是「真正读响应体的那个线程」，与计时无关、可重复。
            val readThreads = Collections.synchronizedList(mutableListOf<String>())
            val okHttp = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    val response = chain.proceed(chain.request())
                    val body = response.body ?: return@addInterceptor response
                    val recording = object : ResponseBody() {
                        override fun contentType() = body.contentType()
                        override fun contentLength() = body.contentLength()
                        override fun source(): BufferedSource {
                            readThreads += Thread.currentThread().name
                            return body.source()
                        }
                    }
                    response.newBuilder().body(recording).build()
                }
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .callTimeout(10, TimeUnit.SECONDS)
                .build()
            val client = NavHttpClient({ "http://127.0.0.1:${server.port}" }, { null }, okHttp)

            // 事件循环上的 ticker：调用线程若被网络读占住，它就不会前进。
            val ticks = AtomicInteger()
            val ticker = launch {
                while (isActive) {
                    ticks.incrementAndGet()
                    delay(5)
                }
            }
            val pose = client.fetchOdomPose()
            val scan = client.fetchLidarScan()
            val map = client.fetchLidarMap(null)
            ticker.cancel()

            assertNotNull(pose)
            assertEquals(90.0, pose!!.headingDeg, 1e-9)
            assertNotNull(scan)
            assertEquals(2, scan!!.points.size)
            assertTrue(map is LidarMapResult.Frame)
            assertEquals(3L, (map as LidarMapResult.Frame).map.rev)
            assertNotNull(map.map.mount)

            val caller = Thread.currentThread().name
            // ResponseBody 读取与 close 各取一次 source()，所以按「至少三次」判定，不去数精确次数。
            assertTrue("没有读到响应体：$readThreads", readThreads.size >= 3)
            assertTrue(
                "响应体仍在调用线程（$caller）上读取：$readThreads",
                readThreads.none { it == caller },
            )
            assertTrue("调用线程没有被释放去跑协程：ticks=${ticks.get()}", ticks.get() >= 5)
        } finally {
            server.close()
        }
    }

    /**
     * ESP 会关掉空闲的连接，而本类关掉了 OkHttp 的自动重试（避免 POST 被重复投递）。
     * 如果客户端池化连接，每轮第一个只读请求就会撞上死连接变成 null——真机上表现为地图页
     * 「无位姿」时有时无。这里用一个支持 keep-alive 的假 ESP 钉住配置：默认客户端两次请求
     * 必须各建各的连接（accept 计数 2），而不是复用一条（计数 1）。
     */
    @Test
    fun `default client reuses one connection for back-to-back reads`() = runBlocking {
        val server = KeepAliveHttpServer(
            routes = mapOf(
                "/api/odom" to
                    """{"ok":true,"result":"ODOMETRY","valid":true,"xMm":1000,"yMm":-500,"headingDeg":90}""",
            ),
        )
        server.start()
        try {
            // 不注入 okHttp：测的就是生产用的那套客户端配置。
            val client = NavHttpClient({ "http://127.0.0.1:${server.port}" }, { null })
            val first = client.fetchOdomPose()
            val second = client.fetchOdomPose()

            assertNotNull("第一次位姿读取失败", first)
            assertNotNull("第二次位姿读取失败", second)
            assertEquals(90.0, second!!.headingDeg, 1e-9)
            // 裁定 #547 Q5 要求复用连接：ESP 只有 7 个 lwIP socket，每请求新建连接会把槽位
            // 打满。此前的断言恰好相反（=2，不池化），那是为了解决"池里拿到死连接"而付的
            // 代价；现在改由 textReply 对 GET 重试一次来兜底，POST 仍不重试。
            assertEquals(
                "池化后两次读取应复用同一条连接，实际 accept=${server.accepts.get()}",
                1,
                server.accepts.get(),
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun `fetch without base url fails immediately and never touches the network`() = runBlocking {

        val threads = Collections.synchronizedList(mutableListOf<String>())
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain -> threads += Thread.currentThread().name; chain.proceed(chain.request()) }
            .build()
        val client = NavHttpClient({ "" }, { null }, okHttp)
        assertNull(client.fetchOdomPose())
        assertNull(client.fetchLidarScan())
        val map = client.fetchLidarMap(4L)
        assertTrue(map is LidarMapResult.Failed)
        assertEquals(NavFailureCodes.NOT_CONFIGURED, (map as LidarMapResult.Failed).code)
        assertTrue(threads.isEmpty())
    }

    /**
     * A public cleartext base URL must not get the request at all. Previously the code only skipped
     * the Authorization header and still sent the POST/PUT body; this pin fails if any interceptor
     * sees the request.
     */
    @Test
    fun `untrusted cleartext endpoint refuses before sending any request`() = runBlocking {
        val sent = AtomicInteger()
        val okHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                sent.incrementAndGet()
                throw IOException("network disabled in this test")
            }
            .build()
        val client = NavHttpClient({ "http://example.com:18311" }, { "admin-token" }, okHttp)

        val upload = client.uploadMap(ByteArray(4))
        assertTrue(upload is NavOutcome.Failed)
        val uploadCode = (upload as NavOutcome.Failed).code

        val plan = client.plan(1.0, 2.0)
        assertTrue(plan is NavOutcome.Failed)
        val planCode = (plan as NavOutcome.Failed).code

        assertEquals("nothing may reach the network", 0, sent.get())
        assertEquals(NavFailureCodes.INSECURE_ENDPOINT, uploadCode)
        assertEquals(NavFailureCodes.INSECURE_ENDPOINT, planCode)
    }
    /**
     * 极简假 ESP：先回状态行与头，再等 [delayMs] 才写 body 并关连接。
     * 于是「读 header」很快、「读 body」必阻塞，正是我们要判定的那一步。
     */
    private class SlowHttpServer(private val delayMs: Long, private val routes: Map<String, String>) : Closeable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private var worker: Thread? = null
        @Volatile private var closed = false

        val port: Int get() = server.localPort

        fun start() {
            worker = thread(isDaemon = true, name = "slow-http") {
                while (!closed) {
                    val socket = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    socket.use {
                        try {
                            it.soTimeout = 5_000
                            val input = it.getInputStream()
                            val requestLine = buildString {
                                var prev = -1
                                while (true) {
                                    val b = input.read()
                                    if (b < 0) break
                                    append(b.toChar())
                                    if (prev == '\r'.code && b == '\n'.code &&
                                        endsWith("\r\n\r\n")
                                    ) break
                                    prev = b
                                }
                            }
                            val path = requestLine.substringAfter(' ').substringBefore(' ').substringBefore('?')
                            val body = routes[path]
                            val out = it.getOutputStream()
                            if (body == null) {
                                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                                out.flush()
                            } else {
                                val bytes = body.toByteArray()
                                out.write(
                                    ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                        "Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray(),
                                )
                                out.flush()
                                Thread.sleep(delayMs)
                                out.write(bytes)
                                out.flush()
                            }
                        } catch (_: Exception) {
                            // 客户端提前断开（断言失败时常见）不掩盖原始断言信息。
                        }
                    }
                }
            }
        }

        override fun close() {
            closed = true
            try {
                server.close()
            } catch (_: Exception) {
            }
            worker?.join(1_000)
        }
    }

    /**
     * 支持 HTTP/1.1 keep-alive 的假 ESP：一条连接上可以连续收多个请求，只有客户端主动断开
     * （或服务端关闭）才结束。用来观察「客户端到底复不复用连接」。
     */
    private class KeepAliveHttpServer(private val routes: Map<String, String>) : Closeable {
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        private var worker: Thread? = null
        @Volatile private var closed = false

        val accepts = AtomicInteger()
        val port: Int get() = server.localPort

        fun start() {
            worker = thread(isDaemon = true, name = "keep-alive-http") {
                while (!closed) {
                    val socket = try {
                        server.accept()
                    } catch (_: Exception) {
                        break
                    }
                    accepts.incrementAndGet()
                    thread(isDaemon = true, name = "keep-alive-conn") { serve(socket) }
                }
            }
        }

        private fun serve(socket: java.net.Socket) {
            socket.use {
                try {
                    it.soTimeout = 5_000
                    val input = it.getInputStream()
                    val out = it.getOutputStream()
                    while (!closed) {
                        val requestLine = readHeaderBlock(input) ?: return
                        val path = requestLine.substringAfter(' ').substringBefore(' ').substringBefore('?')
                        val body = routes[path]
                        if (body == null) {
                            out.write(
                                "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n".toByteArray(),
                            )
                        } else {
                            val bytes = body.toByteArray()
                            out.write(
                                ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                                    "Content-Length: ${bytes.size}\r\n\r\n").toByteArray(),
                            )
                            out.write(bytes)
                        }
                        out.flush()
                    }
                } catch (_: Exception) {
                    // 客户端断开属于正常收尾。
                }
            }
        }

        /** 读到 `\r\n\r\n` 为止，返回请求行（首行）；连接被关闭返回 null。 */
        private fun readHeaderBlock(input: java.io.InputStream): String? {
            val text = StringBuilder()
            var prev = -1
            while (true) {
                val b = input.read()
                if (b < 0) return null
                text.append(b.toChar())
                if (prev == '\r'.code && b == '\n'.code && text.endsWith("\r\n\r\n")) break
                prev = b
                if (text.length > 64 * 1024) return null
            }
            return text.lineSequence().firstOrNull()
        }

        override fun close() {
            closed = true
            try {
                server.close()
            } catch (_: Exception) {
            }
            worker?.join(1_000)
        }
    }
}
