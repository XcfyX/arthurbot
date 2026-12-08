package dev.mibot.runtime.remote

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import dev.mibot.core.security.PairingSas
import dev.mibot.core.security.HttpBearerPolicy
import dev.mibot.host.protocol.HostProtocol
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.math.BigInteger
import java.security.AlgorithmParameters
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.spec.ECParameterSpec
import java.security.spec.ECPoint
import java.security.spec.ECPublicKeySpec
import java.security.interfaces.ECPublicKey
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pairing requests and Host probes carry `Authorization: Bearer <hostToken>`, so this client must
 * not follow redirects: a redirect chain would replay the bearer token to another origin. This is
 * the same policy as the other in-app clients (CloudBrainProvider, EspWifiClient, NavHttpClient).
 */
internal fun lanPairingHttpClient(): OkHttpClient = OkHttpClient.Builder()
    .connectTimeout(3, TimeUnit.SECONDS).readTimeout(8, TimeUnit.SECONDS)
    .followRedirects(false).followSslRedirects(false)
    .build()

/**
 * Uses the existing HostServer PairingV2 request → robot approval → sealed credentials handshake.
 * The camera token never enters a query string; the host token is distinct from the camera token.
 */
internal class AndroidLanPairing(
    private val context: Context, private val scope: CoroutineScope,
    private val client: OkHttpClient = lanPairingHttpClient(),
) {
    private val prefs = context.getSharedPreferences("mibot-remote-video", Context.MODE_PRIVATE)
    private val nsd = context.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val random = SecureRandom()
    private var listener: NsdManager.DiscoveryListener? = null
    private var pairJob: Job? = null
    private var nextRecoveryAtMs = 0L
    /** Written by the IO pairing job and completed by the UI thread; visibility is required. */
    @Volatile private var pendingConfirmation: CompletableDeferred<Boolean>? = null
    private val mutableHosts = MutableStateFlow<List<String>>(emptyList())
    val hosts = mutableHosts.asStateFlow()
    private val mutablePairing = MutableStateFlow("未绑定")
    val pairing = mutablePairing.asStateFlow()
    private val mutablePairingCode = MutableStateFlow<String?>(null)
    /** Six-digit code the operator compares with the phone before the token is persisted. */
    val pairingCode = mutablePairingCode.asStateFlow()
    private val mutableInternetCredential = MutableStateFlow("尚未领取互联网授权")
    val internetCredential = mutableInternetCredential.asStateFlow()

    fun savedHost(): String =
        RemoteHostAddress.normalize(prefs.getString("lanHost", "").orEmpty()) ?: ""
    fun cameraToken(): String = prefs.getString("cameraToken", "").orEmpty()
    fun hostToken(): String = prefs.getString("hostToken", "").orEmpty()
    fun remoteEndpoint(): String = prefs.getString("remoteEndpoint", "").orEmpty()
    fun deviceId(): String = prefs.getString("deviceId", "").orEmpty()
    fun viewerCertificate(): String = prefs.getString("viewerCertificate", "").orEmpty()
    fun hasInternetCredential(): Boolean =
        remoteEndpoint().startsWith("wss://") && deviceId().isNotBlank() && viewerCertificate().isNotBlank()

    /** Called only after the operator types the same code shown on the phone's approval dialog. */
    fun confirmPairingCode(entered: String): Boolean {
        val pending = pendingConfirmation ?: return false
        val expected = mutablePairingCode.value ?: return false
        if (!PairingConfirmation.accepted(expected, entered.trim())) {
            mutablePairing.value = "配对码不一致，未保存授权；请核对小米 9 屏幕上的数字"
            return false
        }
        pendingConfirmation = null
        mutablePairingCode.value = null
        pending.complete(true)
        return true
    }

    /**
     * Manual Host address is needed on Tailscale: its L3 tunnel does not forward mDNS.
     * Reuse the existing pairing only after the new address accepts its Host token.
     * A failed probe never overwrites the working host or existing credentials.
     */
    fun connectByAddress(input: String, identity: AndroidViewerIdentity) {
        val host = RemoteHostAddress.normalize(input) ?: run {
            mutablePairing.value = "地址格式错误：请输入 100.x.x.x:18312 或 http://主机:18312"
            return
        }
        if (pairJob?.isActive == true) return
        if (hostToken().isBlank() || cameraToken().isBlank()) {
            pair(host, identity)
            return
        }
        pairJob = scope.launch(Dispatchers.IO) {
            mutablePairing.value = "正在验证已保存的配对授权"
            runCatching {
                val health = get("$host/api/v1/health")
                require(health.first == 200 &&
                    JSONObject(health.second).optString("protocol") == HostProtocol.NAME) {
                    "目标不是可访问的 MiBot Host 服务"
                }
                val request = Request.Builder().url("$host/api/v1/telemetry")
                    .header("Authorization", "Bearer ${hostToken()}").get().build()
                val code = client.newCall(request).execute().use { it.code }
                require(code == 200) {
                    if (code == 401 || code == 403) "原配对授权不适用于此地址，请重新配对"
                    else "验证配对授权失败（HTTP $code）"
                }
                rememberHost(host)
            }.onSuccess {
                mutablePairing.value = "已连接 · 复用已有配对授权（局域网 / Tailscale）"
            }.onFailure {
                mutablePairing.value = "连接失败：" + (it.message?.take(100) ?: it.javaClass.simpleName)
            }
        }
    }

    private fun rememberHost(host: String) {
        val previous = prefs.getStringSet("knownHostAddresses", emptySet()).orEmpty()
        // `previous + host` is a Set, and Set has no takeLast; keep the newest eight as a list first.
        val known = (previous + host).toList().takeLast(8).toSet()
        prefs.edit().putString("lanHost", host).putStringSet("knownHostAddresses", known).apply()
    }

    /** Only switch IP after a saved control token validates the candidate Host. */
    suspend fun recoverPairedHost(): Boolean {
        if (hostToken().isBlank() || cameraToken().isBlank() || pairJob?.isActive == true) return false
        val now = android.os.SystemClock.elapsedRealtime()
        if (now < nextRecoveryAtMs) return false
        nextRecoveryAtMs = now + 20_000L
        val candidates = (hosts.value + prefs.getStringSet("knownHostAddresses", emptySet()).orEmpty() +
            "http://mibot9.local:18312").mapNotNull(RemoteHostAddress::normalize).distinct()
        for (host in candidates) {
            if (host == savedHost()) continue
            val valid = runCatching {
                val health = get("$host/api/v1/health")
                if (health.first != 200 || JSONObject(health.second).optString("protocol") != HostProtocol.NAME)
                    return@runCatching false
                val request = Request.Builder().url("$host/api/v1/telemetry")
                    .header("Authorization", "Bearer ${hostToken()}").get().build()
                client.newCall(request).apply { timeout().timeout(3, TimeUnit.SECONDS) }
                    .execute().use { it.code == 200 }
            }.getOrDefault(false)
            if (valid) {
                rememberHost(host)
                mutablePairing.value = "已自动找回已配对的 Mi9 Host"
                return true
            }
        }
        return false
    }

    fun discover() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) { mutablePairing.value = if (savedHost().isBlank()) "正在寻找 MiBot 9" else mutablePairing.value }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { mutablePairing.value = "发现不可用 ($errorCode)"; stop() }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            override fun onDiscoveryStopped(serviceType: String) = Unit
            override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit
            override fun onServiceFound(info: NsdServiceInfo) {
                if (info.serviceType != SERVICE_TYPE) return
                nsd.resolveService(info, object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) = Unit
                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        val ip = serviceInfo.host?.hostAddress ?: return
                        val host = if (ip.contains(':')) "[$ip]" else ip
                        val candidate = "http://$host:${serviceInfo.port}"
                        mutableHosts.value = (mutableHosts.value + candidate).distinct().takeLast(8)
                    }
                })
            }
        }
        listener = l
        runCatching { nsd.discoverServices(SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, l) }
            .onFailure { listener = null; mutablePairing.value = "设备发现启动失败" }
    }
    fun stop() {
        val l = listener ?: return
        listener = null
        runCatching { nsd.stopServiceDiscovery(l) }
    }

    fun pair(rawHost: String, identity: AndroidViewerIdentity) {
        if (pairJob?.isActive == true) return
        val host = RemoteHostAddress.normalize(rawHost) ?: run {
            mutablePairing.value = "请输入有效的 MiBot Host 地址"
            return
        }
        pairJob = scope.launch(Dispatchers.IO) {
            try {
                mutablePairing.value = "等待小米 9 确认"
                val ids = List(2) { ByteArray(16).also(random::nextBytes).toHex() }
                val clientId = ids[0]; val requestId = ids[1]
                val keys = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
                val localKey = byteArrayOf(4) + fixed32((keys.public as ECPublicKey).w.affineX) + fixed32((keys.public as ECPublicKey).w.affineY)
                val localText = encode(localKey)
                val request = JSONObject().put("version", 2).put("clientId", clientId)
                    .put("requestId", requestId).put("label", "MiBot Android 遥控")
                    .put("publicKey", localText)
                val response = post("$host/api/v1/pair/request", request)
                require(response.first == 202) { "配对请求失败 (${response.first})" }
                var approved: JSONObject? = null
                // Poll for the whole Host TTL, not a fixed 55 × 1.5 s (~83 s) window.
                repeat(PairingPollPolicy.maxAttempts()) {
                    if (!isActive || approved != null) return@repeat
                    delay(PairingPollPolicy.INTERVAL_MS)
                    val status = get("$host/api/v1/pair/status?clientId=$clientId&requestId=$requestId")
                    val body = JSONObject(status.second)
                    when (body.optString("state")) {
                        "approved" -> approved = body
                        "denied" -> error("小米 9 已拒绝绑定")
                        "expired" -> error("绑定已过期")
                    }
                }
                val accepted = requireNotNull(approved) { "绑定请求超时" }
                val serverText = accepted.getString("serverPublicKey")
                val serverPub = decode(serverText)
                require(serverPub.size == 65 && serverPub[0] == 4.toByte())
                val params = AlgorithmParameters.getInstance("EC").run {
                    init(ECGenParameterSpec("secp256r1")); getParameterSpec(ECParameterSpec::class.java)
                }
                val public = KeyFactory.getInstance("EC").generatePublic(
                    ECPublicKeySpec(ECPoint(BigInteger(1, serverPub.copyOfRange(1,33)),
                        BigInteger(1, serverPub.copyOfRange(33,65))), params))
                val secret = KeyAgreement.getInstance("ECDH").run { init(keys.private); doPhase(public, true); generateSecret() }
                val salt = MessageDigest.getInstance("SHA-256").digest(localKey + serverPub)
                val derived = hkdf(secret, salt, "mibot-pair-v2".toByteArray(Charsets.UTF_8))
                secret.fill(0)
                val nonce = decode(accepted.getString("nonce"))
                require(nonce.size == 12)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(derived, "AES"), GCMParameterSpec(128, nonce))
                cipher.updateAAD("$clientId\n$requestId\n$localText\n$serverText".toByteArray(Charsets.UTF_8))
                val sealed = JSONObject(String(cipher.doFinal(decode(accepted.getString("sealed"))), Charsets.UTF_8))
                val control = sealed.getString("controlToken")
                val camera = sealed.getString("cameraToken")
                require(control.matches(Regex("[0-9a-f]{64}")) && camera.isNotBlank())
                val code = PairingSas.code(localText, serverText)
                val confirmation = CompletableDeferred<Boolean>()
                pendingConfirmation = confirmation
                mutablePairingCode.value = code
                mutablePairing.value = "请核对小米 9 屏幕上的配对码：$code"
                val confirmed = withTimeoutOrNull(120_000) { confirmation.await() } == true
                if (!confirmed) error("配对码未确认，未保存授权")
                val proof = Mac.getInstance("HmacSHA256").run {
                    init(SecretKeySpec(derived, "HmacSHA256"))
                    doFinal("mibot-pair-v2-complete\n$clientId\n$requestId".toByteArray(Charsets.UTF_8))
                }
                derived.fill(0)
                val done = post("$host/api/v1/pair/complete",
                    JSONObject().put("version", 2).put("clientId", clientId).put("requestId", requestId)
                        .put("proof", encode(proof)))
                require(done.first == 204) { "绑定完成确认失败 (${done.first})" }
                prefs.edit().putString("cameraToken", camera).putString("hostToken", control).apply()
                rememberHost(host)
                mutablePairing.value = "已配对并保存 Host 地址（局域网 / Tailscale）"
                refreshInternetCredential(identity)
            } catch (t: Exception) {
                pendingConfirmation = null
                mutablePairingCode.value = null
                mutablePairing.value = "绑定失败：" + (t.message?.take(80) ?: "网络异常")
            }
        }
    }

    suspend fun refreshInternetCredential(identity: AndroidViewerIdentity) {
        val host = savedHost(); val token = hostToken()
        if (host.isBlank() || token.isBlank()) {
            mutableInternetCredential.value = "请先在局域网与小米 9 配对"
            return
        }
        mutableInternetCredential.value = "正在从小米 9 领取互联网授权"
        runCatching {
            val request = JSONObject().put("viewerId", identity.viewerId).put("publicJwk", identity.publicJwk())
            val (status, body) = post("$host/api/v1/remote/viewer", request, token)
            when (status) {
                200 -> {
                    val json = JSONObject(body)
                    val endpoint = json.getString("endpoint")
                    val device = json.getString("deviceId")
                    val certificate = json.getString("certificate")
                    require(endpoint.startsWith("wss://") && certificate.length in 10..4096)
                    prefs.edit().putString("remoteEndpoint", endpoint).putString("deviceId", device)
                        .putString("viewerCertificate", certificate).apply()
                    mutableInternetCredential.value = "互联网授权已保存，离开局域网后可自动连接"
                }
                503 -> mutableInternetCredential.value = "Mi9 尚未配置互联网 Worker（在 Mi9 连接 → 高级中设置）"
                401, 403 -> mutableInternetCredential.value = "Mi9 局域网授权失效，请重新配对"
                else -> mutableInternetCredential.value = "获取互联网授权失败：HTTP $status"
            }
        }.onFailure {
            mutableInternetCredential.value = "无法联系 Mi9 领取互联网授权：${it.javaClass.simpleName}"
        }
    }

    suspend fun robotBatteryPercent(): Int? {
        val host = savedHost(); val token = hostToken()
        if (host.isBlank() || token.isBlank()) return null
        return runCatching {
            val request = Request.Builder().url("$host/api/v1/telemetry")
                .header("Authorization", "Bearer $token").get().build()
            client.newCall(request).execute().use { response ->
                if (response.code != 200) return null
                val battery = JSONObject(response.body?.string().orEmpty())
                    .optJSONObject("data")?.optJSONObject("body")?.optDouble("robotBatteryPercent", Double.NaN)
                battery?.takeIf { it.isFinite() && it in 0.0..100.0 }?.toInt()
            }
        }.getOrNull()
    }

    suspend fun localOnline(): Boolean {
        val host = savedHost()
        if (host.isBlank() || cameraToken().isBlank()) return false
        return runCatching { get("$host/api/v1/health").first == 200 }.getOrDefault(false)
    }

    private fun get(url: String): Pair<Int,String> {
        val request = Request.Builder().url(url).get().build()
        return client.newCall(request).execute().use { it.code to it.body?.string().orEmpty() }
    }
    private fun post(url: String, data: JSONObject, token: String? = null): Pair<Int,String> {
        val req = Request.Builder().url(url).post(data.toString().toRequestBody("application/json".toMediaType()))
        if (token != null) req.header("Authorization", "Bearer $token")
        return client.newCall(req.build()).execute().use { it.code to it.body?.string().orEmpty() }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
    private fun encode(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    private fun decode(s: String) = Base64.getUrlDecoder().decode(s)
    private fun fixed32(v: BigInteger): ByteArray {
        val arr = v.toByteArray().let { if (it.size == 33 && it[0] == 0.toByte()) it.copyOfRange(1,33) else it }
        return ByteArray(32).also { arr.copyInto(it,32-arr.size) }
    }
    private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
        val prk = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(salt,"HmacSHA256")); doFinal(ikm) }
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(prk,"HmacSHA256")) }
        var prev = ByteArray(0); val out = java.io.ByteArrayOutputStream(); var i = 1
        while (out.size() < 32) {
            mac.reset(); mac.update(prev); mac.update(info); mac.update(i.toByte())
            prev = mac.doFinal(); out.write(prev); i++
        }
        prk.fill(0)
        return out.toByteArray().copyOf(32)
    }
    private companion object { const val SERVICE_TYPE = "_mibot-host._tcp." }
}

