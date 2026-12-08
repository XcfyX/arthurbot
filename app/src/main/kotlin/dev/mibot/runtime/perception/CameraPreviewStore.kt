package dev.mibot.runtime.perception

/**
 * 相机错误串的唯一口径。
 *
 * `WorldState.perception.error` 用规范串 `PermissionDenied`（core 的 `PerceptionHealth` 按这个
 * 大小写识别）；预览失效与视频可用性判据曾经各写各的 `PERMISSION_DENIED`，于是权限拒绝时
 * 预览缓存没有被清，界面继续显示上一帧。两处都改从这里取。
 */
internal object CameraFailureText {
    /** 与 core `PerceptionSnapshot` 完全一致的规范串。 */
    const val PERMISSION_DENIED = "PermissionDenied"

    /** 相机级故障（不是“画面被遮挡”，也不是检测器/推理健康）才让缓存的 JPEG 失效。`null` 不算故障。 */
    fun invalidatesPreview(error: String?): Boolean =
        error != null && ((error.startsWith("Camera") && error != "CameraObscured") || error == PERMISSION_DENIED)
}

/** One bounded JPEG from the existing analyzer. No camera or command access. */
class CameraPreviewStore {
    data class Frame(val id: Long, val capturedAtMs: Long, val width: Int, val height: Int, val jpeg: ByteArray)
    data class Status(
        val permission: String, val requested: Boolean, val foreground: Boolean,
        val running: Boolean, val healthy: Boolean?, val live: Boolean, val reason: String?,
        val frameAgeMs: Long?, val frameId: Long?, val width: Int?, val height: Int?,
        val source: String = "CAMERAX_FRONT", val mirrored: Boolean = false,
        val maxFps: Int = TARGET_FPS, val maxDimension: Int = MAX_DIMENSION,
        val maxJpegBytes: Int = MAX_JPEG_BYTES, val staleAfterMs: Long = STALE_MS,
        val version: Int = 1, val bootId: String = BOOT_ID,
    )
    data class Snapshot(val status: Status, val frame: Frame?)

    private var generation = 0L
    private var frame: Frame? = null
    private var lastAttemptAtMs: Long? = null
    private var error: String? = null

    @Synchronized fun invalidate(reason: String? = null): Long {
        generation++
        frame = null
        error = reason
        return generation
    }

    @Synchronized fun beginFrame(nowMs: Long): Long? {
        if (lastAttemptAtMs?.let { nowMs - it < FRAME_INTERVAL_MS } == true) return null
        lastAttemptAtMs = nowMs
        return generation
    }

    @Synchronized fun publish(epoch: Long, value: Frame) {
        if (epoch != generation) return
        if (value.width !in 1..MAX_DIMENSION || value.height !in 1..MAX_DIMENSION ||
            value.jpeg.isEmpty() || value.jpeg.size > MAX_JPEG_BYTES) {
            frame = null
            error = "ENCODING_FAILED"
            return
        }
        frame = value
        error = null
    }

    @Synchronized fun snapshot(nowMs: Long, permission: Boolean, requested: Boolean, foreground: Boolean,
        running: Boolean, healthy: Boolean?, failure: String?, source: String = "CAMERAX_FRONT"): Snapshot {
        val blocked = when {
            !permission -> "PERMISSION_DENIED"
            !requested -> "DISABLED"
            !foreground -> "BACKGROUND"
            !running -> "NOT_RUNNING"
            else -> null
        }
        // Frame delivery is camera-specific: AI inference health is not video availability.
        // An obscured scene, slow detector or absent inference must not discard valid JPEG frames.
        val cameraFailure = failure?.takeIf { CameraFailureText.invalidatesPreview(it) }
        if (blocked != null || cameraFailure != null) invalidate(blocked ?: cameraFailure)
        val current = frame
        val age = current?.let { nowMs - it.capturedAtMs }
        val reason = blocked ?: when {
            cameraFailure != null -> cameraFailure
            current == null -> error ?: "NO_FRAME"
            age == null || age < 0 || age > STALE_MS -> "FRAME_STALE"
            else -> null
        }
        return Snapshot(Status(if (permission) "GRANTED" else "DENIED", requested, foreground,
            running && blocked == null, healthy.takeIf { blocked == null }, reason == null, reason,
            age?.takeIf { it >= 0 }, current?.id, current?.width, current?.height,
            source = source, mirrored = false), current.takeIf { reason == null })
    }

    companion object {
        const val MAX_DIMENSION = 640
        const val MAX_JPEG_BYTES = 256 * 1024
        const val TARGET_FPS = 25
        const val FRAME_INTERVAL_MS = 1000L / TARGET_FPS
        const val STALE_MS = 2200L
        private val BOOT_ID = java.util.UUID.randomUUID().toString()
    }
}
