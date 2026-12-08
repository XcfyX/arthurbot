package dev.mibot.core.link

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt

/** The finite-goal HTTP grammar used by the 2026-10-28 ESP firmware. */
object EspFiniteGoal {
    const val MAX_SEGMENTS = 16
    const val MAX_HTTP_COMMAND_LENGTH = 384
    const val MAX_GOAL_DURATION_MS = 600_000L

    /** Match the ESP controller's motion-sized conservative time budget. */
    fun budgetMs(steps: List<Step>): Long = steps.sumOf { step ->
        when (step) {
            is Step.Move -> 1_500L + kotlin.math.abs(step.millimetres.toLong()) * 25L
            is Step.Turn -> 4_000L + kotlin.math.abs(step.degrees.toLong()) * 50L
            is Step.Arc -> {
                val arcLength = kotlin.math.abs(step.degrees.toLong()) * step.radiusMm * 1745L / 100_000L
                2_000L + arcLength * 25L
            }
        }
    }
    sealed interface Step {
        data class Move(val millimetres: Int, val pwm: Int) : Step
        data class Turn(val degrees: Int) : Step
        data class Arc(val radiusMm: Int, val degrees: Int, val pwm: Int) : Step
    }

    /** The firmware accepts whole degrees; the returned distance can differ through rounding. */
    fun arcDegrees(radiusMm: Int, lengthMm: Int, left: Boolean): Int? {
        if (radiusMm !in 50..5000 || lengthMm <= 0) return null
        val degrees = (lengthMm.toDouble() * 180.0 / (PI * radiusMm)).roundToInt()
        return degrees.takeIf { it in 1..359 }?.let { if (left) it else -it }
    }

    fun encode(id: Int, steps: List<Step>): String? {
        if (id <= 0 || steps.isEmpty() || steps.size > MAX_SEGMENTS) return null
        val segments = steps.map { step ->
            when (step) {
                is Step.Move -> if (step.millimetres in -30000..30000 && abs(step.millimetres) >= (if (steps.size == 1) 10 else 1) && step.pwm in 30..200)
                    "M${step.millimetres}/${step.pwm}" else return null
                is Step.Turn -> if (step.degrees in -359..359 && step.degrees != 0) "T${step.degrees}" else return null
                is Step.Arc -> if (step.radiusMm in 50..5000 && step.degrees in -359..359 && step.degrees != 0 &&
                    (step.pwm in 30..200 || step.pwm in -200..-30))
                    "A${step.radiusMm}/${step.degrees}/${step.pwm}" else return null
            }
        }
        val command = if (steps.size == 1) when (val step = steps.single()) {
            is Step.Move -> "MOVE ${step.millimetres} ${step.pwm} $id"
            is Step.Turn -> "ROT ${step.degrees} $id"
            is Step.Arc -> "ARC ${step.radiusMm} ${step.degrees} ${step.pwm} $id"
        } else "TASK $id ${segments.size} ${segments.joinToString(" ")}"
        return command.takeIf { it.length <= MAX_HTTP_COMMAND_LENGTH && budgetMs(steps) <= MAX_GOAL_DURATION_MS }
    }
}
