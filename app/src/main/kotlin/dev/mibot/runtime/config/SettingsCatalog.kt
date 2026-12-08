package dev.mibot.runtime.config

import dev.mibot.core.brain.CloudEndpoint
import dev.mibot.runtime.brain.LocalBrainProvider
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController
import dev.mibot.host.remoteconfig.ConfigAction
import dev.mibot.host.remoteconfig.ConfigField
import dev.mibot.host.remoteconfig.ConfigGroup

/**
 * 配网页的**唯一**设置清单：四组、按字段逐项枚举，新增设置只要加进 [SettingsSnapshot] 和
 * [SettingsCatalog.groups] 就会自动出现在页面上（页按 JSON 渲染，不认写死的字段表）。
 *
 * 字段类型只用配网页认的那七种：`text / password / number / select / toggle / readonly / action`；
 * 秘密字段用 `password + secret=true`，开关用 `toggle`（页面按 JSON 布尔渲染，不接受字符串）。
 *
 * 这里只有纯逻辑（没有 Android 类型），所以「哪些字段、可选值、校验、写入后立刻可读」都能在
 * JVM 单测里复核；真正落盘的 prefs / Keystore 写入在 [ConfigState] 的 [ConfigStore] 实现里。
 *
 * 秘密字段（API Key、ESP Token）**永远不在这里出现明文**：快照里只有 `maskedValue + hasValue`，
 * 写入走 [ConfigState] 的 `writeSecret`，空值表示"保留原值"。
 */
data class SettingsSnapshot(
    // ---- 大脑与云端模型
    val inferenceMode: String = "LOCAL",
    val cloudBaseUrl: String = CloudEndpoint.DEFAULT_BASE_URL,
    val cloudModel: String = CloudEndpoint.DEFAULT_MODEL,
    val cloudTimeoutSeconds: Int = 10,
    val cloudFallback: Boolean = true,
    val cloudKeyMasked: String? = null,
    val cloudKeyPresent: Boolean = false,
    // ---- 本地模型
    val localModel: String = DEFAULT_LOCAL_MODEL,
    val localTemperature: Double = 0.0,
    val localContextLength: Int = 4096,
    // ---- 云台
    val gimbalAddress: String = PhilipsGimbalController.DEFAULT_ADDRESS,
    val gimbalChannel: String = "FAST",
    val gimbalSoftMinDeg: Double = -90.0,
    val gimbalSoftMaxDeg: Double = 90.0,
    val gimbalYawDeg: Double = 0.0,
    // ---- 自主调度与调试
    val triggerIdleCooldownMs: Int = 25_000,
    val triggerPerceptionCooldownMs: Int = 4_000,
    val flightRecorderEnabled: Boolean = true,
    val espEndpoint: String = "",
    val espTokenPresent: Boolean = false,
    val espTokenMasked: String? = null,
    val espAutoReconnect: Boolean = true,
    // Off by default, matching `esp-local/autoConnect` and EspWifiClient.restoreAuthorized().
    val espAutoConnect: Boolean = false,
    val hostEnabled: Boolean = false,
    val hostPort: Int = 18312,
    val hostTokenPresent: Boolean = false,
    val cameraEnabled: Boolean = true,
) {
    companion object {
        const val DEFAULT_LOCAL_MODEL = "mibot-qwen3-1.7b-v2-q8_0.gguf"
    }
}

