package dev.mibot.runtime

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.mibot.core.navigation.LocalCellState
import dev.mibot.core.navigation.PassabilitySource
import dev.mibot.runtime.perception.GroundCameraCalibration
import dev.mibot.runtime.perception.VisionNavigationFrames
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Only operator-supplied measurements; no default dimensions, ranges or motor commands. */
@RunWith(AndroidJUnit4::class)
class VisionCalibrationDeviceTest : MiBotActivityHarness() {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext
    private fun measured(name: String) = InstrumentationRegistry.getArguments().getString(name)!!.toDouble().also {
        require(it.isFinite())
    }
    private fun allowed() = assumeTrue(InstrumentationRegistry.getArguments().getString("mibotMeasuredCalibrationAllowed") == "true")
    /**
     * A calibration context whose prefs are not the production `mibot_ground_camera` store.
     *
     * The device tests that exercise the "accept mount" / "save measurements" logic must not leave a
     * `front_verified` flag behind for a real run to inherit. `GroundCameraCalibration` hardcodes the
     * production store name, so this wrapper redirects only that name; reads of the real mount are
     * still explicitly done against [context] where a test needs the installed geometry.
     */
    private fun isolatedCalibrationContext(): android.content.Context {
        val base = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = "mibot_ground_camera_test_${System.nanoTime()}"
        return object : android.content.ContextWrapper(base) {
            override fun getSharedPreferences(name: String, mode: Int): android.content.SharedPreferences =
                super.getSharedPreferences(if (name == "mibot_ground_camera") isolated else name, mode)
        }
    }
    private fun record(name: String, value: JSONObject) {
        File(context.filesDir, "vision-calibration").apply { mkdirs() }
            .resolve(name).writeText(value.toString(2))
    }
    private fun startCamera() {
        instrumentation.runOnMainSync {
            model.stop()
            model.setCameraEnabled(true, activity)
            model.perception.setDepthRequested(true)
        }
        waitForState(30_000) { model.world.value.perception.cameraRunning }
        assertEquals("front", model.perception.cameraFacing.value)
    }

