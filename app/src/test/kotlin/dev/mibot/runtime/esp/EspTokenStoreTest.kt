package dev.mibot.runtime.esp

import dev.mibot.runtime.config.ConfigState
import dev.mibot.runtime.config.ConfigStore
import dev.mibot.runtime.config.SettingsCatalog
import dev.mibot.runtime.config.SettingsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EspTokenStoreTest {

    private class MemoryLegacyPrefs(var value: String? = null) : LegacyEspTokenPrefs {
        override fun read(): String? = value
        override fun remove() { value = null }
    }

    private class MemoryEncryptedBackend(var failWrite: Boolean = false) : EncryptedEspTokenBackend {
        var stored: String? = null
        override fun read(): String? = stored
        override fun write(value: String) {
            if (failWrite) throw IllegalStateException("keystore unavailable")
            stored = value
        }
        override fun delete() { stored = null }
    }

    @Test
    fun `B6a-10 token validation matches EspLocalEndpoint bounds and ascii rules`() {
        assertTrue(SettingsCatalog.isValidEspToken("a"))
        assertTrue(SettingsCatalog.isValidEspToken("esp-tok_12345678"))
        assertTrue(SettingsCatalog.isValidEspToken("x".repeat(64)))
        assertFalse(SettingsCatalog.isValidEspToken(""))
        assertFalse(SettingsCatalog.isValidEspToken("x".repeat(65)))
        assertFalse(SettingsCatalog.isValidEspToken("has space"))
        assertFalse(SettingsCatalog.isValidEspToken("中文token"))
        assertFalse(SettingsCatalog.isValidEspToken("line\nbreak"))
    }

    @Test
    fun `B6a-10 token masking never exposes plaintext`() {
        assertNull(SettingsCatalog.maskEspToken(null))
        assertNull(SettingsCatalog.maskEspToken("   "))
        assertEquals("****", SettingsCatalog.maskEspToken("short"))
        assertEquals("****", SettingsCatalog.maskEspToken("1234567"))
        assertEquals("***5678", SettingsCatalog.maskEspToken("abcd5678"))
    }

    @Test
    fun `B6a-10 vault migrates legacy plaintext on first read and deletes legacy pref`() {
        val legacy = MemoryLegacyPrefs("esp-secret-9876")
        val encrypted = MemoryEncryptedBackend()
        val vault = EspTokenVault(legacy, encrypted)

        assertEquals("esp-secret-9876", vault.read())
        assertEquals("esp-secret-9876", encrypted.stored)
        assertNull(legacy.value)
        assertTrue(vault.configured())
    }

    @Test
    fun `B6a-10 save writes only to encrypted backend and clears legacy plaintext`() {
        val legacy = MemoryLegacyPrefs("old-plain")
        val encrypted = MemoryEncryptedBackend()
        val vault = EspTokenVault(legacy, encrypted)

        vault.save("  new-esp-token-4321  ")

        assertEquals("new-esp-token-4321", encrypted.stored)
        assertNull(legacy.value)
        assertEquals("new-esp-token-4321", vault.read())
    }

    @Test
    fun `B6a-10 failed encrypted save never falls back to plaintext`() {
        val legacy = MemoryLegacyPrefs(null)
        val encrypted = MemoryEncryptedBackend(failWrite = true)
        val vault = EspTokenVault(legacy, encrypted)

        val result = runCatching { vault.save("valid-token-1234") }
        assertTrue(result.isFailure)
        assertNull(legacy.value)
        assertNull(encrypted.stored)
    }

    @Test
    fun `B6a-10 forget removes both encrypted record and legacy plaintext`() {
        val legacy = MemoryLegacyPrefs("lingering-plain")
        val encrypted = MemoryEncryptedBackend().apply { stored = "stored-token" }
        val vault = EspTokenVault(legacy, encrypted)

        vault.forget()

        assertNull(encrypted.stored)
        assertNull(legacy.value)
        assertFalse(vault.configured())
    }

    @Test
    fun `B6a-10 ConfigState writes esp token through secret path and only exposes fingerprint`() {
        val legacy = MemoryLegacyPrefs(null)
        val encrypted = MemoryEncryptedBackend()
        val vault = EspTokenVault(legacy, encrypted)
        val store = object : ConfigStore {
            var snap = SettingsSnapshot()
            override fun read(): SettingsSnapshot {
                val token = vault.read()
                return snap.copy(
                    espTokenPresent = !token.isNullOrBlank(),
                    espTokenMasked = SettingsCatalog.maskEspToken(token),
                )
            }
            override fun write(snapshot: SettingsSnapshot, keys: Set<String>) { snap = snapshot }
            override fun secretFingerprint(key: String): String? =
                if (key == SettingsCatalog.KEY_ESP_TOKEN) SettingsCatalog.maskEspToken(vault.read()) else null
            override fun writeSecret(key: String, value: String): Boolean =
                if (key == SettingsCatalog.KEY_ESP_TOKEN) runCatching { vault.save(value); true }.getOrDefault(false)
                else false
            override fun forgetSecret(key: String): Boolean =
                if (key == SettingsCatalog.KEY_ESP_TOKEN) { vault.forget(); true } else false
        }
        val state = ConfigState(store)

        val ok = state.apply(mapOf(SettingsCatalog.KEY_ESP_TOKEN to "esp-secret-token-9999"))
        assertEquals(listOf(SettingsCatalog.KEY_ESP_TOKEN), ok.changed)
        assertTrue(ok.errors.isEmpty())
        assertTrue(ok.snapshot.espTokenPresent)
        assertEquals("***9999", ok.snapshot.espTokenMasked)
        assertFalse(ok.snapshot.toString().contains("esp-secret-token-9999"))

        val field = SettingsCatalog.groups(ok.snapshot)
            .flatMap { it.fields }
            .first { it.key == SettingsCatalog.KEY_ESP_TOKEN }
        assertEquals("password", field.type)
        assertEquals("", field.value)
        assertEquals("***9999", field.maskedValue)
        assertTrue(field.hasValue)

        val invalid = state.apply(mapOf(SettingsCatalog.KEY_ESP_TOKEN to "bad token"))
        assertTrue(invalid.changed.isEmpty())
        assertEquals(1, invalid.errors.size)
        assertEquals("esp-secret-token-9999", vault.read())
    }
}
