package dev.mibot.runtime.brain

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Same package/UID/signing + -r upgrades preserve this key. Backup/transfer never includes it. */
class CloudKeyStore(context: Context, fileName: String = "cloud-brain-key.v1",
    private val alias: String = "dev.mibot.runtime.cloud-brain.v1") {
    private val file = File(context.noBackupFilesDir, fileName.also { require(it.matches(Regex("[a-zA-Z0-9._-]{1,80}"))) })
    private val atomic = AtomicFile(file)
    @Synchronized private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
        }.generateKey()
    }
    @Synchronized fun save(value: String) {
        val clean = value.trim()
        require(clean.length in 16..512 && clean.all { it.code in 33..126 }) { "KEY_FORMAT" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()) }
        val plain = clean.toByteArray(Charsets.UTF_8)
        val encrypted = try { cipher.doFinal(plain) } finally { plain.fill(0) }
        val output = atomic.startWrite()
        try {
            output.write(byteArrayOf(1, cipher.iv.size.toByte())); output.write(cipher.iv); output.write(encrypted)
            atomic.finishWrite(output)
            file.setReadable(false, false); file.setReadable(true, true)
            file.setWritable(false, false); file.setWritable(true, true)
        } catch (e: Exception) { atomic.failWrite(output); throw e }
    }
    @Synchronized fun read(): String? {
        if (!file.exists() && !File(file.path + ".bak").exists()) return null
        val bytes = atomic.openRead().use { input ->
            val buffer = ByteArray(1025); val size = input.read(buffer)
            require(size in 30..1024 && input.read() == -1) { "KEY_STORAGE" }
            buffer.copyOf(size)
        }
        require(bytes[0].toInt() == 1 && bytes[1].toInt() == 12) { "KEY_STORAGE" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, bytes.copyOfRange(2, 14)))
        }
        val plain = cipher.doFinal(bytes.copyOfRange(14, bytes.size))
        return try { plain.toString(Charsets.UTF_8) } finally { plain.fill(0) }
    }
    @Synchronized fun configured(): Boolean = runCatching { read() != null }.getOrDefault(false)
    @Synchronized fun forget() { atomic.delete() }
}
