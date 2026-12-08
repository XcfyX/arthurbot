package dev.mibot.runtime.wechat

import android.content.Context
import android.util.Base64
import dev.mibot.core.events.EventJournal
import dev.mibot.core.personality.WechatSessionSnapshot
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

data class WeixinQrLoginResult(
    val ok: Boolean,
    val qrcode: String? = null,
    val qrcodeImgContent: String? = null,
    val status: String = "idle",
    val error: String? = null,
)

data class WeixinSendResult(
    val ok: Boolean,
    val detail: String,
    val retCode: Int? = null,
)

/**
 * 小米 9 本体直连腾讯官方微信 ClawBot（iLink 协议 `https://ilinkai.weixin.qq.com`）：
 * - 纯 OkHttp + org.json + AES-128-ECB 实现，零外部依赖，不依赖 PC 开机；
 * - 支持二维码扫码绑定、导入凭据、长轮询双向收消息（文字 + 语音转文字）与主动发文字/发双摄照片；
 * - 内置 24h 会话窗口感知、10 条额度配额保护（日常 6 条 + 紧急 4 条）、`ret=-2` 识别与自动续期提醒。
 */
class WeixinClawBotClient(
    private val context: Context,
    private val scope: CoroutineScope,
    private val journal: EventJournal,
    private val onInboundMessage: (text: String, imageBase64: String?) -> Unit,
) {
    companion object {
        const val DEFAULT_BASE_URL = "https://ilinkai.weixin.qq.com"
        const val CDN_BASE_URL = "https://novac2c.cdn.weixin.qq.com/c2c"
        private const val CHANNEL_VERSION = "2.4.10"
        private const val SESSION_WINDOW_MS = 24L * 3_600_000L
        private const val RENEW_NUDGE_HOURS = 20.0
        private const val MAX_OUTBOUND_PER_WINDOW = 10
        private const val NORMAL_OUTBOUND_RESERVE = 4
        private const val NORMAL_COOLDOWN_MS = 2L * 3_600_000L
    }

    private val stateFile = File(File(context.filesDir, "wechat").apply { mkdirs() }, "clawbot_state.json")
    private val random = SecureRandom()
    private val stateLock = Any()

    @Volatile private var botToken: String = ""
    @Volatile private var baseUrl: String = DEFAULT_BASE_URL
    @Volatile private var botId: String = ""
    @Volatile private var userId: String = ""
    @Volatile private var contextToken: String = ""
    @Volatile private var getUpdatesBuf: String = ""
    @Volatile private var lastInboundAtMs: Long = 0L
    @Volatile private var lastProactiveNormalAtMs: Long = 0L
    @Volatile private var outboundCountSinceInbound: Int = 0
    @Volatile private var sessionExpired: Boolean = false
    @Volatile private var lastError: String? = null
    @Volatile private var qrStatus: String = "idle"
    @Volatile private var activeQrUrl: String? = null

    private var pollJob: Job? = null
    private var qrPollJob: Job? = null

    private val _sessionSnapshot = MutableStateFlow(WechatSessionSnapshot())
    val sessionSnapshot: StateFlow<WechatSessionSnapshot> = _sessionSnapshot.asStateFlow()

    private val apiClient = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .callTimeout(50, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .build()

    init {
        loadState()
        publishSnapshot()
        if (botToken.isNotBlank()) {
            startPollingLoop()
        }
    }

    fun snapshot(): WechatSessionSnapshot = buildSnapshot(System.currentTimeMillis())

    fun statusJson(): JSONObject {
        val now = System.currentTimeMillis()
        val snap = buildSnapshot(now)
        return JSONObject()
            .put("ok", true)
            .put("bound", snap.bound)
            .put("sessionActive", snap.sessionActive)
            .put("qrStatus", qrStatus)
            .put("activeQrUrl", activeQrUrl ?: JSONObject.NULL)
            .put("botId", botId.ifBlank { JSONObject.NULL })
            .put("userId", userId.ifBlank { JSONObject.NULL })
            .put("baseUrl", baseUrl)
            .put("hoursSinceLastInbound", snap.hoursSinceLastInbound ?: JSONObject.NULL)
            .put("remainingOutboundQuota", snap.remainingOutboundQuota)
            .put("outboundCountSinceInbound", outboundCountSinceInbound)
            .put("lastError", snap.lastError ?: JSONObject.NULL)
    }

    /** 发起微信 ClawBot 扫码登录，立即返回二维码内容 URL 并在后台轮询扫码确认状态。 */
    suspend fun startQrLogin(): WeixinQrLoginResult = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url("$DEFAULT_BASE_URL/ilink/bot/get_bot_qrcode?bot_type=3")
                .header("iLink-App-ClientVersion", "1")
                .get()
                .build()
            val bodyStr = apiClient.newCall(req).execute().use { res ->
                val text = res.body?.string().orEmpty()
                if (!res.isSuccessful) throw IllegalStateException("HTTP_${res.code}: ${text.take(180)}")
                text
            }
            val obj = JSONObject(bodyStr)
            val qrcode = obj.optString("qrcode", "").trim()
            val qrUrl = obj.optString("qrcode_img_content", "").trim()
            if (qrcode.isBlank() || qrUrl.isBlank()) {
                return@withContext WeixinQrLoginResult(ok = false, error = "EMPTY_QRCODE_RESPONSE: ${bodyStr.take(160)}")
            }
            qrStatus = "wait"
            activeQrUrl = qrUrl
            lastError = null
            publishSnapshot()
            startQrStatusPolling(qrcode)
            journal.record("wechat", "QrLoginStarted", state = "qr=${qrcode.take(12)}")
            WeixinQrLoginResult(ok = true, qrcode = qrcode, qrcodeImgContent = qrUrl, status = "wait")
        } catch (e: Exception) {
            val msg = e.message ?: e.javaClass.simpleName
            lastError = msg
            qrStatus = "error"
            publishSnapshot()
            WeixinQrLoginResult(ok = false, status = "error", error = msg)
        }
    }

    /** 支持从外部（例如 PC 扫码完成后经 OTA 通道）导入已确认的 ClawBot 凭据并立即上线。 */
    fun importCredentials(
        token: String,
        apiBaseUrl: String? = null,
        ilinkBotId: String? = null,
        ilinkUserId: String? = null,
        initialContextToken: String? = null,
    ): Boolean {
        val cleanToken = token.trim()
        if (cleanToken.isBlank()) return false
        synchronized(stateLock) {
            botToken = cleanToken
            if (!apiBaseUrl.isNullOrBlank()) baseUrl = apiBaseUrl.trim().trimEnd('/')
            if (!ilinkBotId.isNullOrBlank()) botId = ilinkBotId.trim()
            if (!ilinkUserId.isNullOrBlank()) userId = ilinkUserId.trim()
            if (!initialContextToken.isNullOrBlank()) {
                contextToken = initialContextToken.trim()
                lastInboundAtMs = System.currentTimeMillis()
                outboundCountSinceInbound = 0
                sessionExpired = false
            }
            qrStatus = "confirmed"
            activeQrUrl = null
            lastError = null
            saveStateLocked()
        }
        publishSnapshot()
        startPollingLoop()
        journal.record("wechat", "CredentialsImported", state = "bot=${botId.take(12)} user=${userId.take(12)}")
        return true
    }

    private fun startQrStatusPolling(qrcode: String) {
        qrPollJob?.cancel()
        qrPollJob = scope.launch(Dispatchers.IO) {
            val deadline = System.currentTimeMillis() + 8L * 60_000L
            while (isActive && System.currentTimeMillis() < deadline) {
                try {
                    val encoded = URLEncoder.encode(qrcode, "UTF-8")
                    val req = Request.Builder()
                        .url("$DEFAULT_BASE_URL/ilink/bot/get_qrcode_status?qrcode=$encoded")
                        .header("iLink-App-ClientVersion", "1")
                        .get()
                        .build()
                    val bodyStr = apiClient.newCall(req).execute().use { res ->
                        res.body?.string().orEmpty()
                    }
                    if (bodyStr.isNotBlank()) {
                        val obj = JSONObject(bodyStr)
                        val st = obj.optString("status", "wait")
                        qrStatus = st
                        when (st) {
                            "confirmed" -> {
                                val tok = obj.optString("bot_token", "").trim()
                                val bUrl = obj.optString("baseurl", "").trim().ifBlank { DEFAULT_BASE_URL }.trimEnd('/')
                                val bId = obj.optString("ilink_bot_id", "").trim()
                                val uId = obj.optString("ilink_user_id", "").trim()
                                if (tok.isNotBlank()) {
                                    synchronized(stateLock) {
                                        botToken = tok
                                        baseUrl = bUrl
                                        botId = bId
                                        userId = uId
                                        getUpdatesBuf = ""
                                        activeQrUrl = null
                                        lastError = null
                                        saveStateLocked()
                                    }
                                    publishSnapshot()
                                    journal.record("wechat", "QrLoginConfirmed", state = "bot=${bId.take(12)}")
                                    startPollingLoop()
                                    return@launch
                                }
                            }
                            "expired" -> {
                                activeQrUrl = null
                                publishSnapshot()
                                return@launch
                            }
                        }
                        publishSnapshot()
                    }
                } catch (_: Exception) {
                    // 长轮询超时或瞬时网络抖动，继续重试
                }
                delay(1_200L)
            }
        }
    }

    fun startPollingLoop() {
        if (botToken.isBlank()) return
        if (pollJob?.isActive == true) return
        pollJob = scope.launch(Dispatchers.IO) {
            journal.record("wechat", "PollLoopStarted")
            while (isActive && botToken.isNotBlank()) {
                try {
                    val payload = JSONObject()
                        .put("get_updates_buf", getUpdatesBuf)
                        .put("base_info", JSONObject().put("channel_version", CHANNEL_VERSION))
                    val resp = postIlink("ilink/bot/getupdates", payload)
                    val ret = resp.optInt("ret", 0)
                    if (ret == -14) {
                        lastError = "微信 ClawBot 登录态已失效(ret=-14)，需重新扫码"
                        publishSnapshot()
                        delay(15_000L)
                        continue
                    }
                    val newBuf = resp.optString("get_updates_buf", "")
                    if (newBuf.isNotBlank() && newBuf != getUpdatesBuf) {
                        synchronized(stateLock) {
                            getUpdatesBuf = newBuf
                            saveStateLocked()
                        }
                    }
                    val msgs = resp.optJSONArray("msgs")
                    if (msgs != null && msgs.length() > 0) {
                        for (i in 0 until msgs.length()) {
                            val msg = msgs.optJSONObject(i) ?: continue
                            handleInboundMessage(msg)
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastError = "getupdates: ${e.message?.take(80)}"
                    publishSnapshot()
                    delay(3_000L)
                }
            }
        }
    }

    private fun handleInboundMessage(msg: JSONObject) {
        if (msg.optInt("message_type", 0) != 1) return
        val fromUser = msg.optString("from_user_id", "").trim()
        val ctxTok = msg.optString("context_token", "").trim()
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            if (fromUser.isNotBlank()) userId = fromUser
            if (ctxTok.isNotBlank()) {
                contextToken = ctxTok
                lastInboundAtMs = now
                outboundCountSinceInbound = 0
                sessionExpired = false
                lastError = null
            }
            saveStateLocked()
        }
        publishSnapshot()

        val items = msg.optJSONArray("item_list") ?: return
        val textParts = mutableListOf<String>()
        var inboundImageBase64: String? = null
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            when (item.optInt("type", 0)) {
                1 -> item.optJSONObject("text_item")?.optString("text", "")?.trim()
                    ?.takeIf { it.isNotBlank() }?.let { textParts += it }
                2 -> if (inboundImageBase64 == null) {
                    val imgItem = item.optJSONObject("image_item")
                    val media = imgItem?.optJSONObject("media")
                    val encParam = media?.optString("encrypt_query_param", "")?.trim().orEmpty()
                    val aesKeyRaw = media?.optString("aes_key", "")?.trim().orEmpty()
                        .ifBlank { imgItem?.optString("aeskey", "")?.trim().orEmpty() }
                    if (encParam.isNotBlank() && aesKeyRaw.isNotBlank()) {
                        inboundImageBase64 = downloadAndDecryptImageBase64(encParam, aesKeyRaw)
                    }
                }
                3 -> item.optJSONObject("voice_item")?.optString("text", "")?.trim()
                    ?.takeIf { it.isNotBlank() }?.let { textParts += it }
            }
        }
        val combined = textParts.joinToString("\n").trim().ifBlank {
            if (inboundImageBase64 != null) "（发来了一张照片，请帮我看看）" else ""
        }
        if (combined.isNotBlank()) {
            journal.record("wechat", "InboundMsg", state = "hasImg=${inboundImageBase64 != null}", result = combined.take(80))
            runCatching { onInboundMessage(combined, inboundImageBase64) }
        }
    }

    private fun downloadAndDecryptImageBase64(encryptQueryParam: String, aesKeyField: String): String? = runCatching {
        val encQ = URLEncoder.encode(encryptQueryParam, "UTF-8")
        val url = "$CDN_BASE_URL/download?encrypted_query_param=$encQ"
        val req = Request.Builder().url(url).get().build()
        val encrypted = apiClient.newCall(req).execute().use { res ->
            if (!res.isSuccessful) return@runCatching null
            res.body?.bytes()
        } ?: return@runCatching null

        val keyBytes = decodeAesKeyBytes(aesKeyField) ?: return@runCatching null
        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
        val plain = cipher.doFinal(encrypted)
        if (plain.isEmpty() || plain.size > 4 * 1024 * 1024) return@runCatching null
        Base64.encodeToString(plain, Base64.NO_WRAP)
    }.getOrNull()

    private fun decodeAesKeyBytes(raw: String): ByteArray? {
        val trimmed = raw.trim()
        // 支持 32 位 hex 或 base64(16字节) 或 base64(32位hex)
        if (trimmed.length == 32 && trimmed.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return ByteArray(16) { i -> trimmed.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
        val decoded = runCatching { Base64.decode(trimmed, Base64.DEFAULT) }.getOrNull() ?: return null
        if (decoded.size == 16) return decoded
        val asStr = String(decoded, Charsets.UTF_8).trim()
        if (asStr.length == 32 && asStr.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            return ByteArray(16) { i -> asStr.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
        }
        return null
    }

    /**
     * 主动给主人发微信（带 24h 会话窗口、10 条配额保护、2h 日常冷却与自动续期提醒）。
     */
    suspend fun sendProactiveMessage(
        text: String,
        jpegBytesList: List<ByteArray> = emptyList(),
        priority: String = "normal",
        isDirectReply: Boolean = false,
    ): WeixinSendResult = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        if (botToken.isBlank()) {
            return@withContext WeixinSendResult(false, "微信 ClawBot 尚未扫码绑定")
        }
        if (userId.isBlank() || contextToken.isBlank()) {
            return@withContext WeixinSendResult(false, "需主人先在微信里给阿瑟发一条消息激活会话窗口")
        }
        val isUrgent = priority == "urgent" || isDirectReply
        val snap = buildSnapshot(now)
        if (!snap.sessionActive) {
            return@withContext WeixinSendResult(false, "距离主人上次发微信已超 24 小时或会话已过期，等待主人发新消息唤醒")
        }
        if (!isDirectReply) {
            if (snap.remainingOutboundQuota <= 0) {
                return@withContext WeixinSendResult(false, "本 24h 会话主动推送额度已用完，等待主人回复刷新")
            }
            if (!isUrgent && snap.remainingOutboundQuota <= NORMAL_OUTBOUND_RESERVE) {
                return@withContext WeixinSendResult(false, "剩余额度(${snap.remainingOutboundQuota}条)已保留给紧急提醒，暂不发日常消息")
            }
            if (!isUrgent && lastProactiveNormalAtMs > 0L && now - lastProactiveNormalAtMs < NORMAL_COOLDOWN_MS) {
                val waitMin = ((NORMAL_COOLDOWN_MS - (now - lastProactiveNormalAtMs)) / 60_000L).coerceAtLeast(1L)
                return@withContext WeixinSendResult(false, "日常微信主动分享冷却中（约 ${waitMin} 分钟后可再发）")
            }
        }

        val hoursSinceInbound = snap.hoursSinceLastInbound
        val needNudge = !isDirectReply && (
            (hoursSinceInbound != null && hoursSinceInbound >= RENEW_NUDGE_HOURS) ||
                snap.remainingOutboundQuota <= 2
            )
        val finalText = if (needNudge && !text.contains("续") && !text.contains("回我")) {
            "${text.trim()}\n（对了，方便的话随手回我个字或表情帮我续一下微信会话窗口呀～）"
        } else {
            text.trim()
        }

        try {
            val itemList = JSONArray()
            if (finalText.isNotBlank()) {
                itemList.put(
                    JSONObject()
                        .put("type", 1)
                        .put("text_item", JSONObject().put("text", finalText)),
                )
            }
            for (jpeg in jpegBytesList.take(2)) {
                val uploaded = uploadEncryptedImage(jpeg)
                if (uploaded != null) {
                    itemList.put(uploaded)
                }
            }
            if (itemList.length() == 0) {
                return@withContext WeixinSendResult(false, "消息内容为空")
            }
            val payload = JSONObject()
                .put(
                    "msg",
                    JSONObject()
                        .put("to_user_id", userId)
                        .put("message_type", 2)
                        .put("message_state", 2)
                        .put("context_token", contextToken)
                        .put("item_list", itemList),
                )
                .put("base_info", JSONObject().put("channel_version", CHANNEL_VERSION))

            val resp = postIlink("ilink/bot/sendmessage", payload)
            val ret = resp.optInt("ret", 0)
            if (ret != 0) {
                if (ret == -2) {
                    synchronized(stateLock) {
                        sessionExpired = true
                        lastError = "sendmessage ret=-2(会话过期或额度耗尽，需主人发新消息刷新)"
                        saveStateLocked()
                    }
                    publishSnapshot()
                }
                return@withContext WeixinSendResult(false, "微信服务端拒收(ret=$ret)", retCode = ret)
            }
            synchronized(stateLock) {
                if (!isDirectReply) {
                    outboundCountSinceInbound += 1
                    if (!isUrgent) lastProactiveNormalAtMs = now
                }
                lastError = null
                saveStateLocked()
            }
            publishSnapshot()
            journal.record("wechat", "OutboundSent", state = "imgs=${jpegBytesList.size} prio=$priority")
            WeixinSendResult(true, "已发送微信消息（附带 ${jpegBytesList.size} 张图片）", retCode = 0)
        } catch (e: Exception) {
            val err = e.message ?: e.javaClass.simpleName
            lastError = err
            publishSnapshot()
            WeixinSendResult(false, "发送失败: $err")
        }
    }

    private fun uploadEncryptedImage(rawJpeg: ByteArray): JSONObject? = runCatching {
        val aesKeyBytes = ByteArray(16).also { random.nextBytes(it) }
        val aesKeyHex = aesKeyBytes.joinToString("") { "%02x".format(it) }
        val fileKey = ByteArray(16).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val rawMd5 = MessageDigest.getInstance("MD5").digest(rawJpeg).joinToString("") { "%02x".format(it) }

        val cipher = Cipher.getInstance("AES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKeyBytes, "AES"))
        val encrypted = cipher.doFinal(rawJpeg)

        val upReq = JSONObject()
            .put("filekey", fileKey)
            .put("media_type", 1)
            .put("to_user_id", userId)
            .put("rawsize", rawJpeg.size)
            .put("rawfilemd5", rawMd5)
            .put("filesize", encrypted.size)
            .put("no_need_thumb", true)
            .put("aeskey", aesKeyHex)
            .put("base_info", JSONObject().put("channel_version", CHANNEL_VERSION))

        val upResp = postIlink("ilink/bot/getuploadurl", upReq)
        val uploadParam = upResp.optString("upload_param", "").trim()
        if (uploadParam.isBlank()) return@runCatching null

        val encParamQ = URLEncoder.encode(uploadParam, "UTF-8")
        val cdnUrl = "$CDN_BASE_URL/upload?encrypted_query_param=$encParamQ&filekey=$fileKey"
        val cdnReq = Request.Builder()
            .url(cdnUrl)
            .post(encrypted.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        val downloadRef = apiClient.newCall(cdnReq).execute().use { res ->
            if (!res.isSuccessful) return@runCatching null
            res.header("x-encrypted-param")?.trim()
        } ?: return@runCatching null

        val aesKeyBase64 = Base64.encodeToString(aesKeyBytes, Base64.NO_WRAP)
        JSONObject()
            .put("type", 2)
            .put(
                "image_item",
                JSONObject()
                    .put(
                        "media",
                        JSONObject()
                            .put("encrypt_query_param", downloadRef)
                            .put("aes_key", aesKeyBase64)
                            .put("encrypt_type", 1),
                    )
                    .put("mid_size", encrypted.size),
            )
    }.getOrNull()

    private fun postIlink(path: String, body: JSONObject): JSONObject {
        val uinNum = (random.nextInt() and 0x7FFFFFFF).toLong() + 1L
        val uinHeader = Base64.encodeToString(uinNum.toString().toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val url = "${baseUrl.trimEnd('/')}/${path.trimStart('/')}"
        val req = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("AuthorizationType", "ilink_bot_token")
            .header("Authorization", "Bearer $botToken")
            .header("X-WECHAT-UIN", uinHeader)
            .header("iLink-App-ClientVersion", "1")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        return apiClient.newCall(req).execute().use { res ->
            val str = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw IllegalStateException("HTTP_${res.code}: ${str.take(180)}")
            if (str.isBlank()) JSONObject() else JSONObject(str)
        }
    }

    private fun buildSnapshot(nowMs: Long): WechatSessionSnapshot {
        val bound = botToken.isNotBlank()
        val hours = if (lastInboundAtMs > 0L) ((nowMs - lastInboundAtMs).coerceAtLeast(0L)) / 3_600_000.0 else null
        val withinWindow = hours != null && (nowMs - lastInboundAtMs) < SESSION_WINDOW_MS
        val active = bound && contextToken.isNotBlank() && withinWindow && !sessionExpired
        val remaining = if (active) (MAX_OUTBOUND_PER_WINDOW - outboundCountSinceInbound).coerceAtLeast(0) else 0
        return WechatSessionSnapshot(
            bound = bound,
            sessionActive = active,
            hoursSinceLastInbound = hours,
            remainingOutboundQuota = remaining,
            lastError = lastError,
        )
    }

    private fun publishSnapshot() {
        _sessionSnapshot.value = buildSnapshot(System.currentTimeMillis())
    }

    private fun saveStateLocked() {
        runCatching {
            val obj = JSONObject()
                .put("botToken", botToken)
                .put("baseUrl", baseUrl)
                .put("botId", botId)
                .put("userId", userId)
                .put("contextToken", contextToken)
                .put("getUpdatesBuf", getUpdatesBuf)
                .put("lastInboundAtMs", lastInboundAtMs)
                .put("lastProactiveNormalAtMs", lastProactiveNormalAtMs)
                .put("outboundCountSinceInbound", outboundCountSinceInbound)
                .put("sessionExpired", sessionExpired)
            stateFile.writeText(obj.toString(2))
        }
    }

    private fun loadState() {
        runCatching {
            if (!stateFile.exists()) return
            val obj = JSONObject(stateFile.readText())
            botToken = obj.optString("botToken", "")
            baseUrl = obj.optString("baseUrl", DEFAULT_BASE_URL).ifBlank { DEFAULT_BASE_URL }
            botId = obj.optString("botId", "")
            userId = obj.optString("userId", "")
            contextToken = obj.optString("contextToken", "")
            getUpdatesBuf = obj.optString("getUpdatesBuf", "")
            lastInboundAtMs = obj.optLong("lastInboundAtMs", 0L)
            lastProactiveNormalAtMs = obj.optLong("lastProactiveNormalAtMs", 0L)
            outboundCountSinceInbound = obj.optInt("outboundCountSinceInbound", 0)
            sessionExpired = obj.optBoolean("sessionExpired", false)
        }
    }

    fun close() {
        qrPollJob?.cancel()
        pollJob?.cancel()
    }
}
