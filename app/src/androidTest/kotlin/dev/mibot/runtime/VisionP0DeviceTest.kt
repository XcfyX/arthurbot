package dev.mibot.runtime

import android.graphics.Bitmap
import android.graphics.Color
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.runtime.perception.DepthPreviewStore
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Opt-in stationary acceptance: real CameraX/model/Host; never starts navigation or motion. */
@RunWith(AndroidJUnit4::class)
class VisionP0DeviceTest : MiBotActivityHarness() {
    @Test fun realDepthDetectionVideoAndCameraRecovery() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("mibotVisionStaticAllowed") == "true")
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val dir = File(context.filesDir, "vision-p0-device").apply { mkdirs() }
        val rows = mutableListOf<String>()
        val wasRequested = model.cameraRequested.value
        val wasFacing = model.perception.cameraFacing.value
        fun record(row: JSONObject) {
            rows += row.toString()
            File(dir, "observations.jsonl").writeText(rows.joinToString("\n"))
        }
        fun request(path: String, token: String? = null): HttpURLConnection =
            (URL("http://127.0.0.1:18312$path").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 5000
                token?.let { setRequestProperty("Authorization", "Bearer $it") }
            }
        fun face(front: Boolean) {
            if ((model.perception.cameraFacing.value == "front") == front) return
            var switched: Boolean? = null
            instrumentation.runOnMainSync { model.perception.switchCamera { ok, _ -> switched = ok } }
            waitForState(10_000) { switched != null }
            assertEquals(true, switched)
        }
        fun sample(stage: String) {
            var lastAt = SystemClock.elapsedRealtime()
            repeat(3) { index ->
                waitForState(90_000) {
                    val depth = DepthPreviewStore.latest.value
                    depth != null && depth.capturedAtMs > lastAt && depth.error == null && depth.pixels.size == 1024
                }
                val depth = DepthPreviewStore.latest.value!!
                lastAt = depth.capturedAtMs
                val p = model.world.value.perception
                val preview = model.cameraPreview()
                record(JSONObject().put("stage", stage).put("capturedAtMs", depth.capturedAtMs)
                    .put("inferenceMs", depth.inferenceMs).put("depthHash", depth.pixels.hashCode())
                    .put("depthModel", depth.model)
                    .put("cameraFps", p.cameraFps).put("detectorFps", p.inferenceFps)
                    .put("detectorMs", p.meanInferenceLatencyMs).put("detector", p.provider)
                    .put("objects", p.objects.toString()).put("cameraError", p.error)
                    .put("videoLive", preview.status.live).put("videoFrame", preview.status.frameId)
                    .put("sourceSha", BuildConfig.BUILD_SOURCE_SHA))
                assertTrue("No real detector inference: $p", p.inferenceFps > 0)
                assertTrue("Video not live: ${preview.status}", preview.status.live)
                assertTrue(depth.inferenceMs > 0)
                assertTrue(depth.pixels.distinct().size > 1)
                preview.frame?.let { File(dir, "$stage-$index.jpg").writeBytes(it.jpeg) }
                val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
                bitmap.setPixels(depth.pixels.map { Color.rgb(it, it / 2, 255 - it) }.toIntArray(), 0, 32, 0, 0, 32, 32)
                File(dir, "$stage-$index-depth.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
                bitmap.recycle()
            }
            val token = context.getSharedPreferences("mibot-lan-camera", 0).getString("token", "")!!
            request("/api/v1/health").let { http ->
                try { assertEquals(200, http.responseCode) } finally { http.disconnect() }
            }
            request("/api/v1/camera/stream.mjpg", token).let { http ->
                try {
                    assertEquals(200, http.responseCode)
                    val prefix = ByteArray(1024)
                    val size = http.inputStream.read(prefix)
                    assertTrue(String(prefix, 0, size, Charsets.ISO_8859_1).contains("mibot-camera-frame"))
                    record(JSONObject().put("stage", stage).put("hostMjpeg", "PASS"))
                } finally { http.disconnect() }
            }
        }
        try {
            instrumentation.runOnMainSync {
                model.stop()
                model.setCameraEnabled(true, activity)
                model.perception.setDepthRequested(true)
            }
            waitForState(30_000) { model.world.value.perception.cameraRunning }
            face(true)
            sample("front")
            face(false)
            sample("rear")
            face(true)
            instrumentation.runOnMainSync { model.perception.stop() }
            instrumentation.runOnMainSync { model.setCameraEnabled(true, activity) }
            sample("recovered-front")
        } finally {
            instrumentation.runOnMainSync {
                model.perception.setDepthRequested(false)
                model.setCameraEnabled(wasRequested, activity)
            }
            if (wasRequested) face(wasFacing == "front")
        }
    }
}
