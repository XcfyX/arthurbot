package dev.mibot.runtime.perception

import android.graphics.Bitmap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * B2-13: an unusable model must be attempted once, not rebuilt on every depth frame; and close()
 * must not free the interpreter while an inference is inside it.
 */
class DepthRunnerSlotTest {
    private class FakeRunner(
        val entered: CountDownLatch? = null,
        val release: CountDownLatch? = null,
        val closed: AtomicBoolean = AtomicBoolean(false),
    ) : DepthModelRunner {
        override val inputWidth = 1
        override val inputHeight = 1
        override val label = "fake"
        override fun run(input: Bitmap): DepthModelOutput? = null
        override fun close() { closed.set(true) }
    }

    @Test fun failedInitialisationIsNotRetriedOnEveryFrame() {
        val calls = AtomicInteger()
        val slot = DepthRunnerSlot { calls.incrementAndGet(); null }
        repeat(5) {
            assertEquals(DepthRunnerResult.Unavailable, slot.execute { "unreachable" })
        }
        assertEquals(1, calls.get())
        assertFalse(slot.isAvailable())
    }

    @Test fun closeAfterUseStopsFurtherInference() {
        val runner = FakeRunner()
        val slot = DepthRunnerSlot { runner }
        assertEquals(DepthRunnerResult.Ok("ran"), slot.execute { "ran" })
        slot.close()
        assertTrue(runner.closed.get())
        assertEquals(DepthRunnerResult.Closed, slot.execute { "after-close" })
    }

    @Test fun closeWaitsForAnInFlightInference() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val runner = FakeRunner(entered, release)
        val slot = DepthRunnerSlot { runner }
        val failure = AtomicReference<Throwable?>(null)
        var sawClosedDuringRun = false
        val worker = thread {
            try {
                slot.execute { model ->
                    entered.countDown()
                    release.await(2, TimeUnit.SECONDS)
                    sawClosedDuringRun = runner.closed.get()
                    "done"
                }
            } catch (t: Throwable) {
                failure.set(t)
            }
        }
        assertTrue(entered.await(2, TimeUnit.SECONDS))
        val closer = thread { slot.close() }
        // The monitor is still held by the running block, so close must not finish yet.
        closer.join(150)
        assertTrue("close returned while inference was still using the model", closer.isAlive)
        release.countDown()
        worker.join(2_000)
        closer.join(2_000)
        assertEquals(null, failure.get())
        assertFalse("the runner was closed underneath the inference", sawClosedDuringRun)
        assertTrue(runner.closed.get())
    }
}
