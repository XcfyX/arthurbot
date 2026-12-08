package dev.mibot.runtime.perception

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DepthPreviewStoreTest {
    @After fun cleanup() = DepthPreviewStore.reset()

    @Test fun relativeDepthMapProducesACompactPreviewWithoutMetres() {
        val values = floatArrayOf(1f, 2f, 3f, 4f)
        DepthPreviewStore.publish(DepthModelOutput(2, 2, values), 120L, 15L, "midas-cpu")
        val result = DepthPreviewStore.latest.value
        assertNotNull(result)
        assertEquals(120L, result!!.capturedAtMs)
        assertEquals(15L, result.inferenceMs)
        assertEquals(1024, result.pixels.size)
        assertEquals(null, result.error)
        assertTrue(result.pixels.toSet().size > 1)
        assertTrue(result.pixels.all { it in 0..255 })
    }

    @Test fun invalidOrFlatDepthIsNeverPresentedAsValid() {
        DepthPreviewStore.publish(DepthModelOutput(2, 2, floatArrayOf(1f, Float.NaN, Float.NaN, Float.NaN)),
            200L, 5L, "midas-cpu")
        assertEquals("invalid depth map", DepthPreviewStore.latest.value?.error)
        DepthPreviewStore.publish(DepthModelOutput(2, 2, floatArrayOf(3f, 3f, 3f, 3f)),
            300L, 7L, "midas-cpu")
        assertEquals("flat depth map", DepthPreviewStore.latest.value?.error)
        DepthPreviewStore.reset()
        assertNull(DepthPreviewStore.latest.value)
    }
}
