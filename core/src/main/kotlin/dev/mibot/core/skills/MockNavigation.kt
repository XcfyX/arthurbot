package dev.mibot.core.skills

import dev.mibot.core.body.BodyService
import dev.mibot.core.events.EventJournal
import dev.mibot.core.state.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.*

/** Bounded mock-only feedback controller. Camera boxes never establish metric locations. */
class MockNavigation(private val world: WorldStateStore, private val body: BodyService,
    private val journal: EventJournal) {
    private val generation = AtomicLong(world.value.navigation.goalSequence)

    suspend fun execute(skill: Skill): SkillResult {
        val context = currentCoroutineContext()
        context.ensureActive()
        val token = generation.incrementAndGet()
        val target = when (skill) {
            is Skill.GoTo -> NavTarget("location:${skill.location.name}", skill.location.name, skill.location)
            is Skill.Approach -> findTarget(skill.targetId)
            is Skill.Follow -> findTarget(skill.targetId)
            is Skill.Search -> findTarget(skill.targetId)
            else -> null
        }
        world.update { context.ensureActive(); it.copy(navigation = it.navigation.copy(target = target,
            status = NavigationStatus.PLANNING, detail = "MOCK_ONLY:${skill.id}", simulated = true, goalSequence = token)) }
        try {
            val result = withTimeoutOrNull(15_000) {
                unavailable()?.let { return@withTimeoutOrNull it }
                invalid(skill)?.let { return@withTimeoutOrNull it }
                when (skill) {
                    is Skill.GoTo -> goTo(token, skill.location)
                    is Skill.Approach -> target?.location?.let { goTo(token, it) } ?: unknownLocation()
                    is Skill.Follow -> target?.location?.let { goTo(token, it, oneStep = true) } ?: unknownLocation()
                    is Skill.BackAway -> primitive(token, Skill.Move(-skill.distanceM, .2))
                    is Skill.RotateTo -> rotateTo(token, skill.headingRad)
                    is Skill.Search -> {
                        val scan = primitive(token, Skill.Rotate(PI / 2))
                        if (scan.result == ActionResult.SUCCESS) SkillResult(ActionResult.UNAVAILABLE,
                            "模拟搜索转向完成；没有定位或目标重获证据，不能确认找到目标") else scan
                    }
                    Skill.Explore -> {
                        val turn = primitive(token, Skill.Rotate(PI / 4))
                        if (turn.result == ActionResult.SUCCESS) primitive(token, Skill.Move(.2, .2)) else turn
                    }
                    else -> SkillResult(ActionResult.BLOCKED, "不是导航 Skill")
                }
            } ?: SkillResult(ActionResult.TIMEOUT, "模拟导航达到15秒截止时间；没有重试动作")
            context.ensureActive()
            val status = when (result.result) {
                ActionResult.SUCCESS -> if (skill is Skill.GoTo || skill is Skill.Approach) NavigationStatus.ARRIVED else NavigationStatus.IDLE
                ActionResult.BLOCKED -> NavigationStatus.BLOCKED
                ActionResult.CANCELLED -> NavigationStatus.CANCELLED
                ActionResult.UNAVAILABLE -> NavigationStatus.UNAVAILABLE
                else -> NavigationStatus.FAILED
            }
            world.update {
                context.ensureActive()
                if (it.navigation.goalSequence != token || it.navigation.status == NavigationStatus.CANCELLED) it
                else it.copy(body = body.state.value, navigation = it.navigation.copy(status = status, detail = result.detail))
            }
            journal.record("navigation", "MockNavigationResult", state = skill.id, result = result.result.name, error = result.detail)
            return result
        } catch (cancelled: CancellationException) {
            world.update {
                if (it.navigation.goalSequence != token || it.navigation.status == NavigationStatus.CANCELLED) it
                else it.copy(navigation = it.navigation.copy(status = NavigationStatus.CANCELLED, detail = "MOCK_GOAL_CANCELLED"))
            }
            throw cancelled
        }
    }

    private fun findTarget(id: String): NavTarget? = world.value.navigation.let {
        it.lastKnownTargets.lastOrNull { target -> target.id == id } ?: it.target?.takeIf { target -> target.id == id }
    }
    private fun unknownLocation() = SkillResult(ActionResult.UNAVAILABLE, "目标没有已知模拟坐标；视觉位置不能转换为米制位置")
    private fun unavailable(): SkillResult? = body.state.value.let {
        if (it.bodyType != BodyType.MOCK || !it.pose.simulated || !listOf(it.pose.xM, it.pose.yM, it.pose.headingRad).all(Double::isFinite))
            SkillResult(ActionResult.UNAVAILABLE, "导航只支持有明确模拟位姿的 MockBody；真实定位尚不可用") else null
    }
    private fun invalid(skill: Skill): SkillResult? = ExecutionValidator.validate(skill, world.value.copy(body = body.state.value))
        ?.let { SkillResult(ActionResult.BLOCKED, it) }

    private suspend fun primitive(token: Long, skill: Skill): SkillResult {
        val context = currentCoroutineContext()
        context.ensureActive()
        if (world.value.navigation.goalSequence != token || world.value.navigation.status == NavigationStatus.CANCELLED)
            return SkillResult(ActionResult.CANCELLED, "导航目标已取消或替换")
        unavailable()?.let { return it }
        invalid(skill)?.let { return it }
        val pose = body.state.value.pose
        if (skill is Skill.Move && (abs(pose.xM + cos(pose.headingRad) * skill.distanceM) > 3 ||
            abs(pose.yM + sin(pose.headingRad) * skill.distanceM) > 3)) return SkillResult(ActionResult.BLOCKED, "模拟工作空间边界阻止移动")
        world.update { context.ensureActive(); if (it.navigation.goalSequence != token) it else
            it.copy(navigation = it.navigation.copy(status = NavigationStatus.MOVING), body = body.state.value) }
        context.ensureActive()
        val result = when (skill) {
            is Skill.Move -> body.move(skill.distanceM, skill.speedMps)
            is Skill.Rotate -> body.rotate(skill.angleRad)
            else -> ActionResult.BLOCKED
        }
        context.ensureActive()
        return SkillResult(result, "模拟导航 ${skill.id}：$result；位姿来源为 MockBody")
    }

    private suspend fun rotateTo(token: Long, heading: Double): SkillResult {
        val delta = angle(heading - body.state.value.pose.headingRad)
        return if (abs(delta) < .001) SkillResult(ActionResult.SUCCESS, "模拟朝向已满足") else primitive(token, Skill.Rotate(delta))
    }
    private suspend fun goTo(token: Long, location: NavLocation, oneStep: Boolean = false): SkillResult {
        if (!location.simulated) return unknownLocation()
        val initial = body.state.value.pose
        if (hypot(location.xM - initial.xM, location.yM - initial.yM) > 2.0)
            return SkillResult(ActionResult.BLOCKED, "模拟目标超过本次2米行程上限")
        var travelled = 0.0
        // ponytail: small deterministic controller; real navigation needs verified odometry and an audited adapter.
        repeat(8) {
            currentCoroutineContext().ensureActive()
            val pose = body.state.value.pose
            val dx = location.xM - pose.xM
            val dy = location.yM - pose.yM
            val remaining = hypot(dx, dy)
            if (remaining <= .03) return SkillResult(ActionResult.SUCCESS, "已到达模拟位置 ${location.name}；误差≤3厘米")
            val turn = angle(atan2(dy, dx) - pose.headingRad)
            val step = minOf(.3, remaining)
            val result = if (abs(turn) > .02) primitive(token, Skill.Rotate(turn)) else {
                if (travelled + step > 2.0 + .00001) return SkillResult(ActionResult.BLOCKED, "模拟导航累计行程上限")
                travelled += step
                primitive(token, Skill.Move(step, .2))
            }
            if (result.result != ActionResult.SUCCESS) return result
            if (oneStep && abs(turn) <= .02) return SkillResult(ActionResult.SUCCESS, "模拟跟随完成一个≤30厘米步骤；不持续追随")
        }
        val pose = body.state.value.pose
        return if (hypot(location.xM - pose.xM, location.yM - pose.yM) <= .03)
            SkillResult(ActionResult.SUCCESS, "已到达模拟位置 ${location.name}；误差≤3厘米")
        else SkillResult(ActionResult.BLOCKED, "模拟导航8步上限；目标尚未到达")
    }
    private fun angle(value: Double) = atan2(sin(value), cos(value))
}
