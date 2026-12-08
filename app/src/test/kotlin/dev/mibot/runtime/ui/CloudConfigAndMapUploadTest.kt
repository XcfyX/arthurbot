package dev.mibot.runtime.ui

import dev.mibot.core.brain.CloudEndpoint
import dev.mibot.runtime.config.ConfigState
import dev.mibot.runtime.config.ConfigStore
import dev.mibot.runtime.config.SettingsCatalog
import dev.mibot.runtime.config.SettingsSnapshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

class CloudConfigAndMapUploadTest {

    @Test
    fun `B6a-12 cloud key status label never renders literal null when absent`() {
        assertEquals("密钥状态：未保存", cloudKeyStatusLabel(keyPresent = false, keyMasked = null))
        assertEquals("密钥状态：未保存", cloudKeyStatusLabel(keyPresent = false, keyMasked = "   "))
        assertEquals("密钥状态：已保存", cloudKeyStatusLabel(keyPresent = true, keyMasked = null))
        assertEquals(
            "密钥状态：已保存（sk-***1234）",
            cloudKeyStatusLabel(keyPresent = true, keyMasked = "sk-***1234"),
        )
    }

    @Test
    fun `B6a-17 readBoundedBytes accepts payloads up to the limit and rejects oversized streams early`() {
        val exact = ByteArray(1024) { (it % 127).toByte() }
        val ok = readBoundedBytes(ByteArrayInputStream(exact), maxBytes = 1024, chunkSize = 256)
        assertTrue(ok is BoundedReadResult.Ok)
        assertArrayEquals(exact, (ok as BoundedReadResult.Ok).bytes)

        // 模拟超限大流：读取超过 maxBytes 后必须立即中止，不得尝试读完整流引发 OOM
        var readsIssued = 0
        val endless = object : InputStream() {
            override fun read(): Int = 1
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                readsIssued++
                java.util.Arrays.fill(b, off, off + len, 1.toByte())
                return len
            }
        }
        val rejected = readBoundedBytes(endless, maxBytes = 4096, chunkSize = 1024)
        assertTrue(rejected is BoundedReadResult.TooLarge)
        assertEquals(4096, (rejected as BoundedReadResult.TooLarge).limitBytes)
        assertTrue("should stop immediately once limit exceeded, reads=$readsIssued", readsIssued <= 5)

        val broken = object : InputStream() {
            override fun read(): Int = throw IOException("storage error")
        }
        val failed = readBoundedBytes(broken, maxBytes = 1024)
        assertTrue(failed is BoundedReadResult.Failed)
    }

    @Test
    fun `B6a-17 map upload limit stays strictly below MapFileCodec decompressed cap`() {
        assertTrue(MAX_MAP_UPLOAD_BYTES > 16_000_000)
        assertTrue(MAX_MAP_UPLOAD_BYTES.toLong() < dev.mibot.core.navigation.mapping.MapFileCodec.MAX_DECOMPRESSED_BYTES)
    }

    @Test
    fun `B6a-22 single ConfigState write path keeps key fingerprint reactive across rotation and deletion`() {
        val secrets = mutableMapOf<String, String>()
        var stored = SettingsSnapshot()
        val store = object : ConfigStore {
            override fun read(): SettingsSnapshot {
                val key = secrets[SettingsCatalog.KEY_CLOUD_API_KEY]
                return stored.copy(
                    cloudKeyPresent = !key.isNullOrBlank(),
                    cloudKeyMasked = CloudEndpoint.maskKey(key),
                )
            }
            override fun write(snapshot: SettingsSnapshot, keys: Set<String>) { stored = snapshot }
            override fun secretFingerprint(key: String): String? =
                secrets[key]?.let { CloudEndpoint.maskKey(it) }
            override fun writeSecret(key: String, value: String): Boolean {
                if (key != SettingsCatalog.KEY_CLOUD_API_KEY) return false
                secrets[key] = value
                return true
            }
            override fun forgetSecret(key: String): Boolean {
                if (key != SettingsCatalog.KEY_CLOUD_API_KEY) return false
                secrets.remove(key)
                return true
            }
        }
        val runtimeSnapshots = mutableListOf<SettingsSnapshot>()
        val state = ConfigState(store, applyRuntime = { snap, _ -> runtimeSnapshots += snap })

        assertEquals("密钥状态：未保存", cloudKeyStatusLabel(state.state.value.cloudKeyPresent, state.state.value.cloudKeyMasked))

        val save1 = state.apply(
            mapOf(
                SettingsCatalog.KEY_CLOUD_BASE_URL to "https://api.example.com/v1/",
                SettingsCatalog.KEY_CLOUD_MODEL to "deepseek-chat",
                SettingsCatalog.KEY_CLOUD_API_KEY to "sk-first-secret-1111",
                SettingsCatalog.KEY_INFERENCE_MODE to "AUTO",
            ),
        )
        assertTrue(save1.errors.isEmpty())
        assertEquals("密钥状态：已保存（sk-***1111）", cloudKeyStatusLabel(state.state.value.cloudKeyPresent, state.state.value.cloudKeyMasked))
        assertEquals("AUTO", state.state.value.inferenceMode)

        // 更换密钥时 cloudKeyPresent 保持 true，响应式快照流仍须推送新指纹
        val save2 = state.apply(mapOf(SettingsCatalog.KEY_CLOUD_API_KEY to "sk-second-secret-9999"))
        assertTrue(save2.errors.isEmpty())
        assertTrue(state.state.value.cloudKeyPresent)
        assertEquals("密钥状态：已保存（sk-***9999）", cloudKeyStatusLabel(state.state.value.cloudKeyPresent, state.state.value.cloudKeyMasked))

        // 删除密钥经同一写路径收敛，状态流立即更新为未保存
        val forgot = state.forgetSecret(SettingsCatalog.KEY_CLOUD_API_KEY)
        assertTrue(forgot.errors.isEmpty())
        assertFalse(state.state.value.cloudKeyPresent)
        assertEquals("密钥状态：未保存", cloudKeyStatusLabel(state.state.value.cloudKeyPresent, state.state.value.cloudKeyMasked))
        assertEquals(3, runtimeSnapshots.size)
    }

    @Test
    fun `B6a-16 ConfigState zero propagates refusal when gimbal is rotating`() {
        var rotating = true
        var yaw = 35.0
        val store = object : ConfigStore {
            var stored = SettingsSnapshot()
            override fun read(): SettingsSnapshot = stored
            override fun write(snapshot: SettingsSnapshot, keys: Set<String>) { stored = snapshot }
            override fun secretFingerprint(key: String): String? = null
            override fun writeSecret(key: String, value: String): Boolean = false
            override fun forgetSecret(key: String): Boolean = false
        }
        val state = ConfigState(
            store = store,
            zeroGimbal = {
                if (rotating) dev.mibot.host.remoteconfig.GimbalJson(false, yaw, "云台转动中，无法设当前为零点")
                else {
                    yaw = 0.0
                    dev.mibot.host.remoteconfig.GimbalJson(true, yaw, "已把当前角度设为零点")
                }
            },
            yawDeg = { yaw },
        )

        val refused = state.zero()
        assertFalse(refused.ok)
        assertEquals(35.0, refused.yawDeg, 0.0001)

        rotating = false
        val ok = state.zero()
        assertTrue(ok.ok)
        assertEquals(0.0, ok.yawDeg, 0.0001)
    }
}
