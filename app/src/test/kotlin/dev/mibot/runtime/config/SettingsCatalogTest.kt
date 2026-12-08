package dev.mibot.runtime.config

import dev.mibot.core.brain.CloudEndpoint
import dev.mibot.host.remoteconfig.ConfigField
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 设置清单本身的行为：四组必须齐全、地址归一化、只读项拒绝、秘密字段不出现明文。
 *
 * 断言"没有遗漏"的方式：清单里的键集合与文档列出的键集合完全一致（多一个少一个都失败）。
 */
class SettingsCatalogTest {

    private fun keys(groups: List<dev.mibot.host.remoteconfig.ConfigGroup>): List<String> =
        groups.flatMap { g -> g.fields.map { it.key } }

    private fun field(key: String, s: SettingsSnapshot = SettingsSnapshot()) =
        SettingsCatalog.groups(s).flatMap { it.fields }.firstOrNull { it.key == key }
            ?: error("missing field $key")

    @Test
    fun `all four required groups are present`() {
        val groups = SettingsCatalog.groups(SettingsSnapshot())
        assertEquals(
            listOf("brain", "local", "gimbal", "autonomy", "readonly"),
            groups.map { it.id },
        )
        assertEquals("大脑与云端模型", groups.first().title)
    }

    @Test
    fun `every documented setting has a field and nothing is silently dropped`() {
        val expected = setOf(
            // 大脑与云端模型
            SettingsCatalog.KEY_INFERENCE_MODE, SettingsCatalog.KEY_CLOUD_BASE_URL,
            SettingsCatalog.KEY_CLOUD_MODEL, SettingsCatalog.KEY_CLOUD_API_KEY,
            SettingsCatalog.KEY_CLOUD_TIMEOUT, SettingsCatalog.KEY_CLOUD_FALLBACK,
            // 本地模型
            SettingsCatalog.KEY_LOCAL_MODEL, "local.temperature", "local.contextLength", "local.endpoint",
            // 云台
            SettingsCatalog.KEY_GIMBAL_ADDRESS, SettingsCatalog.KEY_GIMBAL_CHANNEL,
            SettingsCatalog.KEY_GIMBAL_SOFT_MIN, SettingsCatalog.KEY_GIMBAL_SOFT_MAX,
            SettingsCatalog.KEY_GIMBAL_YAW, "gimbal.recenter", "gimbal.zero",
            // 自主调度与调试
            SettingsCatalog.KEY_IDLE_COOLDOWN, SettingsCatalog.KEY_PERCEPTION_COOLDOWN,
            SettingsCatalog.KEY_FLIGHT_RECORDER, SettingsCatalog.KEY_ESP_ENDPOINT,
            SettingsCatalog.KEY_ESP_TOKEN, SettingsCatalog.KEY_ESP_AUTO_RECONNECT,
            SettingsCatalog.KEY_ESP_AUTO_CONNECT, SettingsCatalog.KEY_HOST_ENABLED,
            "host.port", "host.token",
            // 未接线的既有项，必须列名并标"未实现"
            SettingsCatalog.KEY_CAMERA_ENABLED, "motor.pwm", "motor.max", "motor.min",
            "motor.invertLeft", "motor.invertRight", "body.simulation", "depth.model", "voice.asr",
        )
        assertEquals(expected, keys(SettingsCatalog.groups(SettingsSnapshot())).toSet())
    }

    @Test
    fun `readonly unmapped items say they are not implemented`() {
        val readonly = SettingsCatalog.groups(SettingsSnapshot()).first { it.id == "readonly" }
        assertEquals(9, readonly.fields.size)
        // 相机开关是可读可写的既有项，但页面暂不接线；其余全部只读并注明未实现。
        assertTrue(readonly.fields.all { it.help!!.contains("未实现") || it.help!!.contains("暂不接线") })
        assertEquals("toggle", readonly.fields.first { it.key == SettingsCatalog.KEY_CAMERA_ENABLED }.type)
        assertTrue(readonly.fields.filter { it.key != SettingsCatalog.KEY_CAMERA_ENABLED }
            .all { it.type == "readonly" && it.help!!.contains("未实现") })
        assertEquals("motor.pwm", readonly.fields.first { it.key.startsWith("motor.") }.key)
    }

    @Test
    fun `every field type is one the config page can render`() {
        // 配网页只认这七种；`bool` / `enum` 这类内部叫法不会渲染，等于把设置藏起来。
        val allowed = setOf("text", "password", "number", "select", "toggle", "readonly", "action")
        val all = SettingsCatalog.groups(SettingsSnapshot()).flatMap { it.fields }
        assertTrue(all.map { "${it.key}=${it.type}" }.toString(), all.all { it.type in allowed })
        assertEquals(allowed, all.map { it.type }.toSet())
    }

