package dev.mibot.core.update

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** B5f-03: one updater critical section at a time, across Worker threads and updater processes. */
class UpdateProcessMutexTest {
    private fun tempDirectory(): File = Files.createTempDirectory("b5upd-mutex").toFile()

    @Test fun `a second worker cannot enter while the first holds the lock`() {
        val directory = tempDirectory()
        val first = UpdateProcessMutex(File(directory, "update.lock"))
        val second = UpdateProcessMutex(File(directory, "update.lock"))
        val held = first.tryAcquire()
        assertNotNull(held)
        try {
            assertNull("another process must not enter", second.tryAcquire())
            assertNull("the same agent must not re-enter", first.tryAcquire())
        } finally {
            held!!.close()
        }
        val reacquired = first.tryAcquire()
        assertNotNull("the lock must be reusable after release", reacquired)
        reacquired!!.close()
    }

    @Test fun `concurrent workers have exactly one inside the critical section`() {
        val directory = tempDirectory()
        val mutex = UpdateProcessMutex(File(directory, "update.lock"))
        val acquired = AtomicInteger()
        val started = CountDownLatch(1)
        val hold = CountDownLatch(1)
        val worker = Thread {
            val lock = mutex.tryAcquire()
            if (lock != null) {
                acquired.incrementAndGet()
                started.countDown()
                hold.await(5, TimeUnit.SECONDS)
                lock.close()
            } else {
                started.countDown()
            }
        }
        worker.start()
        assertTrue(started.await(5, TimeUnit.SECONDS))
        assertNull(mutex.tryAcquire())
        hold.countDown()
        worker.join(5000)
        assertEquals(1, acquired.get())
        val finalLock = mutex.tryAcquire()
        assertNotNull("lock must stay usable after the worker exits", finalLock)
        finalLock!!.close()
    }
}