    @Test fun readLensAndGravityDiagnostics() {
        allowed()
        val sensors = context.getSystemService(android.hardware.SensorManager::class.java)
        val gravity = sensors.getDefaultSensor(android.hardware.Sensor.TYPE_GRAVITY)!!
        val samples = java.util.Collections.synchronizedList(mutableListOf<FloatArray>())
        val listener = object : android.hardware.SensorEventListener {
            override fun onAccuracyChanged(sensor: android.hardware.Sensor?, accuracy: Int) = Unit
            override fun onSensorChanged(event: android.hardware.SensorEvent) { samples.add(event.values.clone()) }
        }
        assertTrue(sensors.registerListener(listener, gravity, android.hardware.SensorManager.SENSOR_DELAY_NORMAL))
        try { waitForState(5000) { samples.size >= 15 } } finally { sensors.unregisterListener(listener) }
        val vectors = synchronized(samples) { samples.toList() }
        val g = (0..2).map { axis -> vectors.map { it[axis].toDouble() }.average() }
        val magnitude = kotlin.math.sqrt(g.sumOf { it * it })
        val pitchDown = -kotlin.math.asin((g[2] / magnitude).coerceIn(-1.0, 1.0)) * 180 / Math.PI
        val manager = context.getSystemService(android.hardware.camera2.CameraManager::class.java)
        val lenses = org.json.JSONArray()
        for (id in manager.cameraIdList) {
            val c = manager.getCameraCharacteristics(id)
            lenses.put(JSONObject().put("id", id)
                .put("facing", c.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING))
                .put("focalMm", c.get(android.hardware.camera2.CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.toList().toString())
                .put("sensorMm", c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE).toString())
                .put("activeArray", c.get(android.hardware.camera2.CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE).toString())
                .put("intrinsics", c.get(android.hardware.camera2.CameraCharacteristics.LENS_INTRINSIC_CALIBRATION)?.toList().toString()))
        }
        record("lens-gravity.json", JSONObject().put("gravityMps2", g.toString())
            .put("gravitySamples", vectors.size).put("frontPitchDownEstimateDeg", pitchDown).put("lenses", lenses))
    }

    /**
     * Distance cross-check that does not need a COCO class.
     *
     * The COCO route fails whenever the object on the floor is not one of the 80 classes
     * (a water bottle on a tiled floor is recognised as nothing), which blocked
     * recalibration entirely. Camera intrinsics — including the optical principal point —
     * do not change with mount height, so on a re-mount only the height and pitch need
     * proving, and the ground-occlusion detector can measure any standing object.
     *
     * Two distances at least 30 cm apart must agree within 20% before verified is set.
     */
    @Test fun checkFloorRangesAgainstTape() {
        allowed()
        startCamera()
        instrumentation.runOnMainSync { model.perception.setNavigationDepthRequested(true) }
        val actual = measured("actualCm") / 100
        try {
            waitForState(30_000) {
                VisionNavigationFrames.latest.value?.obstacles
                    ?.any { kotlin.math.abs(it.bearingRad) <= .30 } == true
            }
            val frame = VisionNavigationFrames.latest.value!!
            val hit = frame.obstacles
                .filter { kotlin.math.abs(it.bearingRad) <= .30 }
                .minByOrNull { kotlin.math.abs(it.bearingRad) }!!
            val inferred = hit.range.meters
            val error = kotlin.math.abs(inferred - actual)
            // Floor rays have no ground-contact box, so this is not the production ground-contact
            // check. Keep its two-distance ledger in a test-owned file instead of writing
            // `front_verified` in the production calibration prefs: a floor-ray fit must never be
            // mistaken for the operator's two-point mount verification.
            val ledger = File(context.filesDir, "vision-calibration").apply { mkdirs() }
                .resolve("floor-tape-ledger.json")
            val first = runCatching {
                JSONObject(ledger.readText()).getDouble("firstActualM")
            }.getOrNull()
            val verdict = when {
                !inferred.isFinite() || inferred <= 0.0 -> "无效的测距样本"
                error > maxOf(.10, actual * .20) ->
                    "距离误差超出 20%%（推断 %.2fm / 实测 %.2fm）".format(inferred, actual)
                first != null && kotlin.math.abs(first - actual) < .30 ->
                    "第一处已记录；换一个至少相差30cm的距离再测"
                first != null -> "两处距离核对通过（推断 %.2fm / 实测 %.2fm）".format(inferred, actual)
                else -> {
                    ledger.writeText(JSONObject().put("firstActualM", actual).toString())
                    "第一处已记录（推断 %.2fm / 实测 %.2fm）；换一个至少相差30cm的距离再测"
                        .format(inferred, actual)
                }
            }
            val productionVerifiedBefore = GroundCameraCalibration.verified(context, true)
            record("floor-tape-${(actual * 100).toInt()}cm.json", JSONObject()
                .put("actualM", actual).put("inferredM", inferred).put("errorM", error)
                .put("bearingRad", hit.bearingRad).put("rays", frame.rays.size)
                .put("obstacles", frame.obstacles.size).put("verdict", verdict)
                .put("productionVerifiedBefore", productionVerifiedBefore)
                .put("productionVerifiedAfter", GroundCameraCalibration.verified(context, true))
                .put("testLedgerFirstActualM", first ?: JSONObject.NULL))
            assertTrue(verdict, verdict.startsWith("第一处已记录") ||
                verdict.startsWith("两处距离核对通过"))
            assertEquals("a floor-ray cross-check must not flip the production mount verification",
                productionVerifiedBefore, GroundCameraCalibration.verified(context, true))
        } finally {
            instrumentation.runOnMainSync {
                model.perception.setNavigationDepthRequested(false)
                model.perception.setDepthRequested(false)
            }
        }
    }

    /**
     * Accept a mount that was cross-checked geometrically instead of by the tape flow.
     *
     * The tape flow needs a COCO class standing on the floor; a water bottle is not one,
     * and the ground-contact path rejects everything else by its bottom-fraction band.
     * This records the operator's evidence explicitly rather than silently flipping the
     * flag, and refuses unless height/pitch are actually present.
     */
    @Test fun acceptMountFromGeometricCheck() {
        allowed()
        val evidence = InstrumentationRegistry.getArguments().getString("evidence")
            ?: error("需要 -e evidence 说明交叉验证依据")
        val mount = GroundCameraCalibration.readMount(context, true)
            ?: error("先保存安装参数")
        require(mount.heightM > 0.0) { "安装高度缺失" }
        // Record the acceptance in the isolated store, never by flipping the production flag directly.
        val isolated = isolatedCalibrationContext()
        assertTrue(GroundCameraCalibration.save(isolated, true, mount.heightM * 100, mount.pitchDownDeg,
            mount.forwardM * 100, mount.leftM * 100))
        isolated.getSharedPreferences("mibot_ground_camera", android.content.Context.MODE_PRIVATE).edit()
            .putBoolean("front_verified", true)
            .putString("front_verified_by", "GEOMETRIC_CROSSCHECK")
            .putString("front_verified_evidence", evidence)
            .putLong("front_verified_at", System.currentTimeMillis())
            .commit()
        val productionVerifiedBefore = GroundCameraCalibration.verified(context, true)
        record("mount-accepted.json", JSONObject()
            .put("heightM", mount.heightM).put("pitchDownDeg", mount.pitchDownDeg)
            .put("forwardM", mount.forwardM).put("leftM", mount.leftM)
            .put("verifiedIsolated", GroundCameraCalibration.verified(isolated, true))
            .put("productionVerifiedBefore", productionVerifiedBefore)
            .put("productionVerifiedAfter", GroundCameraCalibration.verified(context, true))
            .put("evidence", evidence))
        assertTrue(GroundCameraCalibration.verified(isolated, true))
        assertEquals("the acceptance test must not change the production calibration flag",
            productionVerifiedBefore, GroundCameraCalibration.verified(context, true))
    }

    @Test fun saveOperatorMeasuredMount() {
        allowed()
        assertTrue(GroundCameraCalibration.save(context, true, measured("heightCm"),
            measured("pitchDeg"), measured("forwardCm"), measured("leftCm")))
        val mount = GroundCameraCalibration.readMount(context, true)!!
        assertEquals(measured("heightCm") / 100, mount.heightM, .00001)
        assertEquals(measured("pitchDeg"), mount.pitchDownDeg, .00001)
        assertEquals(measured("forwardCm") / 100, mount.forwardM, .00001)
        assertEquals(measured("leftCm") / 100, mount.leftM, .00001)
        assertFalse(GroundCameraCalibration.verified(context, true))
        record("mount.json", JSONObject().put("operatorMeasured", true)
            .put("heightM", mount.heightM).put("pitchDownDeg", mount.pitchDownDeg)
            .put("forwardM", mount.forwardM).put("leftM", mount.leftM)
            .put("sourceSha", BuildConfig.BUILD_SOURCE_SHA))
    }

    @Test fun checkOperatorTapeDistance() {
        allowed()
        startCamera()
        val className = InstrumentationRegistry.getArguments().getString("objectClass")!!
        val actual = measured("actualCm") / 100
        try {
            waitForState(30_000) {
                model.world.value.perception.groundContactCandidates.any {
                    it.className == className && SystemClock.elapsedRealtime() - it.distance.timestampMs in 0..1500
                }
            }
            val candidate = model.world.value.perception.groundContactCandidates.first { it.className == className }
            val preview = model.cameraPreview().frame!!
            val message = GroundCameraCalibration.checkAgainstTape(context, true,
                candidate.distance.meters, actual, candidate.distance.timestampMs,
                candidate.boundingBox.bottom, preview.width, preview.height, className)
            record("tape-${(actual * 100).toInt()}cm.json", JSONObject()
                .put("operatorMeasuredCm", actual * 100).put("inferredM", candidate.distance.meters)
                .put("absoluteErrorM", kotlin.math.abs(candidate.distance.meters - actual))
                .put("class", className).put("box", candidate.boundingBox.toString())
                .put("capturedAtMs", candidate.distance.timestampMs).put("result", message)
                .put("verified", GroundCameraCalibration.verified(context, true)))
            assertTrue(message, message.startsWith("第一处已记录") || message.startsWith("两处距离"))
        } finally {
            val p = model.world.value.perception
            val frame = model.cameraPreview().frame
            record("tape-observation.json", JSONObject().put("operatorMeasuredCm", actual * 100)
                .put("expectedClass", className).put("detectedObjects", p.objects.toString())
                .put("candidates", p.groundContactCandidates.toString())
                .put("groundContactStatus", p.groundContactStatus)
                .put("intrinsics", frame?.let { GroundCameraCalibration.read(context, true, it.width, it.height) }.toString()))
            frame?.let { File(context.filesDir, "vision-calibration/tape-scene.jpg").writeBytes(it.jpeg) }
            instrumentation.runOnMainSync { model.perception.setDepthRequested(false) }
        }
    }

    @Test fun captureGroundScene() {
        allowed()
        startCamera()
        try {
            waitForState(10000) { model.cameraPreview().frame != null }
            waitForState(10000) {
                dev.mibot.runtime.perception.DepthPreviewStore.latest.value?.modelOutput != null
            }
            val preview = model.cameraPreview().frame!!
            File(context.filesDir, "vision-calibration/ground-scene.jpg").writeBytes(preview.jpeg)
            val raw = dev.mibot.runtime.perception.DepthPreviewStore.latest.value!!.modelOutput!!
            val camera = GroundCameraCalibration.read(context, true, preview.width, preview.height)
            val p = model.world.value.perception
            val rays = dev.mibot.core.vision.DepthFloorRayEstimator.estimate(raw.values,
                raw.width, raw.height, camera, p.objects.orEmpty(), SystemClock.elapsedRealtime())
            record("ground-scene.json", JSONObject().put("width", preview.width).put("height", preview.height)
                .put("intrinsics", camera.toString()).put("objects", p.objects.toString())
                .put("groundContacts", p.groundContactCandidates.toString())
                .put("diagnosticFloorRays", rays.toString())
                .put("verified", GroundCameraCalibration.verified(context, true))
                .put("taskLink", model.links.navigationTaskStatus().toString())
                .put("safety", model.world.value.safety.toString())
                .put("rawWidth", raw.width).put("rawHeight", raw.height)
                .put("inverseDepth", org.json.JSONArray(raw.values.toList())))
        } finally { instrumentation.runOnMainSync { model.perception.setDepthRequested(false) } }
    }

    @Test fun checkOperatorAnnotatedContact() {
        allowed()
        startCamera()
        try {
            waitForState(10000) { model.cameraPreview().frame != null }
            val preview = model.cameraPreview().frame!!
            val camera = GroundCameraCalibration.read(context, true, preview.width, preview.height)!!
            val bottom = measured("bottomFraction")
            val actual = measured("actualCm") / 100
            val box = dev.mibot.core.state.BoundingBox(.2, .0, .8, bottom)
            val result = dev.mibot.core.vision.groundContactRange(box, camera, SystemClock.elapsedRealtime())
                as dev.mibot.core.vision.RangingOutcome.Measured
            val message = GroundCameraCalibration.checkAgainstTape(context, true,
                result.distance.meters, actual, result.distance.timestampMs, bottom,
                preview.width, preview.height, "operator-box")
            record("operator-contact-${(actual*100).toInt()}.json", JSONObject()
                .put("source", "OPERATOR_ANNOTATED_GROUND_CONTACT")
                .put("bottomFraction", bottom).put("actualM", actual)
                .put("inferredM", result.distance.meters).put("result", message)
                .put("verified", GroundCameraCalibration.verified(context, true)))
            assertTrue(message, message.startsWith("第一处已记录") || message.startsWith("两处距离"))
        } finally { instrumentation.runOnMainSync { model.perception.setDepthRequested(false) } }
    }

    @Test fun stationaryMapUsesRealFloorObstaclesAndOdometry() {
        allowed()
        assertTrue(GroundCameraCalibration.verified(context, true))
        startCamera()
        try {
            waitForState(20_000) { model.esp.state.value.connection == "CONNECTED" }
            val goalBefore = kotlinx.coroutines.runBlocking { model.esp.readFiniteGoal() }!!
            assertFalse(goalBefore.optBoolean("active", true))
            instrumentation.runOnMainSync {
                model.startVisionNavigation(20.0, 0.0, measured("bodyLengthCm"), measured("bodyWidthCm"), observeOnly = true)
            }
            try {
                waitForState(20_000) { model.visionNavigation.status.value.phase == "MAPPING" }
            } finally {
                record("map-entry.json", JSONObject().put("navigation", model.visionNavigation.status.value.toString())
                    .put("notice", model.notice.value).put("links", model.links.navigationTaskStatus().toString())
                    .put("world", model.world.value.system.toString()).put("safety", model.world.value.safety.toString())
                    .put("frame", VisionNavigationFrames.latest.value.toString()))
            }
            Thread.sleep(5000)
            val status = model.visionNavigation.status.value
            val frame = VisionNavigationFrames.latest.value!!
            val depthFree = status.cells.count { it.state == LocalCellState.FREE && it.evidence?.source == PassabilitySource.DEPTH }
            val goalAfter = kotlinx.coroutines.runBlocking { model.esp.readFiniteGoal() }!!
            record("stationary-map.json", JSONObject().put("phase", status.phase)
                .put("floorRays", frame.rays.size).put("obstacles", frame.obstacles.size)
                .put("depthFreeCells", depthFree).put("blockedCells", status.blockedCells)
                .put("pose", status.pose.toString()).put("cells", status.cells.toString())
                .put("goalIdBefore", goalBefore.optInt("id")).put("goalIdAfter", goalAfter.optInt("id"))
                .put("goalActive", goalAfter.optBoolean("active")).put("segmentsFinished", status.segmentsFinished))
            assertEquals(goalBefore.optInt("id"), goalAfter.optInt("id"))
            assertFalse(goalAfter.optBoolean("active", true))
            assertEquals(0, status.segmentsFinished)
            assertTrue("No real floor FREE evidence", depthFree > 0)
            assertTrue("No observed obstacle BLOCKED evidence", status.blockedCells > 0)
        } finally {
            instrumentation.runOnMainSync { model.stop(); model.perception.setDepthRequested(false) }
        }
    }
}