    @Test
    fun `toggle fields and the action fields carry the shapes the page expects`() {
        val all = SettingsCatalog.groups(SettingsSnapshot()).flatMap { it.fields }
        // 开关按 JSON 布尔输出（由服务器转成 true/false），值本身仍是字符串 "true"/"false"。
        assertTrue(all.filter { it.type == "toggle" }.all { it.value == "true" || it.value == "false" })

        val recenter = field("gimbal.recenter")
        val zero = field("gimbal.zero")
        assertEquals("action", recenter.type)
        val entry = recenter.actions!!.single()
        assertEquals("recenter", entry.key)
        assertEquals("/api/gimbal/recenter", entry.endpoint)
        assertEquals("POST", entry.method)
        assertEquals("/api/gimbal/zero", zero.actions!!.single().endpoint)
        // 其余字段不带 actions，页面才不会凭空多出按钮。
        assertTrue(all.filter { it.type != "action" }.all { it.actions == null })
    }

    @Test
    fun `secrets are password fields, never plain text`() {
        assertTrue(SettingsCatalog.SECRET_KEYS.isNotEmpty())
        val all = SettingsCatalog.groups(SettingsSnapshot()).flatMap { it.fields }
        all.filter { it.secret && it.type != "readonly" }.forEach {
            assertEquals(it.key, "password", it.type)
        }
        // Host Token 由 Host 服务生成，页面只读展示密文，不给输入框。
        assertEquals("readonly", field("host.token").type)
    }

    @Test
    fun `the api key field is secret and never carries a plaintext value`() {
        val s = SettingsSnapshot().copy(cloudKeyMasked = "sk-***1234", cloudKeyPresent = true)
        val field = field(SettingsCatalog.KEY_CLOUD_API_KEY, s)
        assertTrue(field.secret)
        assertEquals("", field.value)
        assertEquals("sk-***1234", field.maskedValue)
        assertTrue(field.hasValue)
    }

    @Test
    fun `esp auto connect is off in the default snapshot`() {
        // B6a-05: the catalog's default, the prefs reader and EspWifiClient.restoreAuthorized()
        // must agree that an unpaired host does not auto-connect.
        assertFalse(SettingsSnapshot().espAutoConnect)
        val autoConnect = field(SettingsCatalog.KEY_ESP_AUTO_CONNECT)
        assertEquals("toggle", autoConnect.type)
        assertEquals("false", autoConnect.value)
    }

    @Test
    fun `an absent key is reported as absent rather than as an empty string`() {
        val field = field(SettingsCatalog.KEY_CLOUD_API_KEY, SettingsSnapshot())
        assertNull(field.maskedValue)
        assertFalse(field.hasValue)
    }

    @Test
    fun `the gimbal group exposes the quick actions and the readonly yaw`() {
        val gimbal = SettingsCatalog.groups(SettingsSnapshot().copy(gimbalYawDeg = 42.5)).first { it.id == "gimbal" }
        assertEquals("action", gimbal.fields.first { it.key == "gimbal.recenter" }.type)
        assertEquals("action", gimbal.fields.first { it.key == "gimbal.zero" }.type)
        assertEquals("42.5", gimbal.fields.first { it.key == SettingsCatalog.KEY_GIMBAL_YAW }.value)
    }

    @Test
    fun `base url normalization folds the pasted shapes into one base each`() {
        fun ok(raw: String) = CloudEndpoint.normalize(raw) as CloudEndpoint.Normalized.Ok
        // 六项任务书用例：带/不带 /v1、末尾斜杠、完整 /chat/completions、ip:port、非 http 拒绝。
        assertEquals("https://x.example/v1", ok("https://x.example/v1").baseUrl)
        assertEquals("https://x.example/v1", ok("https://x.example/v1/").baseUrl)
        assertEquals("https://x.example", ok("https://x.example").baseUrl)
        assertEquals("https://x.example/v1", ok("https://x.example/v1/chat/completions").baseUrl)
        assertEquals("http://192.168.1.5:8080", ok("http://192.168.1.5:8080").baseUrl)
        // /v1 与其带斜杠、完整路径三个写法归一后必须是同一个请求地址，不能出现 /v1/v1。
        val chat = listOf("https://x.example/v1", "https://x.example/v1/", "https://x.example/v1/chat/completions")
            .map { ok(it).chatUrl }.toSet()
        assertEquals(setOf("https://x.example/v1/chat/completions"), chat)
        assertTrue(CloudEndpoint.normalize("ftp://x.example/v1") is CloudEndpoint.Normalized.Invalid)
        assertTrue(CloudEndpoint.normalize("   ") is CloudEndpoint.Normalized.Invalid)
    }

