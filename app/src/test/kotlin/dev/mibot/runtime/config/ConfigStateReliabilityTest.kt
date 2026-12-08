package dev.mibot.runtime.config

import dev.mibot.core.brain.CloudEndpoint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigStateReliabilityTest {

    private class MemoryStore(var stored: SettingsSnapshot = SettingsSnapshot()) : ConfigStore {
        val secrets = mutableMapOf<String, String>()
        var failWrite = false

        override fun read(): SettingsSnapshot {
            val apiKey = secrets[SettingsCatalog.KEY_CLOUD_API_KEY]
            return stored.copy(
                cloudKeyPresent = !apiKey.isNullOrBlank(),
                cloudKeyMasked = CloudEndpoint.maskKey(apiKey),
            )
        }

        override fun write(snapshot: SettingsSnapshot, keys: Set<String>) {
            if (failWrite) throw IllegalStateException("disk full")
            stored = snapshot
        }

        override fun secretFingerprint(key: String): String? =
            secrets[key]?.let { CloudEndpoint.maskKey(it) }

        override fun writeSecret(key: String, value: String): Boolean {
            if (key !in SettingsCatalog.SECRET_KEYS) return false
            secrets[key] = value
            return true
        }

        override fun forgetSecret(key: String): Boolean {
            if (key !in SettingsCatalog.SECRET_KEYS) return false
            secrets.remove(key)
            return true
        }
    }

    @Test
    fun `B6a-11 refresh rereads persisted store and publishes to state flow`() {
        val store = MemoryStore()
        var yaw = 12.5
        val state = ConfigState(store, yawDeg = { yaw })

        // 模拟外部路径（如密钥删除或直接落盘）修改了持久层
        store.stored = store.stored.copy(cloudModel = "deepseek-chat")
        store.secrets[SettingsCatalog.KEY_CLOUD_API_KEY] = "sk-external-12345678"

        val refreshed = state.refresh()
        assertEquals("deepseek-chat", refreshed.cloudModel)
        assertTrue(refreshed.cloudKeyPresent)
        assertEquals("sk-***5678", refreshed.cloudKeyMasked)
        assertEquals(12.5, refreshed.gimbalYawDeg, 0.0001)
        assertEquals(refreshed, state.state.value)
        assertEquals(refreshed, state.snapshot())
    }

    @Test
    fun `B6a-11 apply reports runtime apply failure in errors instead of swallowing it`() {
        val store = MemoryStore()
        val state = ConfigState(
            store = store,
            applyRuntime = { _, _ -> throw IllegalStateException("provider rebuild failed") },
        )

        val result = state.apply(mapOf(SettingsCatalog.KEY_CLOUD_MODEL to "gpt-6-terra"))
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_MODEL), result.changed)
        assertEquals("gpt-6-terra", store.read().cloudModel)
        assertFalse(result.errors.isEmpty())
        assertTrue(result.errors.single().contains("IllegalStateException"))
    }

    @Test
    fun `B6a-11 apply reports store write failure and preserves persisted truth`() {
        val store = MemoryStore().apply { failWrite = true }
        var runtimeCalls = 0
        val state = ConfigState(store, applyRuntime = { _, _ -> runtimeCalls++ })

        val result = state.apply(mapOf(SettingsCatalog.KEY_CLOUD_MODEL to "gpt-6-terra"))
        assertTrue(result.errors.any { it.contains("IllegalStateException") })
        assertEquals(0, runtimeCalls)
        assertEquals(SettingsSnapshot().cloudModel, state.state.value.cloudModel)
    }

    @Test
    fun `B6a-12 and B6a-22 state flow reacts to saving and forgetting cloud api key`() {
        val store = MemoryStore()
        val appliedKeys = mutableListOf<Set<String>>()
        val state = ConfigState(store, applyRuntime = { _, keys -> appliedKeys += keys })

        assertFalse(state.state.value.cloudKeyPresent)
        assertNull(state.state.value.cloudKeyMasked)

        val saved = state.apply(mapOf(SettingsCatalog.KEY_CLOUD_API_KEY to "sk-first-key-1111"))
        assertTrue(saved.errors.isEmpty())
        assertTrue(state.state.value.cloudKeyPresent)
        assertEquals("sk-***1111", state.state.value.cloudKeyMasked)

        val rotated = state.apply(mapOf(SettingsCatalog.KEY_CLOUD_API_KEY to "sk-second-key-2222"))
        assertTrue(rotated.errors.isEmpty())
        assertEquals("sk-***2222", state.state.value.cloudKeyMasked)

        val forgotten = state.forgetSecret(SettingsCatalog.KEY_CLOUD_API_KEY)
        assertTrue(forgotten.errors.isEmpty())
        assertEquals(listOf(SettingsCatalog.KEY_CLOUD_API_KEY), forgotten.changed)
        assertFalse(state.state.value.cloudKeyPresent)
        assertNull(state.state.value.cloudKeyMasked)
        assertEquals(3, appliedKeys.size)
    }

    @Test
    fun `B6a-11 apply reads latest store before merging so out of band changes are not clobbered`() {
        val store = MemoryStore()
        val state = ConfigState(store)

        store.stored = store.stored.copy(espEndpoint = "192.168.1.9:80")
        val result = state.apply(mapOf(SettingsCatalog.KEY_CLOUD_MODEL to "gpt-6-terra"))
        assertTrue(result.errors.isEmpty())
        assertEquals("192.168.1.9:80", state.state.value.espEndpoint)
        assertEquals("gpt-6-terra", state.state.value.cloudModel)
    }

    @Test
    fun `B6a-11 recenter and zero degrade cleanly even when yawDeg throws`() {
        val state = ConfigState(
            store = MemoryStore(),
            recenterGimbal = { throw IllegalStateException("ble down") },
            zeroGimbal = { throw IllegalStateException("ble down") },
            yawDeg = { throw IllegalStateException("yaw unavailable") },
        )

        val recenter = state.recenter()
        assertFalse(recenter.ok)
        assertEquals(0.0, recenter.yawDeg, 0.0001)

        val zero = state.zero()
        assertFalse(zero.ok)
        assertEquals(0.0, zero.yawDeg, 0.0001)
    }
}
