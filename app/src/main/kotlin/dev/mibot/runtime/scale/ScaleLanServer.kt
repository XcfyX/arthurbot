package dev.mibot.runtime.scale

import dev.mibot.core.events.EventJournal
import dev.mibot.core.scale.ScaleFeed
import dev.mibot.core.scale.ScaleProfiles
import dev.mibot.runtime.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder

/**
 * 主 App 对外暴露的只读局域网接口，给“体脂秤 App”读数据用。
 *
 * - `GET /scale/ping`：探活，带设备名和版本；
 * - `GET /scale/snapshot?since=YYYY-MM-DD&limit=N`：[ScaleFeed.encode] 出来的完整快照；
 * - UDP 18313 收到 `MIBOT-SCALE-DISCOVER` 就回一条带地址和端口的 JSON，供秤 App 自动发现。
 *
 * 只读、只认 GET、口令不对一律 401。整个过程不发任何指令、不改任何数据。
 */
class ScaleLanServer(
    private val scope: CoroutineScope,
    private val store: ScaleStore,
    private val journal: EventJournal,
    private val port: Int = BuildConfig.AFU_SCALE_LAN_PORT,
    private val discoveryPort: Int = BuildConfig.AFU_SCALE_DISCOVERY_PORT,
    private val token: String = BuildConfig.AFU_SCALE_LAN_TOKEN,
    private val deviceName: String = BuildConfig.AFU_SCALE_LAN_NAME,
) {
    private companion object {
        const val DISCOVERY_PROBE = "MIBOT-SCALE-DISCOVER"
    }

    private var httpJob: Job? = null
    private var discoveryJob: Job? = null
    @Volatile private var server: ServerSocket? = null
    @Volatile private var udp: DatagramSocket? = null

    fun start() {
        if (httpJob != null) return
        if (!ScaleLanPolicy.listenerEnabled(token)) {
            // No baked-in default: an unset token disables the LAN interface instead of opening it.
            journal.record("scale", "LanServerDisabled", state = "NO_TOKEN")
            return
        }
        httpJob = scope.launch(Dispatchers.IO) { serveHttp() }
        discoveryJob = scope.launch(Dispatchers.IO) { serveDiscovery() }
        journal.record("scale", "LanServerStarted", state = "port=$port token=ON")
    }

    fun stop() {
        runCatching { server?.close() }
        runCatching { udp?.close() }
        httpJob?.cancel()
        discoveryJob?.cancel()
        httpJob = null
        discoveryJob = null
    }

    /** 当前所有可用的 IPv4 地址（含 ESP AP 那条），秤 App 自动发现拿到后逐个试。 */
    fun addresses(): List<String> = runCatching {
        java.util.Collections.list(NetworkInterface.getNetworkInterfaces())
            .filter { it.isUp && !it.isLoopback }
            .flatMap { nic -> java.util.Collections.list(nic.inetAddresses) }
            .filterIsInstance<Inet4Address>()
            .filter { !it.isLoopbackAddress }
            .map { it.hostAddress ?: "" }
            .filter { it.isNotBlank() }
            .distinct()
    }.getOrDefault(emptyList())

    private fun serveHttp() {
        val socket = runCatching { ServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(port)) } }
            .getOrElse { error ->
                journal.record("scale", "LanServerFailed", state = "port=$port", error = error.message)
                return
            }
        server = socket
        while (scope.isActive && !socket.isClosed) {
            val client = runCatching { socket.accept() }.getOrNull() ?: continue
            scope.launch(Dispatchers.IO) { handle(client) }
        }
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 4_000
            val request = runCatching {
                val reader = socket.getInputStream().bufferedReader(Charsets.UTF_8)
                val line = reader.readLine() ?: return
                val parts = line.split(' ')
                if (parts.size < 2) return
                val method = parts[0]
                val target = parts[1]
                // 头部读到空行为止；只关心口令头。
                var headerToken: String? = null
                while (true) {
                    val header = reader.readLine() ?: break
                    if (header.isEmpty()) break
                    if (header.startsWith("X-Scale-Token:", ignoreCase = true)) {
                        headerToken = header.substringAfter(':').trim()
                    }
                }
                Triple(method, target, headerToken)
            }.getOrNull() ?: return@use

            val (method, target, headerToken) = request
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "").split('&').filter { it.isNotBlank() }
                .associate { kv -> kv.substringBefore('=') to URLDecoder.decode(kv.substringAfter('=', ""), "UTF-8") }
            val givenToken = query["token"] ?: headerToken
            val body: String
            val status: String
            when {
                method != "GET" -> { status = "405 Method Not Allowed"; body = """{"error":"GET only"}""" }
                !ScaleLanPolicy.requestAuthorized(token, givenToken) -> {
                    status = "401 Unauthorized"
                    body = """{"error":"token"}"""
                }
                path == "/scale/ping" -> {
                    status = "200 OK"
                    body = """{"ok":true,"device":"${escape(deviceName)}","schema":"${ScaleFeed.SCHEMA}","port":$port}"""
                }
                path == "/scale/snapshot" -> {
                    status = "200 OK"
                    body = snapshot(query["since"], query["limit"]?.toIntOrNull())
                }
                else -> { status = "404 Not Found"; body = """{"error":"unknown path"}""" }
            }
            val bytes = body.toByteArray(Charsets.UTF_8)
            val out = BufferedOutputStream(socket.getOutputStream())
            out.write(
                buildString {
                    append("HTTP/1.1 ").append(status).append("\r\n")
                    append("Content-Type: application/json; charset=utf-8\r\n")
                    append("Content-Length: ").append(bytes.size).append("\r\n")
                    append("Cache-Control: no-store\r\n")
                    append("Connection: close\r\n\r\n")
                }.toByteArray(Charsets.UTF_8)
            )
            out.write(bytes)
            out.flush()
        }
    }

    private fun snapshot(sinceDate: String?, limit: Int?): String {
        val bounded = ScaleLanPolicy.snapshotLimit(limit)
        val entries = if (sinceDate.isNullOrBlank()) {
            store.all(bounded)
        } else {
            store.since(sinceDate + "T00:00:00+08:00", bounded)
        }
        val profilesJson = store.kv("profiles") ?: ScaleProfiles.DEFAULT_JSON
        val profiles = ScaleProfiles.parse(profilesJson) ?: ScaleProfiles.default()
        return ScaleFeed.encode(
            profilesJson = profilesJson,
            // 体脂在这里按仓库档案算好交给秤 App，秤 App 只负责展示。
            entries = entries.map { entry ->
                ScaleFeed.Entry(
                    record = entry.record,
                    narrative = entry.narrative,
                    narrationSource = entry.narrationSource,
                    bodyFatPercent = bodyFat(entry, profiles),
                )
            },
        )
    }

    private fun bodyFat(entry: ScaleStore.Entry, profiles: ScaleProfiles.ProfileSet): Double? {
        val member = profiles.byId(entry.record.userId) ?: return null
        val at = runCatching {
            java.time.OffsetDateTime.parse(entry.record.ts).toInstant().toEpochMilli()
        }.getOrNull() ?: return null
        return dev.mibot.core.scale.BodyComposition.estimate(
            weightKg = entry.record.weightKg,
            heightCm = member.heightCm.toDouble(),
            age = ScaleProfiles.ageAt(member.birthYear, at),
            sex = member.sex,
            impedances = listOf(entry.record.imp1, entry.record.imp2),
        )?.bodyFatPercent
    }

    private fun serveDiscovery() {
        val socket = runCatching { DatagramSocket(discoveryPort) }.getOrElse { error ->
            journal.record("scale", "DiscoveryFailed", state = "port=$discoveryPort", error = error.message)
            return
        }
        udp = socket
        val buffer = ByteArray(256)
        while (scope.isActive && !socket.isClosed) {
            val packet = DatagramPacket(buffer, buffer.size)
            val received = runCatching { socket.receive(packet); true }.getOrDefault(false)
            if (!received) {
                if (socket.isClosed) break
                continue
            }
            val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8).trim()
            if (text != DISCOVERY_PROBE) continue
            val reply = buildString {
                append("{\"schema\":\"mibot-scale-discover/v1\",\"device\":\"").append(escape(deviceName))
                append("\",\"port\":").append(port)
                append(",\"token_required\":").append(if (token.isBlank()) "false" else "true")
                append(",\"addrs\":[")
                append(addresses().joinToString(",") { "\"" + escape(it) + "\"" })
                append("]}")
            }.toByteArray(Charsets.UTF_8)
            runCatching {
                socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
            }
        }
    }

    private fun escape(value: String): String = value
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
}
