package dev.mibot.core.update

import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileLock
import java.nio.channels.OverlappingFileLockException
import java.util.concurrent.locks.ReentrantLock

/**
 * B5f-03: exactly one updater Worker may write the ledger, replace the backup APK or run a root
 * install. `tryAcquire` is non-blocking: a second Worker leaves the first alone instead of racing it.
 *
 * The JVM lock rejects a second thread in the same process while the OS file lock rejects a second
 * updater process (and makes the same guarantee after a process restart).
 */
class UpdateProcessMutex(private val lockFile: File) {
    private val local = ReentrantLock()

    fun tryAcquire(): UpdateLock? {
        if (!local.tryLock()) return null
        var file: RandomAccessFile? = null
        try {
            lockFile.parentFile?.let { check(it.isDirectory || it.mkdirs()) { "UPDATE_LOCK_DIRECTORY" } }
            file = RandomAccessFile(lockFile, "rw")
            val lock = try {
                file.channel.tryLock()
            } catch (_: OverlappingFileLockException) {
                null
            }
            if (lock == null) {
                runCatching { file.close() }
                local.unlock()
                return null
            }
            return UpdateLock(file, lock, local)
        } catch (failure: Exception) {
            runCatching { file?.close() }
            local.unlock()
            throw failure
        }
    }
}

/** Released in a `finally` block; closing twice is harmless. */
class UpdateLock internal constructor(
    private val file: RandomAccessFile,
    private val lock: FileLock,
    private val local: ReentrantLock,
) : AutoCloseable {
    private var released = false

    override fun close() {
        synchronized(this) {
            if (released) return
            released = true
        }
        runCatching { lock.release() }
        runCatching { file.close() }
        local.unlock()
    }
}
