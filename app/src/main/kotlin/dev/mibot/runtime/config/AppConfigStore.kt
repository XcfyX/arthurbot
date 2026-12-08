package dev.mibot.runtime.config

import android.app.Application
import dev.mibot.core.brain.CloudEndpoint
import dev.mibot.runtime.brain.CloudKeyStore
import dev.mibot.runtime.esp.EspTokenStore
import dev.mibot.runtime.esp.gimbal.PhilipsGimbalController

/**
 * App 侧的 [ConfigStore]：设置分散在既有的几个 SharedPreferences 文件里，**没有**另建一个
 * "配置中心专用"文件——否则手机上改过的东西和网页看到的东西会各存一份。
 *
 * - `cloud-brain-settings`：baseUrl / model / timeout / fallback / mode
 * - `cloud-brain-key.v1`（AndroidKeyStore 加密）：API Key，明文永不落 prefs
 * - `esp-token.v1`（AndroidKeyStore 加密）：ESP Token，明文永不落 prefs（旧明文首次读取自动迁移）
 * - `product-brain` / `mibot-host` / `control-center` / `esp-local`：既有关键字原样沿用
 * - `gimbal-settings`（新建）：云台 MAC / 通道 / 软限位，之前只能存在 Compose 的 rememberSaveable
 *
 * 秘密字段只给指纹：API Key 走 [CloudEndpoint.maskKey]，ESP Token 走 [SettingsCatalog.maskEspToken]，Host Token 只报"有没有"。
 */
