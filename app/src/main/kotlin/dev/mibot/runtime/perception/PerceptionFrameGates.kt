package dev.mibot.runtime.perception

/**
 * 一帧分析影像的消费者拆分（纯函数，JVM 单测直接复核）。
 *
 * 深度是独立消费者：2D 检测器的采样节拍（热降频、检测器被禁用/失败、正在跳帧）不能把深度帧
 * 饿死；只有深度到期时就只喂深度，检测框作为额外障碍来源缺省为空。三个 `*Due` 由
 * [AndroidPerception.analyze] 按帧龄/热状态算出，这里只决定谁拿这一帧。
 */
internal data class AnalyzeFramePlan(
    val convertBitmap: Boolean,
    val encodePreview: Boolean,
    val runDetector: Boolean,
    val feedDepth: Boolean,
) {
    /** 这一帧对三者都没用：不转位图，直接记一次 skip。 */
    val idle: Boolean get() = !convertBitmap
}

internal object PerceptionFramePlan {
    fun of(previewDue: Boolean, inferenceDue: Boolean, depthDue: Boolean): AnalyzeFramePlan =
        AnalyzeFramePlan(
            convertBitmap = previewDue || inferenceDue || depthDue,
            encodePreview = previewDue,
            runDetector = inferenceDue,
            feedDepth = depthDue,
        )
}

/**
 * 这一帧是否仍属于当前会话与当前相机世代。
 *
 * 调用方必须持有会话锁（`gate`）再读字段：切相机/停止/失败都会在同一把锁里推高
 * `cameraGeneration`，所以世代不等就说明帧在切换途中的旧相机上拍的，不能发布。
 */
internal fun frameStillCurrent(
    activeIsSession: Boolean,
    cameraOpen: Boolean,
    failed: Boolean,
    sessionGeneration: Long,
    frameGeneration: Long,
): Boolean = activeIsSession && cameraOpen && !failed && sessionGeneration == frameGeneration