object SettingsCatalog {
    const val KEY_INFERENCE_MODE = "brain.mode"
    const val KEY_CLOUD_BASE_URL = "cloud.baseUrl"
    const val KEY_CLOUD_MODEL = "cloud.model"
    const val KEY_CLOUD_TIMEOUT = "cloud.timeoutSeconds"
    const val KEY_CLOUD_FALLBACK = "cloud.fallback"
    const val KEY_CLOUD_API_KEY = "cloud.apiKey"
    const val KEY_LOCAL_MODEL = "local.model"
    const val KEY_GIMBAL_ADDRESS = "gimbal.address"
    const val KEY_GIMBAL_CHANNEL = "gimbal.channel"
    const val KEY_GIMBAL_SOFT_MIN = "gimbal.softMinDeg"
    const val KEY_GIMBAL_SOFT_MAX = "gimbal.softMaxDeg"
    const val KEY_GIMBAL_YAW = "gimbal.yawDeg"
    const val KEY_IDLE_COOLDOWN = "autonomy.idleCooldownMs"
    const val KEY_PERCEPTION_COOLDOWN = "autonomy.perceptionCooldownMs"
    const val KEY_FLIGHT_RECORDER = "autonomy.flightRecorder"
    const val KEY_ESP_ENDPOINT = "esp.endpoint"
    const val KEY_ESP_TOKEN = "esp.token"
    const val KEY_ESP_AUTO_RECONNECT = "esp.autoReconnect"
    const val KEY_ESP_AUTO_CONNECT = "esp.autoConnect"
    const val KEY_HOST_ENABLED = "host.enabled"
    const val KEY_CAMERA_ENABLED = "camera.enabled"

    /** 只接受非空值覆盖、空值表示保留原值的秘密字段。 */
    val SECRET_KEYS: Set<String> = setOf(KEY_CLOUD_API_KEY, KEY_ESP_TOKEN)

    val GIMBAL_CHANNELS = listOf("FAST", "MEDIUM", "SLOW", "SLOWEST")
    val INFERENCE_MODES = listOf("LOCAL", "AUTO", "CLOUD")

    data class ApplyResult(
        val snapshot: SettingsSnapshot,
        val changed: List<String>,
        val errors: List<String>,
    )

