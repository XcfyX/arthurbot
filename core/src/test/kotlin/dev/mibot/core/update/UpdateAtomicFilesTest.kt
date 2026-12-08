package dev.mibot.core.update

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** B5f-03: ledger and backup writes publish only verified bytes, through an atomic replace. */
class UpdateAtomicFilesTest {
    private fun tempDirectory(): File = Files.createTempDirectory("b5upd-atomic").toFile()

    @Test fun `ledger write verifies the temporary file before replacing the previous ledger`() {
        val directory = tempDirectory()
        val target = File(directory, "ledger.json")
        UpdateAtomicFiles.write(target, """{"phase":"HEALTHY"}""".toByteArray())
        val previous = target.readBytes()
        val rejected = runCatching {
            UpdateAtomicFiles.write(target, """{"phase":"FROZEN"}""".toByteArray()) { false }
        }
        assertTrue(rejected.isFailure)
        assertArrayEquals(previous, target.readBytes())
        assertFalse(File(directory, "ledger.json.tmp").exists())
    }

    @Test fun `backup copy is published only after hash and content verification`() {
        val directory = tempDirectory()
        val source = File(directory, "last-good.apk")
        source.writeBytes(ByteArray(2048) { it.toByte() })
        val target = File(directory, "good.apk")
        val digest = UpdateAtomicFiles.copyVerified(source, target, 4096, UpdateAtomicFiles.digestOf(source)) { temp ->
            assertEquals(source.length(), temp.length())
        }
        assertTrue(target.exists())
        assertEquals(UpdateAtomicFiles.digestOf(source), digest)
        assertArrayEquals(source.readBytes(), target.readBytes())

        val published = target.readBytes()
        val rejected = runCatching { UpdateAtomicFiles.copyVerified(source, target, 4096) { error("VERIFY_REJECTED") } }
        assertTrue(rejected.isFailure)
        assertArrayEquals("a rejected backup must not replace the recorded one", published, target.readBytes())
        assertFalse(File(directory, "good.apk.tmp").exists())
    }

    @Test fun `copy refuses when the copied bytes do not match the expected digest`() {
        val directory = tempDirectory()
        val source = File(directory, "last-good.apk")
        source.writeBytes(ByteArray(1024) { it.toByte() })
        val target = File(directory, "good.apk")
        val rejected = runCatching { UpdateAtomicFiles.copyVerified(source, target, 2048, "0".repeat(64)) }
        assertTrue(rejected.isFailure)
        assertFalse(target.exists())
        assertFalse(File(directory, "good.apk.tmp").exists())
    }
}
