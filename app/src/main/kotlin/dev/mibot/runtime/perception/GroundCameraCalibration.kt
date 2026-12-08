package dev.mibot.runtime.perception

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import dev.mibot.core.vision.CameraIntrinsics
import dev.mibot.core.vision.groundContactPrincipalPointY
import kotlin.math.PI

/**
 * One-time installation measurements + camera2 lens metadata.
 *
 * CameraX may crop its stream: these parameters are deliberately DEBUG-ONLY
 * candidates until checked against measured distances on the Mi 9.
 * No default mount height/pitch is invented.
 */
internal object GroundCameraCalibration {
    private const val PREFS = "mibot_ground_camera"
    private fun key(front: Boolean, field: String) =
        (if (front) "front_" else "rear_") + field

    data class Mount(val heightM: Double, val pitchDownDeg: Double,
        val forwardM: Double, val leftM: Double)

    fun readMount(context: Context, front: Boolean): Mount? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(key(front, "height_m")) || !prefs.contains(key(front, "pitch_deg")))
            return null
        val h = prefs.getFloat(key(front, "height_m"), Float.NaN).toDouble()
        val pitch = prefs.getFloat(key(front, "pitch_deg"), Float.NaN).toDouble()
        if (!h.isFinite() || h !in 0.04..2.0 || !pitch.isFinite() || pitch !in -30.0..75.0)
            return null
        val forward = prefs.getFloat(key(front, "forward_m"), Float.NaN).toDouble()
        val left = prefs.getFloat(key(front, "left_m"), Float.NaN).toDouble()
        if (!forward.isFinite() || !left.isFinite() ||
            forward !in -0.5..0.5 || left !in -0.5..0.5) return null
        return Mount(h, pitch, forward, left)
    }

    fun save(context: Context, front: Boolean, heightCm: Double, pitchDeg: Double,
        forwardCm: Double = Double.NaN, leftCm: Double = Double.NaN): Boolean {
        if (!heightCm.isFinite() || heightCm !in 4.0..200.0 ||
            !pitchDeg.isFinite() || pitchDeg !in -30.0..75.0 ||
            !forwardCm.isFinite() || forwardCm !in -50.0..50.0 ||
            !leftCm.isFinite() || leftCm !in -50.0..50.0) return false
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return prefs.edit()
            .putFloat(key(front, "height_m"), (heightCm / 100.0).toFloat())
            .putFloat(key(front, "pitch_deg"), pitchDeg.toFloat())
            .putFloat(key(front, "forward_m"), (forwardCm / 100).toFloat())
            .putFloat(key(front, "left_m"), (leftCm / 100).toFloat())
            .remove(key(front, "check_first"))
            .remove(key(front, "check_first_at"))
            .remove(key(front, "optical_cy_fraction"))
            .remove(key(front, "optical_aspect"))
            .remove(key(front, "check_class"))
            .remove(key(front, "verified"))
            .commit()
    }

    /** Requiring two different measured ranges prevents a single coincidental fit. */
    fun verified(context: Context, front: Boolean): Boolean {
        val mount = readMount(context, front) ?: return false
        return mount.heightM > 0.0 && context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(key(front, "verified"), false)
    }

    fun checkAgainstTape(
        context: Context, front: Boolean, inferredM: Double,
        actualM: Double, capturedAtMs: Long,
        bottomFraction: Double, imageWidth: Int, imageHeight: Int, objectClass: String,
    ): String {
        if (readMount(context, front) == null) return "先保存安装参数"
        if (!inferredM.isFinite() || !actualM.isFinite() || actualM !in .20..2.0 ||
            capturedAtMs <= 0) return "无效的测距样本"
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.contains(key(front, "check_first"))) {
            val camera = read(context, front, imageWidth, imageHeight) ?: return "镜头参数不可用"
            val cy = groundContactPrincipalPointY(bottomFraction, actualM, camera)
                ?: return "所需光学中心修正超出范围，请核对光心高度、姿态和接地点"
            if (!prefs.edit().putFloat(key(front, "optical_cy_fraction"), (cy / imageHeight).toFloat())
                .putFloat(key(front, "optical_aspect"), imageWidth.toFloat() / imageHeight)
                .putFloat(key(front, "check_first"), actualM.toFloat())
                .putLong(key(front, "check_first_at"), capturedAtMs)
                .putString(key(front, "check_class"), objectClass)
                .putBoolean(key(front, "verified"), false).commit()) return "标定参数保存失败"
            return "第一处已记录并拟合光学中心；换一个至少相差30cm的距离独立核验"
        }
        if (objectClass != prefs.getString(key(front, "check_class"), null))
            return "请使用同类落地物体核验接地点"
        val error = kotlin.math.abs(inferredM - actualM)
        if (error > maxOf(.10, actualM * .20)) return "距离误差超出 20%，需重新调整安装参数"
        if (verified(context, front)) return "两处距离已验证"
        val previous = prefs.getFloat(key(front, "check_first"), Float.NaN).toDouble()
        val at = prefs.getLong(key(front, "check_first_at"), 0L)
        if (!previous.isFinite() || at <= 0 || capturedAtMs <= at ||
            kotlin.math.abs(previous - actualM) < .30) {
            return "第一处已记录；换一个至少相差30cm的距离再测"
        }
        prefs.edit().putBoolean(key(front, "verified"), true).apply()
        return "两处距离核对通过；仅代表接地点测距标定通过"
    }

    /**
     * Returns null if lens data is unavailable. No guessed focal length allowed.
     * Pixel focal length is an approximation for the selected CameraX stream;
     * actual cropped FoV must be checked in the known-distance acceptance step.
     */
    fun read(context: Context, front: Boolean, width: Int, height: Int): CameraIntrinsics? {
        if (width <= 0 || height <= 0) return null
        val mount = readMount(context, front) ?: return null
        return runCatching {
            val manager = context.getSystemService(CameraManager::class.java)
            val facing = if (front) CameraCharacteristics.LENS_FACING_FRONT
                else CameraCharacteristics.LENS_FACING_BACK
            val camera = manager.cameraIdList.firstNotNullOfOrNull { id ->
                val info = manager.getCameraCharacteristics(id)
                if (info.get(CameraCharacteristics.LENS_FACING) == facing) info else null
            } ?: return null
            val focalMm = camera.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()?.toDouble() ?: return null
            val sensor = camera.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
                ?: return null
            // In portrait, the optical sensor's horizontal axis becomes image Y.
            val sensorHeightMm = if (height > width) sensor.width.toDouble()
                else sensor.height.toDouble()
            if (focalMm <= 0.0 || sensorHeightMm <= 0.0) return null
            val focalYpx = focalMm * height / sensorHeightMm
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val aspect = prefs.getFloat(key(front, "optical_aspect"), Float.NaN).toDouble()
            if (aspect.isFinite() && kotlin.math.abs(aspect - width.toDouble() / height) > .01)
                return null
            val cy = prefs.getFloat(key(front, "optical_cy_fraction"), .5f).toDouble()
            if (!cy.isFinite() || cy !in .4.. .6) return null
            CameraIntrinsics(
                focalLengthPx = focalYpx,
                imageWidthPx = width,
                imageHeightPx = height,
                principalPointXPx = width * .5,
                principalPointYPx = height * cy,
                cameraHeightM = mount.heightM,
                pitchDownRad = mount.pitchDownDeg * PI / 180,
                pitchUncertaintyRad = .06,
                bottomEdgeUncertaintyPx = 5.0
            ).takeIf { it.isUsable() }
        }.getOrNull()
    }
}