    fun groups(s: SettingsSnapshot): List<ConfigGroup> = listOf(
        ConfigGroup("brain", "大脑与云端模型", listOf(
            ConfigField(KEY_INFERENCE_MODE, "推理模式", "select", s.inferenceMode, options = INFERENCE_MODES,
                help = "LOCAL 只用本地 Qwen；AUTO 先云端、失败回退本地；CLOUD 只走云端"),
            ConfigField(KEY_CLOUD_BASE_URL, "Base URL", "text", s.cloudBaseUrl,
                placeholder = CloudEndpoint.DEFAULT_BASE_URL,
                help = "OpenAI 兼容地址；可带或不带 /v1、末尾 /、完整 /chat/completions，保存时会归一化"),
            ConfigField(KEY_CLOUD_MODEL, "模型 ID", "text", s.cloudModel,
                placeholder = CloudEndpoint.DEFAULT_MODEL, help = "任意模型名；不再要求命中旧白名单"),
            ConfigField(KEY_CLOUD_API_KEY, "API Key", "password", "",
                secret = true, maskedValue = s.cloudKeyMasked, hasValue = s.cloudKeyPresent,
                help = "只显示指纹；提交非空值覆盖，提交空值保留原密钥"),
            ConfigField(KEY_CLOUD_TIMEOUT, "请求超时（秒）", "number", s.cloudTimeoutSeconds.toString(),
                help = "3–60 秒；只作用云端的单次请求"),
            ConfigField(KEY_CLOUD_FALLBACK, "云端失败回退本地", "toggle", s.cloudFallback.toString(),
                help = "关闭后 AUTO 不再回退，失败即如实报错"),
        )),
        ConfigGroup("local", "本地模型参数", listOf(
            ConfigField(KEY_LOCAL_MODEL, "GGUF 模型", "select", s.localModel,
                options = LocalBrainProvider.ACCEPTED_MODELS.sorted(),
                help = "选择后写入设置，下次启动本地 Brain 生效；当前装机仍是 q8_0"),
            ConfigField("local.temperature", "temperature（只读）", "readonly", s.localTemperature.toString(),
                help = "未实现：产品协议当前固定确定性采样，改温度需改构建"),
            ConfigField("local.contextLength", "上下文长度（只读）", "readonly", s.localContextLength.toString(),
                help = "未接入：由本地服务启动参数决定"),
            ConfigField("local.endpoint", "本地服务端口（只读）", "readonly", "18311",
                help = "未接入：端口由 App 与本地服务约定，页面暂不可改"),
        )),
        ConfigGroup("gimbal", "飞利浦 BLE 云台", listOf(
            ConfigField(KEY_GIMBAL_ADDRESS, "蓝牙地址", "text", s.gimbalAddress,
                placeholder = PhilipsGimbalController.DEFAULT_ADDRESS, help = "AA:BB:CC:DD:EE:FF 格式"),
            ConfigField(KEY_GIMBAL_CHANNEL, "默认转速通道", "select", s.gimbalChannel, options = GIMBAL_CHANNELS,
                help = "FAST 34.3°/s · MEDIUM 11.8°/s · SLOW 8.95°/s · SLOWEST 6.0°/s"),
            ConfigField(KEY_GIMBAL_SOFT_MIN, "软限位下限（度）", "number", s.gimbalSoftMinDeg.toString(),
                help = "默认 -90；防止排线同方向绕死"),
            ConfigField(KEY_GIMBAL_SOFT_MAX, "软限位上限（度）", "number", s.gimbalSoftMaxDeg.toString(),
                help = "默认 +90；正值 = 向左（CCW）"),
            ConfigField(KEY_GIMBAL_YAW, "当前估算角（只读）", "readonly", s.gimbalYawDeg.toString(),
                help = "设备无绝对编码回读，这是应用侧累计的估算值"),
            ConfigField("gimbal.recenter", "云台回中", "action", "", help = "下发一次回到估算 0° 的动作",
                actions = listOf(ConfigAction("recenter", "云台回中", "/api/gimbal/recenter"))),
            ConfigField("gimbal.zero", "设为当前为零点", "action", "", help = "把当前估算角定义成 0，不发帧",
                actions = listOf(ConfigAction("zero", "设当前为零点", "/api/gimbal/zero"))),
        )),
        ConfigGroup("autonomy", "自主调度与调试", listOf(
            ConfigField(KEY_IDLE_COOLDOWN, "IDLE 触发冷却（毫秒）", "number", s.triggerIdleCooldownMs.toString(),
                help = "20000–30000；未接线到调度器前只在设置层保存"),
            ConfigField(KEY_PERCEPTION_COOLDOWN, "PERCEPTION 触发冷却（毫秒）", "number", s.triggerPerceptionCooldownMs.toString(),
                help = "3000–5000；同上"),
            ConfigField(KEY_FLIGHT_RECORDER, "飞行记录仪", "toggle", s.flightRecorderEnabled.toString(),
                help = "记录每轮决策与安全判定"),
            ConfigField(KEY_ESP_ENDPOINT, "ESP32 端点", "text", s.espEndpoint, placeholder = "192.168.x.x:81",
                help = "留空则继续自动发现"),
            ConfigField(KEY_ESP_TOKEN, "ESP Token", "password", "", secret = true,
                maskedValue = s.espTokenMasked, hasValue = s.espTokenPresent,
                help = "只显示指纹；提交非空值覆盖，提交空值保留原值"),
            ConfigField(KEY_ESP_AUTO_RECONNECT, "ESP 自动重连", "toggle", s.espAutoReconnect.toString()),
            ConfigField(KEY_ESP_AUTO_CONNECT, "ESP 自动连接", "toggle", s.espAutoConnect.toString()),
            ConfigField(KEY_HOST_ENABLED, "Host 服务开关", "toggle", s.hostEnabled.toString(),
                help = "打开后 Windows 控制台可连接"),
            ConfigField("host.port", "Host 端口（只读）", "readonly", s.hostPort.toString(),
                help = "未接入：端口由 Host 服务启动参数固定"),
            ConfigField("host.token", "Host Token（只读）", "readonly", "", secret = true, hasValue = s.hostTokenPresent,
                help = "只读展示：Host Token 由 Host 服务生成，页面不可改写"),
        )),
        ConfigGroup("readonly", "未接入的设置（只读）", listOf(
            ConfigField(KEY_CAMERA_ENABLED, "相机开关", "toggle", s.cameraEnabled.toString(),
                help = "可在本机控制台修改；页面暂不接线"),
            ConfigField("motor.pwm", "电机 PWM 上限（只读）", "readonly", "30",
                help = "未实现：电机标定只在 App 本机面板修改，不开放给网页"),
            ConfigField("motor.max", "电机最大值（只读）", "readonly", "64", help = "未实现：同上"),
            ConfigField("motor.min", "电机最小值（只读）", "readonly", "0", help = "未实现：同上"),
            ConfigField("motor.invertLeft", "左轮反向（只读）", "readonly", "false", help = "未实现：同上"),
            ConfigField("motor.invertRight", "右轮反向（只读）", "readonly", "false", help = "未实现：同上"),
            ConfigField("body.simulation", "机体仿真模式（只读）", "readonly", "CHASSIS_TIMED",
                help = "未实现：需重启生效，页面不改"),
            ConfigField("depth.model", "深度模型（只读）", "readonly", "midas_small_256_fp16.tflite",
                help = "未实现：随构建资产固定"),
            ConfigField("voice.asr", "语音识别（只读）", "readonly", "Android SpeechRecognizer",
                help = "未实现：由系统语音服务决定"),
        )),
    )

