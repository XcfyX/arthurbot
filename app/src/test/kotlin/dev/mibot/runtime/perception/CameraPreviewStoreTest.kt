package dev.mibot.runtime.perception

import dev.mibot.core.perception.PerceptionHealth
import dev.mibot.core.perception.perceptionSnapshot
import dev.mibot.core.state.WorldStateStore
import org.junit.Assert.*
import org.junit.Test

class CameraPreviewStoreTest {
    private val store = CameraPreviewStore()
    private fun publish(at: Long = 1000, epoch: Long = store.beginFrame(at)!!) =
        store.publish(epoch, CameraPreviewStore.Frame(7, at, 640, 480, byteArrayOf(1, 2)))
    private fun read(now: Long = 1000, permission: Boolean = true, requested: Boolean = true,
        foreground: Boolean = true, running: Boolean = true, healthy: Boolean? = true, error: String? = null) =
        store.snapshot(now, permission, requested, foreground, running, healthy, error)

    @Test fun absentFrameIsUnknownAndNeverZeroAge() {
        val result = read()
        assertFalse(result.status.live)
        assertNull(result.status.frameAgeMs)
        assertNull(result.frame)
    }

    @Test fun expiresAtMonotonicBoundaryWithoutProducerUpdate() {
        publish()
        assertTrue(read(3200).status.live)
        assertEquals("FRAME_STALE", read(3201).status.reason)
        assertNull(read(3201).frame)
        assertFalse(read(999).status.live)
    }

    @Test fun stopRestartAndLateEncoderCannotResurrectFrame() {
        val epoch = store.beginFrame(1000)!!
        store.invalidate()
        publish(epoch = epoch)
        assertNull(read().frame)
        publish(1500)
        assertTrue(read(1500).status.live)
        store.invalidate()
        assertNull(read(1500).frame)
    }

    @Test fun permissionBackgroundDisabledAndClosedCameraDiscardCachedFrame() {
        for ((index, reason) in listOf("PERMISSION_DENIED", "BACKGROUND", "DISABLED", "NOT_RUNNING").withIndex()) {
            store.invalidate()
            val at = 1000L + index * 1000
            val epoch = store.beginFrame(at)!!
            publish(at, epoch)
            val result = read(now = at, permission = reason != "PERMISSION_DENIED", foreground = reason != "BACKGROUND",
                requested = reason != "DISABLED", running = reason != "NOT_RUNNING")
            assertEquals(reason, result.status.reason)
            assertNull(result.frame)
            publish(at, epoch)
            assertNull(read(at).frame)
        }
    }

    @Test fun detectorHealthDoesNotSuppressValidCameraFrames() {
        publish()
        assertNotNull(read(1000, healthy = null).frame)
        assertNotNull(read(1000, healthy = false, error = "CameraObscured").frame)
        assertTrue(read(1000, healthy = false, error = "FrameStale").status.live)
    }

    @Test fun genuineCameraFailureClearsCachedFrames() {
        publish()
        assertNull(read(1000, error = "CameraInUse").frame)
        assertFalse(read(1000).status.live)
        publish(1500)
        assertTrue(read(1500).status.live)
    }

    @Test fun unmirroredPreviewMetadataTracksSelectedLens() {
        publish()
        val front = store.snapshot(1000, true, true, true, true, true, null, source = "CAMERAX_FRONT")
        assertTrue(front.status.live)
        assertFalse(front.status.mirrored)
        assertEquals("CAMERAX_FRONT", front.status.source)
        val back = store.snapshot(1000, true, true, true, true, true, null, source = "CAMERAX_BACK")
        assertTrue(back.status.live)
        assertFalse(back.status.mirrored)
        assertEquals("CAMERAX_BACK", back.status.source)
    }

    @Test fun frameRateAndMemoryAreBounded() {
        publish()
        assertNull(store.beginFrame(1039))
        val epoch = store.beginFrame(1040)!!
        store.publish(epoch, CameraPreviewStore.Frame(8, 1040, 641, 480, byteArrayOf(1)))
        assertNull(read(1040).frame)
        store.publish(epoch, CameraPreviewStore.Frame(8, 1040, 640, 480, ByteArray(256 * 1024 + 1)))
        assertNull(read(1040).frame)
        store.publish(epoch, CameraPreviewStore.Frame(8, 1040, 640, 480, byteArrayOf()))
        assertNull(read(1040).frame)
        store.invalidate()
        assertNull(store.beginFrame(1041)) // Errors/restarts cannot bypass the 25fps limit.
    }