class AppConfigStore(
    private val app: Application,
    private val keys: CloudKeyStore = CloudKeyStore(app),
    private val espTokens: EspTokenStore = EspTokenStore(app),
) : ConfigStore {

    private val cloud = app.getSharedPreferences("cloud-brain-settings", 0)
    private val local = app.getSharedPreferences("product-brain", 0)
    private val gimbal = app.getSharedPreferences("gimbal-settings", 0)
    private val autonomy = app.getSharedPreferences("brain-scheduler", 0)
    private val esp = app.getSharedPreferences("esp-local", 0)
    private val host = app.getSharedPreferences("mibot-host", 0)
    private val console = app.getSharedPreferences("control-center", 0)

    override fun read(): SettingsSnapshot {
        val espToken = runCatching { espTokens.read() }.getOrNull()
        return SettingsSnapshot(
        inferenceMode = cloud.getString("mode", "LOCAL") ?: "LOCAL",
        cloudBaseUrl = cloud.getString("baseUrl", CloudEndpoint.DEFAULT_BASE_URL) ?: CloudEndpoint.DEFAULT_BASE_URL,
        cloudModel = cloud.getString("model", CloudEndpoint.DEFAULT_MODEL) ?: CloudEndpoint.DEFAULT_MODEL,
        cloudTimeoutSeconds = cloud.getInt("timeoutSeconds", 10),
        cloudFallback = cloud.getBoolean("fallback", true),
        cloudKeyMasked = runCatching { CloudEndpoint.maskKey(keys.read()) }.getOrNull(),
        cloudKeyPresent = runCatching { keys.configured() }.getOrDefault(false),
        localModel = local.getString("gguf", SettingsSnapshot.DEFAULT_LOCAL_MODEL) ?: SettingsSnapshot.DEFAULT_LOCAL_MODEL,
        gimbalAddress = gimbal.getString("address", PhilipsGimbalController.DEFAULT_ADDRESS)
            ?: PhilipsGimbalController.DEFAULT_ADDRESS,
        gimbalChannel = gimbal.getString("channel", "FAST") ?: "FAST",
        gimbalSoftMinDeg = gimbal.getFloat("softMinDeg", -90f).toDouble(),
        gimbalSoftMaxDeg = gimbal.getFloat("softMaxDeg", 90f).toDouble(),
        triggerIdleCooldownMs = autonomy.getInt("idleCooldownMs", 25_000),
        triggerPerceptionCooldownMs = autonomy.getInt("perceptionCooldownMs", 4_000),
        flightRecorderEnabled = autonomy.getBoolean("flightRecorder", true),
        espEndpoint = esp.getString("endpoint", "") ?: "",
        espTokenPresent = !espToken.isNullOrBlank(),
        espTokenMasked = SettingsCatalog.maskEspToken(espToken),
        espAutoReconnect = esp.getBoolean("autoReconnect", true),
        // Match EspWifiClient.restoreAuthorized(): an endpoint/token saved by a pairing is not
        // authorization on its own, so the auto-connect switch defaults off until a pairing sets it.
        espAutoConnect = esp.getBoolean("autoConnect", false),
        hostEnabled = host.getBoolean("enabled", false),
        hostTokenPresent = (host.getString("tokens", "") ?: "").isNotBlank(),
        cameraEnabled = console.getBoolean("cameraEnabled", true),
    )
    }

    override fun write(snapshot: SettingsSnapshot, keys: Set<String>) {
        if (SettingsCatalog.KEY_CLOUD_BASE_URL in keys || SettingsCatalog.KEY_CLOUD_MODEL in keys ||
            SettingsCatalog.KEY_CLOUD_TIMEOUT in keys || SettingsCatalog.KEY_CLOUD_FALLBACK in keys ||
            SettingsCatalog.KEY_INFERENCE_MODE in keys) {
            cloud.edit().apply {
                if (SettingsCatalog.KEY_CLOUD_BASE_URL in keys) putString("baseUrl", snapshot.cloudBaseUrl)
                if (SettingsCatalog.KEY_CLOUD_MODEL in keys) putString("model", snapshot.cloudModel)
                if (SettingsCatalog.KEY_CLOUD_TIMEOUT in keys) putInt("timeoutSeconds", snapshot.cloudTimeoutSeconds)
                if (SettingsCatalog.KEY_CLOUD_FALLBACK in keys) putBoolean("fallback", snapshot.cloudFallback)
                if (SettingsCatalog.KEY_INFERENCE_MODE in keys) putString("mode", snapshot.inferenceMode)
            }.apply()
        }
        if (SettingsCatalog.KEY_LOCAL_MODEL in keys) {
            local.edit().putString("gguf", snapshot.localModel).apply()
        }
        if (keys.any { it.startsWith("gimbal.") }) {
            gimbal.edit().apply {
                if (SettingsCatalog.KEY_GIMBAL_ADDRESS in keys) putString("address", snapshot.gimbalAddress)
                if (SettingsCatalog.KEY_GIMBAL_CHANNEL in keys) putString("channel", snapshot.gimbalChannel)
                if (SettingsCatalog.KEY_GIMBAL_SOFT_MIN in keys) putFloat("softMinDeg", snapshot.gimbalSoftMinDeg.toFloat())
                if (SettingsCatalog.KEY_GIMBAL_SOFT_MAX in keys) putFloat("softMaxDeg", snapshot.gimbalSoftMaxDeg.toFloat())
            }.apply()
        }
        if (SettingsCatalog.KEY_IDLE_COOLDOWN in keys || SettingsCatalog.KEY_PERCEPTION_COOLDOWN in keys ||
            SettingsCatalog.KEY_FLIGHT_RECORDER in keys) {
            autonomy.edit().apply {
                if (SettingsCatalog.KEY_IDLE_COOLDOWN in keys) putInt("idleCooldownMs", snapshot.triggerIdleCooldownMs)
                if (SettingsCatalog.KEY_PERCEPTION_COOLDOWN in keys) putInt("perceptionCooldownMs", snapshot.triggerPerceptionCooldownMs)
                if (SettingsCatalog.KEY_FLIGHT_RECORDER in keys) putBoolean("flightRecorder", snapshot.flightRecorderEnabled)
            }.apply()
        }
        if (SettingsCatalog.KEY_ESP_ENDPOINT in keys) {
            esp.edit().putString("endpoint", snapshot.espEndpoint.removePrefix("http://")).apply()
        }
        if (SettingsCatalog.KEY_ESP_AUTO_RECONNECT in keys || SettingsCatalog.KEY_ESP_AUTO_CONNECT in keys) {
            // One edit, one commit: two separate apply() calls could land a state where auto-connect
            // hides a straight connection attempt behind a still-disabled reconnect.
            esp.edit().apply {
                if (SettingsCatalog.KEY_ESP_AUTO_RECONNECT in keys) putBoolean("autoReconnect", snapshot.espAutoReconnect)
                if (SettingsCatalog.KEY_ESP_AUTO_CONNECT in keys) putBoolean("autoConnect", snapshot.espAutoConnect)
            }.apply()
        }
        if (SettingsCatalog.KEY_HOST_ENABLED in keys) {
            host.edit().putBoolean("enabled", snapshot.hostEnabled).apply()
        }
    }

    override fun secretFingerprint(key: String): String? = when (key) {
        SettingsCatalog.KEY_CLOUD_API_KEY -> runCatching { CloudEndpoint.maskKey(keys.read()) }.getOrNull()
        SettingsCatalog.KEY_ESP_TOKEN -> runCatching { SettingsCatalog.maskEspToken(espTokens.read()) }.getOrNull()
        else -> null
    }

    override fun writeSecret(key: String, value: String): Boolean = when (key) {
        SettingsCatalog.KEY_CLOUD_API_KEY -> runCatching { keys.save(value); true }.getOrDefault(false)
        SettingsCatalog.KEY_ESP_TOKEN -> runCatching { espTokens.save(value); true }.getOrDefault(false)
        else -> false
    }

    override fun forgetSecret(key: String): Boolean = when (key) {
        SettingsCatalog.KEY_CLOUD_API_KEY -> runCatching { keys.forget(); true }.getOrDefault(false)
        SettingsCatalog.KEY_ESP_TOKEN -> runCatching { espTokens.forget(); true }.getOrDefault(false)
        else -> false
    }
}
