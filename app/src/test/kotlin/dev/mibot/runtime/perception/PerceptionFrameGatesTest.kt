package dev.mibot.runtime.perception

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * analyze() 的帧职责拆分与发布判据的纯 JVM 复核。
 *
 * B2-10：深度是独立消费者，检测器没到期（热降频/被禁用/失败）时深度帧照收，不能被饿死。
 * B2-11：切相机/停止会推高相机世代，旧世代帧一律不发布（防止半切换会话里的撕裂读）。
 */
class PerceptionFrameGatesTest {

    @Test
    fun `depth alone still gets the frame when the detector is not due`() {
        val plan = PerceptionFramePlan.of(previewDue = false, inferenceDue = false, depthDue = true)
        assertFalse(plan.idle)
        assertTrue(plan.convertBitmap)
        assertTrue(plan.feedDepth)
        // 深度帧没有检测框可传，检测器本身不因这一帧被调用。
        assertFalse(plan.runDetector)
        assertFalse(plan.encodePreview)
    }

    @Test
    fun `no consumer due skips bitmap conversion entirely`() {
        val plan = PerceptionFramePlan.of(previewDue = false, inferenceDue = false, depthDue = false)
        assertTrue(plan.idle)
        assertFalse(plan.convertBitmap)
        assertFalse(plan.runDetector)
        assertFalse(plan.feedDepth)
        assertFalse(plan.encodePreview)
    }

    @Test
    fun `depth is never gated by the preview or detector cadence`() {
        for (previewDue in listOf(true, false)) {
            for (inferenceDue in listOf(true, false)) {
                for (depthDue in listOf(true, false)) {
                    val plan = PerceptionFramePlan.of(previewDue, inferenceDue, depthDue)
                    assertEquals(depthDue, plan.feedDepth)
                    assertEquals(inferenceDue, plan.runDetector)
                    assertEquals(previewDue, plan.encodePreview)
                    // 任一消费者到期就必须转位图，否则全部空闲才跳过。
                    assertEquals(previewDue || inferenceDue || depthDue, plan.convertBitmap)
                }
            }
        }
    }

    @Test
    fun `a full frame feeds preview, detector and depth together`() {
        val plan = PerceptionFramePlan.of(previewDue = true, inferenceDue = true, depthDue = true)
        assertFalse(plan.idle)
        assertTrue(plan.convertBitmap)
        assertTrue(plan.encodePreview)
        assertTrue(plan.runDetector)
        assertTrue(plan.feedDepth)
    }

    @Test
    fun `a disabled or thermally throttled detector still lets depth through`() {
        // analyze() 把「检测器已禁用 / 热降频 / 未到推理节拍」折算成 inferenceDue=false；
        // 这一帧预览照发、深度照收，只有 2D 检测器不跑——深度不能被检测器状态饿死。
        val plan = PerceptionFramePlan.of(previewDue = true, inferenceDue = false, depthDue = true)
        assertFalse(plan.idle)
        assertTrue(plan.convertBitmap)
        assertTrue(plan.encodePreview)
        assertFalse(plan.runDetector)
        assertTrue(plan.feedDepth)
        // 深度到期与预览是否到期无关：预览也不到期时仍要转位图喂深度。
        val depthOnly = PerceptionFramePlan.of(previewDue = false, inferenceDue = false, depthDue = true)
        assertTrue(depthOnly.convertBitmap)
        assertTrue(depthOnly.feedDepth)
    }

    @Test
    fun `a frame from the previous camera generation is never published`() {
        assertTrue(frameStillCurrent(activeIsSession = true, cameraOpen = true, failed = false,
            sessionGeneration = 4L, frameGeneration = 4L))
        // 会话被换掉：切相机/停止后旧 session 的帧不能发布。
        assertFalse(frameStillCurrent(false, cameraOpen = true, failed = false,
            sessionGeneration = 4L, frameGeneration = 4L))
        // 相机正在切换：cameraOpen 已置 false。
        assertFalse(frameStillCurrent(true, cameraOpen = false, failed = false,
            sessionGeneration = 4L, frameGeneration = 4L))
        assertFalse(frameStillCurrent(true, cameraOpen = true, failed = true,
            sessionGeneration = 4L, frameGeneration = 4L))
        // 世代被推高：帧是在上一台相机上拍的。
        assertFalse(frameStillCurrent(true, cameraOpen = true, failed = false,
            sessionGeneration = 5L, frameGeneration = 4L))
        assertFalse(frameStillCurrent(true, cameraOpen = true, failed = false,
            sessionGeneration = 4L, frameGeneration = 5L))
    }
}