    @Test
    fun `a non http base url is refused with a readable reason`() {
        val result = SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_CLOUD_BASE_URL to "ftp://other.invalid/v1"))
        assertTrue(result.changed.isEmpty())
        assertTrue(result.errors.single().contains("地址无效"))
        assertTrue(result.errors.single().contains("SCHEME_NOT_HTTP"))
    }

    @Test
    fun `saving a base url stores the normalized form not the pasted text`() {
        val result = SettingsCatalog.apply(SettingsSnapshot(), mapOf(
            SettingsCatalog.KEY_CLOUD_BASE_URL to "https://x.example/v1/chat/completions",
        ))
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_BASE_URL), result.changed)
        assertEquals("https://x.example/v1", result.snapshot.cloudBaseUrl)
    }

    @Test
    fun `any well formed model id is accepted while garbage is refused`() {
        val ok = SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_CLOUD_MODEL to "gpt-6-terra"))
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_MODEL), ok.changed)
        val blank = SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_CLOUD_MODEL to "  "))
        assertTrue(blank.errors.single().contains("模型 ID"))
    }

    @Test
    fun `the timeout must stay between three and sixty seconds`() {
        assertTrue(SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_CLOUD_TIMEOUT to "2")).errors.isNotEmpty())
        assertTrue(SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_CLOUD_TIMEOUT to "61")).errors.isNotEmpty())
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_TIMEOUT),
            SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_CLOUD_TIMEOUT to "30")).changed)
    }

    @Test
    fun `readonly keys are refused with a reason that names them`() {
        val result = SettingsCatalog.apply(SettingsSnapshot(), mapOf(
            "gimbal.recenter" to "1", "motor.pwm" to "99", "gimbal.yawDeg" to "0",
        ))
        assertTrue(result.changed.isEmpty())
        assertEquals(3, result.errors.size)
        assertTrue(result.errors.all { it.contains("只读") })
    }

    @Test
    fun `an unknown key is reported rather than ignored`() {
        val result = SettingsCatalog.apply(SettingsSnapshot(), mapOf("cloud.secretBackdoor" to "1"))
        assertTrue(result.errors.single().contains("未知设置项"))
    }

    @Test
    fun `secrets sent to the plain apply path are refused`() {
        val result = SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_CLOUD_API_KEY to "sk-abc"))
        assertTrue(result.errors.single().contains("秘密字段"))
    }

    @Test
    fun `soft limits must stay ordered and each inside plus minus 179`() {
        val inverted = SettingsCatalog.apply(SettingsSnapshot(), mapOf(
            SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "45", SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "-45"))
        assertTrue(inverted.errors.isNotEmpty())
        val ok = SettingsCatalog.apply(SettingsSnapshot(), mapOf(
            SettingsCatalog.KEY_GIMBAL_SOFT_MIN to "-45", SettingsCatalog.KEY_GIMBAL_SOFT_MAX to "45"))
        assertEquals(setOf(SettingsCatalog.KEY_GIMBAL_SOFT_MIN, SettingsCatalog.KEY_GIMBAL_SOFT_MAX),
            ok.changed.toSet())
    }

    @Test
    fun `gimbal address must be a mac and is normalized to upper case`() {
        val ok = SettingsCatalog.apply(SettingsSnapshot(), mapOf(
            SettingsCatalog.KEY_GIMBAL_ADDRESS to "fc:58:fa:3e:2d:dd"))
        assertEquals("FC:58:FA:3E:2D:DD", ok.snapshot.gimbalAddress)
        val bad = SettingsCatalog.apply(SettingsSnapshot(), mapOf(SettingsCatalog.KEY_GIMBAL_ADDRESS to "FC:58"))
        assertTrue(bad.errors.isNotEmpty())
    }

    @Test
    fun `cooldowns keep their scheduler bands`() {
        assertTrue(SettingsCatalog.apply(SettingsSnapshot(),
            mapOf(SettingsCatalog.KEY_IDLE_COOLDOWN to "5000")).errors.isNotEmpty())
        assertTrue(SettingsCatalog.apply(SettingsSnapshot(),
            mapOf(SettingsCatalog.KEY_PERCEPTION_COOLDOWN to "1000")).errors.isNotEmpty())
    }

    @Test
    fun `local model must be one of the accepted gguf files`() {
        val ok = SettingsCatalog.apply(SettingsSnapshot(), mapOf(
            SettingsCatalog.KEY_LOCAL_MODEL to "mibot-qwen3-1.7b-v2-q4_k_m.gguf"))
        assertEquals(listOf(SettingsCatalog.KEY_LOCAL_MODEL), ok.changed)
        assertTrue(SettingsCatalog.apply(SettingsSnapshot(), mapOf(
            SettingsCatalog.KEY_LOCAL_MODEL to "custom.gguf")).errors.isNotEmpty())
    }
}