    /**
     * 校验并生成新快照。未知键与非法值进入 [ApplyResult.errors]，合法键进入 `changed`。
     * 秘密键不在这里处理（见 [ConfigState]）。
     */
    fun apply(s: SettingsSnapshot, updates: Map<String, String>): ApplyResult {
        var out = s
        val changed = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val hasSoftMin = KEY_GIMBAL_SOFT_MIN in updates
        val hasSoftMax = KEY_GIMBAL_SOFT_MAX in updates
        var pendingSoftMin: Double? = null
        var pendingSoftMax: Double? = null
        var softLimitParseError = false
        fun fail(key: String, why: String) { errors += "$key：$why" }
        for ((key, raw) in updates) {
            val v = raw.trim()
            when (key) {
                KEY_INFERENCE_MODE -> if (v in INFERENCE_MODES) { out = out.copy(inferenceMode = v); changed += key }
                    else fail(key, "只能是 ${INFERENCE_MODES.joinToString("/")}")
                KEY_CLOUD_BASE_URL -> {
                    val n = CloudEndpoint.normalize(v)
                    if (n is CloudEndpoint.Normalized.Ok) { out = out.copy(cloudBaseUrl = n.baseUrl); changed += key }
                    else fail(key, "地址无效（${(n as CloudEndpoint.Normalized.Invalid).reason}）")
                }
                KEY_CLOUD_MODEL -> if (CloudEndpoint.isValidModel(v)) { out = out.copy(cloudModel = v); changed += key }
                    else fail(key, "模型 ID 为空或含非法字符")
                KEY_CLOUD_TIMEOUT -> v.toIntOrNull()?.takeIf { it in 3..60 }?.let { out = out.copy(cloudTimeoutSeconds = it); changed += key }
                    ?: fail(key, "需为 3–60 的整数秒")
                KEY_CLOUD_FALLBACK -> bool(v)?.let { out = out.copy(cloudFallback = it); changed += key } ?: fail(key, "需为 true/false")
                KEY_LOCAL_MODEL -> if (v in LocalBrainProvider.ACCEPTED_MODELS) { out = out.copy(localModel = v); changed += key }
                    else fail(key, "不支持的 GGUF 模型")
                KEY_GIMBAL_ADDRESS -> if (v.matches(Regex("[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}:[0-9A-Fa-f]{2}"))) {
                    out = out.copy(gimbalAddress = v.uppercase()); changed += key
                } else fail(key, "需为 AA:BB:CC:DD:EE:FF 格式")
                KEY_GIMBAL_CHANNEL -> if (v in GIMBAL_CHANNELS) { out = out.copy(gimbalChannel = v); changed += key }
                    else fail(key, "只能是 ${GIMBAL_CHANNELS.joinToString("/")}")
                KEY_GIMBAL_SOFT_MIN -> {
                    val d = v.toDoubleOrNull()
                    if (d == null || !d.isFinite() || d !in -179.0..179.0) {
                        softLimitParseError = true
                        fail(key, "需在 -179~179 度")
                    } else {
                        pendingSoftMin = d
                    }
                }
                KEY_GIMBAL_SOFT_MAX -> {
                    val d = v.toDoubleOrNull()
                    if (d == null || !d.isFinite() || d !in -179.0..179.0) {
                        softLimitParseError = true
                        fail(key, "需在 -179~179 度")
                    } else {
                        pendingSoftMax = d
                    }
                }
                KEY_IDLE_COOLDOWN -> v.toIntOrNull()?.takeIf { it in 20_000..30_000 }?.let { out = out.copy(triggerIdleCooldownMs = it); changed += key }
                    ?: fail(key, "需在 20000–30000 毫秒")
                KEY_PERCEPTION_COOLDOWN -> v.toIntOrNull()?.takeIf { it in 3_000..5_000 }?.let { out = out.copy(triggerPerceptionCooldownMs = it); changed += key }
                    ?: fail(key, "需在 3000–5000 毫秒")
                KEY_FLIGHT_RECORDER -> bool(v)?.let { out = out.copy(flightRecorderEnabled = it); changed += key } ?: fail(key, "需为 true/false")
                KEY_ESP_ENDPOINT -> if (v.length <= 80) { out = out.copy(espEndpoint = v); changed += key } else fail(key, "过长")
                KEY_ESP_AUTO_RECONNECT -> bool(v)?.let { out = out.copy(espAutoReconnect = it); changed += key } ?: fail(key, "需为 true/false")
                KEY_ESP_AUTO_CONNECT -> bool(v)?.let { out = out.copy(espAutoConnect = it); changed += key } ?: fail(key, "需为 true/false")
                KEY_HOST_ENABLED -> bool(v)?.let { out = out.copy(hostEnabled = it); changed += key } ?: fail(key, "需为 true/false")
                KEY_CAMERA_ENABLED -> fail(key, "只读：请在 App 本机控制台修改")
                KEY_GIMBAL_YAW, "gimbal.recenter", "gimbal.zero", "host.port", "host.token", "motor.pwm", "motor.max",
                "motor.min", "motor.invertLeft", "motor.invertRight", "body.simulation", "depth.model", "voice.asr",
                "local.temperature", "local.contextLength", "local.endpoint" -> fail(key, "只读项，不能通过页面修改")
                in SECRET_KEYS -> fail(key, "秘密字段由安全通道写入")
                else -> fail(key, "未知设置项")
            }
        }
        if ((hasSoftMin || hasSoftMax) && !softLimitParseError) {
            val targetMin = pendingSoftMin ?: out.gimbalSoftMinDeg
            val targetMax = pendingSoftMax ?: out.gimbalSoftMaxDeg
            if (targetMin >= targetMax) {
                fail(if (hasSoftMin) KEY_GIMBAL_SOFT_MIN else KEY_GIMBAL_SOFT_MAX, "下限必须小于上限")
            } else {
                out = out.copy(gimbalSoftMinDeg = targetMin, gimbalSoftMaxDeg = targetMax)
                if (hasSoftMin) changed += KEY_GIMBAL_SOFT_MIN
                if (hasSoftMax) changed += KEY_GIMBAL_SOFT_MAX
            }
        }
        return ApplyResult(out, changed, errors)
    }

    /** 与 EspLocalEndpoint.parse 一致：1–64 位可见 ASCII（33..126），不含空白或控制字符。 */
    fun isValidEspToken(value: String): Boolean =
        value.length in 1..64 && value.all { it.code in 33..126 }

    /** 只返回脱敏指纹，绝不暴露明文；短令牌（<8 位）全部掩码。 */
    fun maskEspToken(value: String?): String? {
        val clean = value?.trim().orEmpty()
        if (clean.isEmpty()) return null
        return if (clean.length < 8) "****" else "***${clean.takeLast(4)}"
    }

    private fun bool(text: String): Boolean? = when (text.lowercase()) {
        "true", "1", "on", "yes" -> true
        "false", "0", "off", "no" -> false
        else -> null
    }
}
