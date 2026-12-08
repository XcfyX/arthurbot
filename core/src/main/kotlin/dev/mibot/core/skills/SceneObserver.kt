package dev.mibot.core.skills

/**
 * `observe_scene` 在技能层的窄接口：一次"拍一帧并描述场景"的请求。
 *
 * 为什么是一个端口而不是直接调用视觉实现：`:core` 里现有的视觉链路（`ObservationService`）
 * 需要 `FrameSource` 与（可选）视觉模型，二者都由 `:app` 的组合根注入；没有注入时技能必须
 * **如实报告不可用**，绝不能把"没拍也没问"写成"看到了一切正常"。这也是 [Skill.ObserveScene]
 * 与 `inspect` 的区别：`inspect` 只读已经发布的感知快照，`observe_scene` 要求一次新的观测。
 *
 * 返回的三态与 [GazeOutcome] 同构：描述成功 / 被拒（带原因）/ 不可用。
 */
interface SceneObserver {
    /** [prompt] 只影响提问方式，不改变"必须有新观测"这一要求。 */
    suspend fun observe(prompt: String?): SceneObservation = SceneObservation.Unavailable("视觉观测未接线")
}

sealed interface SceneObservation {
    data class Described(val text: String) : SceneObservation
    data class Refused(val reason: String) : SceneObservation
    data class Unavailable(val reason: String) : SceneObservation
}

/** 默认实现：没有接视觉观测。`observe_scene` 因此返回 UNAVAILABLE，而不是编一段描述。 */
object NoSceneObserver : SceneObserver