    @Test fun permissionDenialClearsTheCachedPreviewUnderTheCanonicalError() {
        publish()
        // AndroidPerception.permissionDenied() 把世界状态 error 写成规范串 `PermissionDenied`；
        // 旧判据写的是全大写 `PERMISSION_DENIED`，于是权限被拒时预览缓存一直留着上一帧。
        val denied = read(1000, error = CameraFailureText.PERMISSION_DENIED)
        assertNull(denied.frame)
        assertFalse(denied.status.live)
        assertEquals(CameraFailureText.PERMISSION_DENIED, denied.status.reason)
        // 失效后旧帧不能复活，相机恢复后才重新直播。
        publish(1500)
        assertTrue(read(1500).status.live)
    }

    @Test fun onlyCameraLevelFailuresInvalidateTheCachedPreview() {
        assertFalse(CameraFailureText.invalidatesPreview(null))
        // 画面被遮挡、帧龄超时、检测器健康都不是“相机坏了”，不能丢有效 JPEG。
        assertFalse(CameraFailureText.invalidatesPreview("CameraObscured"))
        assertFalse(CameraFailureText.invalidatesPreview("FrameStale"))
        assertFalse(CameraFailureText.invalidatesPreview("DetectorUnavailable"))
        // 相机级故障必须让缓存失效。
        assertTrue(CameraFailureText.invalidatesPreview("CameraInUse"))
        assertTrue(CameraFailureText.invalidatesPreview("CameraInitFailed"))
        assertTrue(CameraFailureText.invalidatesPreview("CameraError:3"))
        assertTrue(CameraFailureText.invalidatesPreview(CameraFailureText.PERMISSION_DENIED))
    }

    @Test fun theCanonicalPermissionStringIsTheOneCoreDecodes() {
        // 两处口径必须一致：app 的预览判据与 core 的 PerceptionHealth 用同一个串。
        val world = WorldStateStore()
        world.update { it.copy(perception = it.perception.copy(
            error = CameraFailureText.PERMISSION_DENIED)) }
        assertEquals(PerceptionHealth.PERMISSION_DENIED,
            world.value.perceptionSnapshot(1_000L).camera.health)
    }

    @Test fun cameraSwitchInvalidatesTheCachedFrameAndRejectsTheOldEpoch() {
        val before = store.beginFrame(1000)!!
        store.publish(before, CameraPreviewStore.Frame(1, 1000, 640, 480, byteArrayOf(1)))
        assertTrue(read(1000).status.live)

        // switchCamera() 在解绑前显式 invalidate("SWITCHING_CAMERA")：切换期间旧镜头的帧不能继续对外。
        store.invalidate("SWITCHING_CAMERA")
        val switched = read(1000)
        assertNull(switched.frame)
        assertFalse(switched.status.live)
        assertEquals("SWITCHING_CAMERA", switched.status.reason)
        // 切换前开始的编码任务带旧 epoch 回来，不能复活旧镜头画面。
        store.publish(before, CameraPreviewStore.Frame(2, 1000, 640, 480, byteArrayOf(1)))
        assertNull(read(1000).frame)
        // 新镜头绑定后重新起帧即可直播。
        val after = store.beginFrame(1500)!!
        store.publish(after, CameraPreviewStore.Frame(3, 1500, 640, 480, byteArrayOf(1)))
        assertTrue(read(1500).status.live)
    }

    @Test fun cameraSwitchFailuresAreCameraLevelAndClearThePreview() {
        // 换镜头失败/回退失败都写进世界状态 error，必须以相机级故障处理，缓存帧不能留着冒充新镜头。
        assertTrue(CameraFailureText.invalidatesPreview("CameraSwitchRestoreFailed"))
        assertTrue(CameraFailureText.invalidatesPreview("CameraSwitchRestoreCameraError"))
        // 画面被遮挡不是“相机坏了”，仍不能丢有效 JPEG。
        assertFalse(CameraFailureText.invalidatesPreview("CameraObscured"))
    }

    @Test fun theLegacyUppercasePermissionCodeIsNotTheCanonicalFailureCode() {
        // 旧代码写全大写 PERMISSION_DENIED，导致权限被拒时预览缓存不清；这里钉住两种串的区别，
        // 防止有人“统一”回大写：
        assertFalse(CameraFailureText.invalidatesPreview("PERMISSION_DENIED"))
        publish()
        assertNotNull(read(1000, permission = true, error = "PERMISSION_DENIED").frame)
        // 只有 core 解码的规范串才让缓存失效。
        assertNull(read(1000, permission = true, error = CameraFailureText.PERMISSION_DENIED).frame)
    }
}
