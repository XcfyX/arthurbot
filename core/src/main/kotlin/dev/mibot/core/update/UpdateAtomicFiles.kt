package dev.mibot.core.update

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest

/**
 * B5f-03: durable updater files are written to a temporary sibling, synced, read back and verified,
 * and only then atomically moved over the old file. A failed verification leaves the previous
 * ledger/backup untouched, so an interrupted or concurrent write cannot publish torn bytes.
 */
object UpdateAtomicFiles {
    fun digestOf(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val block = ByteArray(65536)
            while (true) {
                val count = input.read(block)
                if (count < 0) break
                digest.update(block, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun publish(temp: File, target: File) {
        try {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(temp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    /** Replace [target] with [bytes] only if the synced temporary file reads back and passes [verify]. */
    fun write(target: File, bytes: ByteArray, verify: (ByteArray) -> Boolean = { it.contentEquals(bytes) }): String {
        require(bytes.isNotEmpty()) { "ATOMIC_WRITE_EMPTY" }
        val directory = target.parentFile ?: error("ATOMIC_WRITE_DIRECTORY")
        check(directory.isDirectory || directory.mkdirs()) { "ATOMIC_WRITE_DIRECTORY" }
        val temp = File(directory, target.name + ".tmp")
        try {
            FileOutputStream(temp).use { out ->
                out.write(bytes)
                out.fd.sync()
            }
            val readBack = temp.readBytes()
            check(readBack.contentEquals(bytes) && verify(readBack)) { "ATOMIC_WRITE_VERIFY_FAILED" }
            publish(temp, target)
            return digestOf(target)
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /**
     * Copy [source] into [target] through a verified temporary file. The copy must hash to the same
     * SHA-256 as the source (and to [expectedSha256] when given) and pass [verify] before it replaces
     * the target. Returns the published digest.
     */
    fun copyVerified(
        source: File,
        target: File,
        maxBytes: Long,
        expectedSha256: String? = null,
        verify: (File) -> Unit = {},
    ): String {
        require(source.isFile && source.length() in 1..maxBytes) { "COPY_SOURCE_UNKNOWN" }
        val directory = target.parentFile ?: error("COPY_DIRECTORY")
        check(directory.isDirectory || directory.mkdirs()) { "COPY_DIRECTORY" }
        val temp = File(directory, target.name + ".tmp")
        val sourceDigest = digestOf(source)
        try {
            FileOutputStream(temp).use { out ->
                source.inputStream().use { input ->
                    val block = ByteArray(65536)
                    var total = 0L
                    while (true) {
                        val count = input.read(block)
                        if (count < 0) break
                        total += count
                        check(total <= maxBytes) { "COPY_TOO_LARGE" }
                        out.write(block, 0, count)
                    }
                }
                out.fd.sync()
            }
            check(temp.length() == source.length() && temp.length() in 1..maxBytes) { "COPY_SIZE_MISMATCH" }
            val copied = digestOf(temp)
            check(copied == sourceDigest) { "COPY_HASH_MISMATCH" }
            if (expectedSha256 != null) check(copied == expectedSha256) { "COPY_EXPECTED_HASH_MISMATCH" }
            verify(temp)
            publish(temp, target)
            return copied
        } finally {
            if (temp.exists()) temp.delete()
        }
    }
}