/**
 * Accepts a Tailscale IP, an optional port, or a copied Host health URL.
 * Does not resolve arbitrary URLs or leak tokens into a URL query string.
 */
internal object RemoteHostAddress {
    fun normalize(raw: String): String? {
        val text = raw.trim()
        if (text.isEmpty() || text.length > 240 || text.any(Char::isWhitespace)) return null
        val candidate = if ("://" in text) text else "http://$text"
        val url = candidate.toHttpUrlOrNull() ?: return null
        if (url.scheme != "http" || url.username.isNotEmpty() || url.password.isNotEmpty() ||
            url.query != null || url.fragment != null ||
            url.encodedPath !in setOf("/", "/api/v1/health")) return null
        // A bearer token must not go to a public host over cleartext. Only policy-trusted names
        // (localhost/*.local, RFC1918/link-local/CGNAT IPv4, loopback/link-local/ULA IPv6) and a
        // bare single-label LAN name are accepted; dotted public names and public IPv6 literals are
        // rejected by the policy, not by a "contains a dot" test.
        val host = url.host
        if (!HttpBearerPolicy.isTrustedLocalHost(host) && !isBareLanName(host)) return null
        val port = if (url.port == 80) HostProtocol.DEFAULT_PORT else url.port
        return url.newBuilder().encodedPath("/").port(port).build().toString().trimEnd('/')
    }

    /**
     * `mibot9`, `xiaomi-9`-style single-label names. ASCII only, and never an alternative IPv4
     * spelling: a pure-decimal label (`134744072`) or a `0x…` hex label is accepted by
     * `inet_aton`-style resolvers as a public address, so it must not count as a LAN name.
     */
    private fun isBareLanName(host: String): Boolean {
        if (host.isEmpty()) return false
        val asciiName = host.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        if (!asciiName) return false
        if (host.all { it in '0'..'9' }) return false
        if (host.startsWith("0x", ignoreCase = true) &&
            host.substring(2).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return false
        return true
    }
}
