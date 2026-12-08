package dev.mibot.runtime.remote

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Logic-level stand-in for the WebRTC `VideoSource` lifecycle.
 *
 * A real frame publish and a video teardown arrive on different threads, and the bug this
 * guards is a native use-after-free: reading the source outside the gate lets `release`
 * dispose it between the read and `onFrameCaptured`. The fake handle records the same
 * invariant a disposed native object has — once disposed it is gone forever — so these
 * tests can exercise the concurrency without a device.
 */
class ExclusiveMediaTest {

    private class Handle {
        @Volatile
        var disposed = false

        fun dispose() {
            check(!disposed) { "dispose called twice" }
            disposed = true
        }
    }

    @Test
    fun publishAfterReleaseNeverReachesTheDisposedHandle() {
        val gate = ExclusiveMedia<Handle> { it.dispose() }
        gate.install(Handle())
        var callbackRan = false
        gate.release()
        gate.publish { callbackRan = true }
        assertFalse("publish must not run after release", callbackRan)
        assertNull(gate.current())
    }

    @Test
    fun releaseRunsItsCallbackOnlyAfterTheHandleIsGone() {
        val gate = ExclusiveMedia<Handle> { it.dispose() }
        gate.install(Handle())
        var seenInCallback: Handle? = null
        gate.release { seenInCallback = gate.current() }
        // releaseMedia() clears videoSource/videoTrack here: the gate must already be empty.
        assertNull(seenInCallback)
    }

    @Test
    fun releaseWaitsForTheFrameAlreadyInsideTheGate() {
        val gate = ExclusiveMedia<Handle> { it.dispose() }
        val handle = Handle()
        gate.install(handle)
        val entered = CountDownLatch(1)
        val finish = CountDownLatch(1)
        val touchedWhileDisposed = AtomicBoolean(false)

        val publisher = Thread {
            gate.publish {
                entered.countDown()
                finish.await(5, TimeUnit.SECONDS)
                if (it.disposed) touchedWhileDisposed.set(true)
            }
        }.apply { start() }
        assertTrue("publisher never entered the gate", entered.await(5, TimeUnit.SECONDS))

        val releaseDone = CountDownLatch(1)
        val releaser = Thread {
            gate.release()
            releaseDone.countDown()
        }.apply { start() }
        // Teardown must block while a frame is being converted; if it returns this quickly the
        // native source could be freed under `onFrameCaptured`.
        assertFalse("release did not wait for the in-flight frame", releaseDone.await(50, TimeUnit.MILLISECONDS))
        assertFalse(handle.disposed)

        finish.countDown()
        assertTrue(releaseDone.await(5, TimeUnit.SECONDS))
        publisher.join(5000)
        assertFalse("frame ran against a disposed handle", touchedWhileDisposed.get())
        assertTrue(handle.disposed)
    }

    @Test
    fun concurrentPublishersAndTeardownNeverObserveADisposedHandle() {
        repeat(32) { round ->
            val gate = ExclusiveMedia<Handle> { it.dispose() }
            val handle = Handle()
            gate.install(handle)
            val observedDisposed = AtomicBoolean(false)
            val stop = AtomicBoolean(false)
            val publishers = List(3) {
                Thread {
                    while (!stop.get()) {
                        gate.publish { if (it.disposed) observedDisposed.set(true) }
                        Thread.yield()
                    }
                }.apply { start() }
            }
            Thread.sleep(2)
            gate.release()
            stop.set(true)
            publishers.forEach { it.join(2000) }
            assertFalse("round $round published through a disposed handle", observedDisposed.get())
            assertTrue("round $round did not dispose the handle", handle.disposed)
        }
    }
}
