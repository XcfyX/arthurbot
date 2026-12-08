package dev.mibot.runtime.config

import dev.mibot.core.brain.CloudEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "保存并生效"的语义：写入持久层 → 立刻从持久层回读 → 运行时热更新被调用 → 页面读到新值。
 *
 * 这里用内存 Store 代替 SharedPreferences/Keystore，因此不需要真机就能证明"不需要重启 App"。
 */
class ConfigStateTest {

    /** 内存版持久层：写进去立刻能读出来，回读路径与 App 侧实现一致。 */
    private class MemoryStore(initial: SettingsSnapshot = SettingsSnapshot()) : ConfigStore {
        var stored = initial
        var secrets: MutableMap<String, String> = mutableMapOf()
        val writes = mutableListOf<Set<String>>()
        override fun read(): SettingsSnapshot = stored.copy(cloudKeyPresent = secrets.containsKey(SettingsCatalog.KEY_CLOUD_API_KEY))
        override fun write(snapshot: SettingsSnapshot, keys: Set<String>) {
            writes += keys
            stored = snapshot
        }
        override fun secretFingerprint(key: String): String? = secrets[key]?.let { CloudEndpoint.maskKey(it) }
        override fun writeSecret(key: String, value: String): Boolean {
            if (key != SettingsCatalog.KEY_CLOUD_API_KEY) return false
            secrets[key] = value
            return true
        }
        override fun forgetSecret(key: String): Boolean = secrets.remove(key) != null
    }

    private class Harness {
        val store = MemoryStore()
        var lastApplied: Pair<SettingsSnapshot, Set<String>>? = null
        var recenterCalls = 0
        var zeroCalls = 0
        var yaw = 0.0
        val logs = mutableListOf<String>()
        val state = ConfigState(
            store = store,
            applyRuntime = { snapshot, keys -> lastApplied = snapshot to keys },
            recenterGimbal = { recenterCalls++; dev.mibot.host.remoteconfig.GimbalJson(true, yaw, "回中已下发") },
            zeroGimbal = { zeroCalls++; yaw = 0.0; dev.mibot.host.remoteconfig.GimbalJson(true, 0.0, "已设为零点") },
            yawDeg = { yaw },
            log = { logs += it },
        )
    }

    @Test
    fun `a saved value is readable immediately without any restart`() {
        val h = Harness()
        val result = h.state.apply(mapOf(SettingsCatalog.KEY_CLOUD_MODEL to "gpt-6-terra"))
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_MODEL), result.changed)
        assertTrue(result.errors.isEmpty())
        // Three checkpoints: the returned snapshot, the cached snapshot, and a fresh read from the store.
        assertEquals("gpt-6-terra", result.snapshot.cloudModel)
        assertEquals("gpt-6-terra", h.state.snapshot().cloudModel)
        assertEquals("gpt-6-terra", h.store.read().cloudModel)
    }

    @Test
    fun `the runtime hook sees the persisted value not the submitted text`() {
        val h = Harness()
        h.state.apply(mapOf(SettingsCatalog.KEY_CLOUD_BASE_URL to "https://x.example/v1/chat/completions"))
        val (snapshot, keys) = h.lastApplied!!
        assertEquals("https://x.example/v1", snapshot.cloudBaseUrl) // normalized before the hook
        assertEquals(setOf(SettingsCatalog.KEY_CLOUD_BASE_URL), keys)
    }

    @Test
    fun `an empty secret keeps the previous key and is not counted as a change`() {
        val h = Harness()
        h.store.writeSecret(SettingsCatalog.KEY_CLOUD_API_KEY, "sk-abcdefghijkl")
        val result = h.state.apply(mapOf(SettingsCatalog.KEY_CLOUD_API_KEY to "   "))
        assertTrue(result.changed.isEmpty())
        assertEquals("sk-abcdefghijkl", h.store.secrets[SettingsCatalog.KEY_CLOUD_API_KEY])
    }

    @Test
    fun `a non empty secret overwrites and is reported as changed`() {
        val h = Harness()
        h.store.writeSecret(SettingsCatalog.KEY_CLOUD_API_KEY, "sk-old-1234567890")
        val result = h.state.apply(mapOf(SettingsCatalog.KEY_CLOUD_API_KEY to "sk-new-abcdefghijk"))
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_API_KEY), result.changed)
        assertEquals("sk-new-abcdefghijk", h.store.secrets[SettingsCatalog.KEY_CLOUD_API_KEY])
        assertTrue(result.snapshot.cloudKeyPresent)
        // Only the fingerprint ever reaches the snapshot.
        assertEquals("sk-***hijk", CloudEndpoint.maskKey(h.store.secrets[SettingsCatalog.KEY_CLOUD_API_KEY]))
        assertFalse(result.snapshot.toString().contains("sk-new-abcdefghijk"))
    }

    @Test
    fun `a partial failure still saves the valid keys and reports the bad one`() {
        val h = Harness()
        val result = h.state.apply(mapOf(
            SettingsCatalog.KEY_CLOUD_MODEL to "gpt-6-terra",
            SettingsCatalog.KEY_CLOUD_TIMEOUT to "999",
        ))
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_MODEL), result.changed)
        assertEquals(1, result.errors.size)
        assertEquals("gpt-6-terra", h.state.snapshot().cloudModel)
    }

    @Test
    fun `an all invalid batch writes nothing and calls no runtime hook`() {
        val h = Harness()
        val result = h.state.apply(mapOf(SettingsCatalog.KEY_CLOUD_TIMEOUT to "999"))
        assertTrue(result.changed.isEmpty())
        assertTrue(h.store.writes.isEmpty())
        assertEquals(null, h.lastApplied)
    }

    @Test
    fun `the refresh path exposes the live gimbal yaw without persisting it`() {
        val h = Harness()
        h.yaw = 33.0
        assertEquals(33.0, h.state.refresh().gimbalYawDeg, 0.0001)
        assertTrue(h.store.writes.isEmpty())
    }

    @Test
    fun `recenter and zero reach the gimbal actions not the config writer`() {
        val h = Harness()
        h.yaw = 45.0
        val recenter = h.state.recenter()
        assertTrue(recenter.ok)
        assertEquals(1, h.recenterCalls)
        assertEquals(0, h.zeroCalls)
        assertTrue(h.store.writes.isEmpty())

        val zero = h.state.zero()
        assertTrue(zero.ok)
        assertEquals(0.0, zero.yawDeg, 0.0001)
        assertEquals(1, h.zeroCalls)
    }

    @Test
    fun `a throwing gimbal action degrades to a failed result instead of crashing`() {
        val state = ConfigState(
            store = MemoryStore(),
            recenterGimbal = { throw IllegalStateException("ble down") },
            zeroGimbal = { throw IllegalStateException("ble down") },
        )
        val recenter = state.recenter()
        assertFalse(recenter.ok)
        assertTrue(recenter.message.contains("云台不可用"))
        assertFalse(state.zero().ok)
    }

    @Test
    fun `a throwing runtime hook does not lose the persisted value`() {
        val h = Harness()
        val state = ConfigState(h.store, applyRuntime = { _, _ -> throw RuntimeException("runtime blew up") })
        val result = state.apply(mapOf(SettingsCatalog.KEY_CLOUD_MODEL to "gpt-6-terra"))
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_MODEL), result.changed)
        assertEquals("gpt-6-terra", h.store.read().cloudModel)
    }
}
