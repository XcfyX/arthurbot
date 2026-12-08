package dev.mibot.runtime.esp

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import dev.mibot.runtime.config.SettingsCatalog
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal interface LegacyEspTokenPrefs {
    fun read(): String?
    fun remove()
}

internal interface EncryptedEspTokenBackend {
    fun read(): String?
    fun write(value: String)
    fun delete()
}

/**
 * 纯逻辑封装：加密读写 + 旧明文单向迁移 + 校验。
 * 供主机 JVM 单测直接验证无明文残留与迁移规则，不依赖 AndroidKeyStore。
 */
internal class EspTokenVault(
    private val legacy: LegacyEspTokenPrefs,
    private val encrypted: EncryptedEspTokenBackend,
    private val lock: Any = Any(),
) {
    fun read(): String? = synchronized(lock) {
        val stored = encrypted.read()
        if (!stored.isNullOrBlank()) {
            if (legacy.read() != null) legacy.remove()
            return stored
        }
        val rawLegacy = legacy.read() ?: return null
        val clean = rawLegacy.trim()
        if (!SettingsCatalog.isValidEspToken(clean)) {
            if (clean.isEmpty()) legacy.remove()
            return null
        }
        if (runCatching { encrypted.write(clean) }.isSuccess) {
            legacy.remove()
        }
        clean
    }

    fun save(value: String) = synchronized(lock) {
        val clean = value.trim()
        require(SettingsCatalog.isValidEspToken(clean)) { "TOKEN_FORMAT" }
        encrypted.write(clean)
        legacy.remove()
    }

    fun forget() = synchronized(lock) {
        encrypted.delete()
        legacy.remove()
    }

    fun configured(): Boolean = runCatching { !read().isNullOrBlank() }.getOrDefault(false)
}

private class AndroidKeyStoreEspTokenBackend(
    context: Context,
    fileName: String,
    private val alias: String,
) : EncryptedEspTokenBackend {
    private val file = File(
        context.noBackupFilesDir,
        fileName.also { require(it.matches(Regex("[a-zA-Z0-9._-]{1,80}"))) },
    )
    private val atomic = AtomicFile(file)

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(
                KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build(),
            )
        }.generateKey()
    }

    override fun write(value: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val plain = value.toByteArray(Charsets.UTF_8)
        val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
        val output = atomic.startWrite()
        try {
            output.write(byteArrayOf(FORMAT_VERSION, cipher.iv.size.toByte()))
            output.write(cipher.iv)
            output.write(encrypted)
            atomic.finishWrite(output)
            file.setReadable(false, false); file.setReadable(true, true)
            file.setWritable(false, false); file.setWritable(true, true)
        } catch (e: Exception) {
            atomic.failWrite(output)
            throw e
        }
    }

    override fun read(): String? {
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        val bytes = atomic.openRead().use { input ->
            val out = ByteArrayOutputStream(MAX_RECORD_BYTES)
            val chunk = ByteArray(128)
            var total = 0
            while (true) {
                val n = input.read(chunk)
                if (n < 0) break
                total += n
                require(total <= MAX_RECORD_BYTES) { "TOKEN_STORAGE" }
                out.write(chunk, 0, n)
            }
            out.toByteArray()
        }
        require(bytes.size in MIN_RECORD_BYTES..MAX_RECORD_BYTES) { "TOKEN_STORAGE" }
        require(bytes[0] == FORMAT_VERSION && bytes[1].toInt() == GCM_IV_BYTES) { "TOKEN_STORAGE" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(2, 2 + GCM_IV_BYTES)))
        }
        val plain = cipher.doFinal(bytes.copyOfRange(2 + GCM_IV_BYTES, bytes.size))
        return try { plain.toString(Charsets.UTF_8) } finally { plain.fill(0) }
    }

    override fun delete() {
        atomic.delete()
    }

    private companion object {
        const val FORMAT_VERSION: Byte = 1
        const val GCM_IV_BYTES = 12
        const val MIN_RECORD_BYTES = 2 + GCM_IV_BYTES + 1 + 16
        const val MAX_RECORD_BYTES = 256
    }
}

/**
 * ESP 控制令牌加密存储：复用 CloudKeyStore 的 AndroidKeyStore AES-GCM + AtomicFile 方式，
 * 首次读取自动迁移旧 `esp-local/token` 明文并清除；不随备份转移、不写日志。
 */
class EspTokenStore(
    context: Context,
    fileName: String = DEFAULT_FILE_NAME,
    alias: String = DEFAULT_ALIAS,
) {
    private val app = context.applicationContext
    private val legacyPrefs = app.getSharedPreferences(LEGACY_PREFS_FILE, Context.MODE_PRIVATE)
    private val vault = EspTokenVault(
        legacy = object : LegacyEspTokenPrefs {
            override fun read(): String? = legacyPrefs.getString(LEGACY_PREFS_KEY, null)
            override fun remove() {
                legacyPrefs.edit().remove(LEGACY_PREFS_KEY).apply()
            }
        },
        encrypted = AndroidKeyStoreEspTokenBackend(app, fileName, alias),
        lock = ioLock,
    )

    fun read(): String? = vault.read()
    fun save(value: String) = vault.save(value)
    fun forget() = vault.forget()
    fun configured(): Boolean = vault.configured()

    companion object {
        const val DEFAULT_FILE_NAME = "esp-token.v1"
        const val DEFAULT_ALIAS = "dev.mibot.runtime.esp-token.v1"
        private const val LEGACY_PREFS_FILE = "esp-local"
        private const val LEGACY_PREFS_KEY = "token"
        private val ioLock = Any()
    }
}
