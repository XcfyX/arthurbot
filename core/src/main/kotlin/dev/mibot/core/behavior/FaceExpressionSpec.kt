package dev.mibot.core.behavior

import dev.mibot.core.state.FaceExpression
import dev.mibot.core.state.OverlayAnchor
import dev.mibot.core.state.OverlayType
import dev.mibot.core.state.SymbolAnimation

/**
 * Frozen face catalogue (§1 of the 2026-11-29 face work order).
 *
 * 60 rows: the 22 base rows, every still-valid extension row, and the TRACKING compatibility row that
 * reuses #22 geometry + G4 gaze. Retired numbers 26/47/48/60/61 never appear and must never be reused.
 *
 * This is data, not drawing logic. The Phase 2 renderer interpolates these values; it must not
 * `when (expression)` its way through per-enum draws. Phase 1 only publishes the catalogue and lets
 * [FaceEngine] arbitrate.
 */
enum class FacePriority { P0, P1, P2, P3, P4, P5 }

enum class EyeShape { OVAL, STAR_4, HEART, SPIRAL, CHEVRON_SQUINT, WAVE_HEAT, SCAN_BAR }

enum class MouthShape { NONE, ARC, OPEN_O, WAVY, VOICE_SYNC }

enum class FaceTint { BASE, WARM_COZY, CYAN_TECH, AMBER_ALERT }

/** Wiring status recorded from §1: active rows, 5 deferred, 2 partial, 1 pending verification. */
enum class FaceRollout { ACTIVE, DEFERRED, PARTIAL, PENDING }

/**
 * One eye in U-relative units: `widthRatio`/`heightRatio` multiply the base eye `w0`/`h0`,
 * `cornerRadius` is the 0..0.5 corner, `upperLidCut`/`upperLidDegrees` cut and tilt the upper lid,
 * `lowerLidArch` bows the lower lid, offsets are U-relative, `brightness` is the L factor.
 */
data class EyePoseSpec(
    val shape: EyeShape = EyeShape.OVAL,
    val widthRatio: Double = 1.0,
    val heightRatio: Double = 1.0,
    val cornerRadius: Double = 0.5,
    val upperLidCut: Double = 0.0,
    val upperLidDegrees: Double = 0.0,
    val lowerLidArch: Double = 0.0,
    val offsetX: Double = 0.0,
    val offsetY: Double = 0.0,
    val brightness: Double = 1.0,
    /** `+P` highlight from §1. */
    val highlight: Boolean = false,
    /** #64's 90ms shutter blink replaces the ordinary blink timeline. */
    val shutterBlink: Boolean = false,
)

/** Left/right eyes. Asymmetric rows supply both; symmetric rows pass one and reuse it. */
data class EyePairSpec(val left: EyePoseSpec, val right: EyePoseSpec = left)

data class MouthPoseSpec(
    val shape: MouthShape = MouthShape.NONE,
    /** U-relative mouth width; 0 with [MouthShape.NONE] means no mouth. */
    val width: Double = 0.0,
    /** Positive = smile, negative = downturn. */
    val curvature: Double = 0.0,
)

/**
 * Catalogue overlay. `durationMs == 0` means "stay while the expression does"; [periodMs] is the loop
 * period for ZZZ/SPINNER-style animation. Anchors are resolved by the renderer inside the face box.
 */
data class FaceOverlaySpec(
    val type: OverlayType = OverlayType.NONE,
    val anchor: OverlayAnchor = OverlayAnchor.TOP_RIGHT,
    val text: String = "",
    val animation: SymbolAnimation = SymbolAnimation.FADE,
    val durationMs: Long = 0L,
    val periodMs: Long = 0L,
)

/**
 * One frozen row. `number` is the §1 number (TRACKING reuses #22); [transitionMs] is the frozen
 * range, not a single tween. [suppressBlink] rows pass `interval = null` to [BlinkController].
 */
data class FaceExpressionSpec(
    val number: Int,
    val expression: FaceExpression,
    val priority: FacePriority,
    val eyes: EyePairSpec,
    val headRollDegrees: Double = 0.0,
    val tint: FaceTint = FaceTint.BASE,
    val mouth: MouthPoseSpec = MouthPoseSpec(),
    val overlay: FaceOverlaySpec = FaceOverlaySpec(),
    val durationMs: Long = 0L,
    val transitionMs: IntRange = 220..320,
    val suppressBlink: Boolean = false,
    val rollout: FaceRollout = FaceRollout.ACTIVE,
    val hint: String = "",
)

object FaceExpressionCatalog {
    const val SIZE = 60
    val RETIRED_NUMBERS = setOf(26, 47, 48, 60, 61)

    private fun eye(
        shape: EyeShape = EyeShape.OVAL,
        w: Double = 1.0, h: Double = 1.0, r: Double = .5,
        cut: Double = 0.0, deg: Double = 0.0, arch: Double = 0.0,
        ox: Double = 0.0, oy: Double = 0.0, brightness: Double = 1.0,
        highlight: Boolean = false, shutter: Boolean = false,
    ) = EyePoseSpec(shape, w, h, r, cut, deg, arch, ox, oy, brightness, highlight, shutter)

    private fun pair(
        shape: EyeShape = EyeShape.OVAL,
        w: Double = 1.0, h: Double = 1.0, r: Double = .5,
        cut: Double = 0.0, deg: Double = 0.0, arch: Double = 0.0,
        ox: Double = 0.0, oy: Double = 0.0, brightness: Double = 1.0,
        highlight: Boolean = false, shutter: Boolean = false,
    ) = EyePairSpec(eye(shape, w, h, r, cut, deg, arch, ox, oy, brightness, highlight, shutter))

    private fun mouth(shape: MouthShape, width: Double = 0.0, curvature: Double = 0.0) =
        MouthPoseSpec(shape, width, curvature)

    private fun overlay(
        type: OverlayType, anchor: OverlayAnchor = OverlayAnchor.TOP_RIGHT, text: String = "",
        animation: SymbolAnimation = SymbolAnimation.FADE, durationMs: Long = 0L, periodMs: Long = 0L,
    ) = FaceOverlaySpec(type, anchor, text, animation, durationMs, periodMs)

    val entries: List<FaceExpressionSpec> = listOf(
        // ------------------------------------------------------------ base 1..22
        FaceExpressionSpec(1, FaceExpression.ALERT, FacePriority.P0,
            pair(w = 1.18, h = 1.16, r = .48, oy = -.02),
            mouth = mouth(MouthShape.ARC, .10, 0.0),
            overlay = overlay(OverlayType.EXCLAMATION, OverlayAnchor.TOP_CENTER, "!"),
            transitionMs = 100..260, hint = "ESTOP_ALERT: safety / emergency / obstacle"),
        FaceExpressionSpec(2, FaceExpression.STARTLED_STUCK, FacePriority.P0,
            pair(w = 1.24, h = .88, r = .42, cut = .14, deg = -14.0, arch = .08, oy = -.03, brightness = .96),
            mouth = mouth(MouthShape.ARC, .12, -.025),
            transitionMs = 120..300, hint = "startle without a cancel"),
        FaceExpressionSpec(3, FaceExpression.SYSTEM_FAULT, FacePriority.P1,
            pair(w = .96, h = .82, r = .36, cut = .24, deg = -16.0, oy = .02, brightness = .72),
            mouth = mouth(MouthShape.ARC, .12, -.020),
            transitionMs = 260..320, hint = "non-safety system fault"),
        FaceExpressionSpec(4, FaceExpression.CONFUSED, FacePriority.P1,
            EyePairSpec(
                eye(w = 1.06, h = 1.04, r = .46, ox = .02, brightness = .76),
                eye(w = .86, h = .78, r = .46, cut = .22, deg = 8.0, ox = .02, brightness = .76)),
            overlay = overlay(OverlayType.QUESTION_MARK, text = "?", durationMs = 1600),
            transitionMs = 300..340, hint = "DISCONNECTED_CONFUSED"),
        FaceExpressionSpec(5, FaceExpression.LISTENING, FacePriority.P2,
            pair(w = 1.08, h = 1.10, arch = .04, oy = -.02, brightness = .98),
            overlay = overlay(OverlayType.VOICE_WAVE_ARC, OverlayAnchor.BOTTOM_CENTER),
            transitionMs = 180..240, hint = "user listening / speaking turn"),
        FaceExpressionSpec(6, FaceExpression.THINKING, FacePriority.P2,
            pair(w = .92, h = .86, r = .44, cut = .18, ox = .06, oy = -.05, brightness = .84),
            overlay = overlay(OverlayType.SPINNER, animation = SymbolAnimation.ROTATE, durationMs = 2400, periodMs = 2400),
            transitionMs = 260..260, hint = "brain running / thinking"),
        FaceExpressionSpec(7, FaceExpression.SPEAKING, FacePriority.P2,
            pair(w = 1.04, h = 1.00, arch = .12, oy = -.01, brightness = .94),
            mouth = mouth(MouthShape.VOICE_SYNC, .14, 0.0),
            overlay = overlay(OverlayType.VOICE_WAVE_ARC, OverlayAnchor.BOTTOM_CENTER),
            transitionMs = 180..240, hint = "robot speaking"),
        FaceExpressionSpec(8, FaceExpression.NOT_UNDERSTOOD, FacePriority.P2,
            EyePairSpec(
                eye(w = 1.08, h = 1.08, r = .46, deg = -6.0, ox = -.02, oy = -.01, brightness = .86),
                eye(w = .88, h = .84, r = .46, cut = .20, deg = 12.0, ox = -.02, oy = -.01, brightness = .86)),
            mouth = mouth(MouthShape.ARC, .09, -.012),
            overlay = overlay(OverlayType.QUESTION_MARK, text = "？", durationMs = 2200),
            durationMs = 2200, transitionMs = 220..280, hint = "ASR / intent miss"),
        FaceExpressionSpec(9, FaceExpression.FOCUSED, FacePriority.P3,
            pair(w = 1.02, h = .80, r = .32, cut = .26, deg = 10.0, oy = -.02, brightness = .92),
            transitionMs = 280..320, hint = "NAV_FOCUSED"),
        FaceExpressionSpec(10, FaceExpression.WAITING, FacePriority.P3,
            pair(w = 1.06, h = 1.04, arch = .06, oy = -.01, brightness = .90),
            overlay = overlay(OverlayType.ELLIPSIS, animation = SymbolAnimation.BREATHE, durationMs = 1600),
            transitionMs = 240..260, hint = "EXPECTANT_WAIT; ellipsis only for skill wait"),
        FaceExpressionSpec(11, FaceExpression.GUIDE_GLANCE, FacePriority.P3,
            pair(w = 1.02, h = .98, r = .48, cut = .04, arch = .04, ox = .09, brightness = .94),
            durationMs = 550, transitionMs = 220..260, hint = "split card S1; G1 locks gx=+0.40"),
        FaceExpressionSpec(12, FaceExpression.EXCITED, FacePriority.P3,
            pair(w = 1.14, h = .96, r = .50, arch = .44, oy = -.03, brightness = 1.0),
            mouth = mouth(MouthShape.ARC, .16, .042),
            durationMs = 2800, transitionMs = 180..340, hint = "DELIGHTED; weigh improvement"),
        FaceExpressionSpec(13, FaceExpression.SUCCESS, FacePriority.P3,
            pair(w = 1.06, h = .86, r = .50, arch = .34, brightness = .94),
            mouth = mouth(MouthShape.ARC, .14, .028),
            durationMs = 2400, transitionMs = 240..340, hint = "SATISFIED; weigh stable"),
        FaceExpressionSpec(14, FaceExpression.EMPATHETIC_SAD, FacePriority.P3,
            pair(w = .92, h = .84, r = .46, cut = .26, deg = -18.0, oy = .04, brightness = .72),
            mouth = mouth(MouthShape.ARC, .12, -.028),
            durationMs = 900, transitionMs = 200..220, hint = "weigh worse; 900ms atomic lock"),
        FaceExpressionSpec(15, FaceExpression.ENCOURAGING, FacePriority.P3,
            pair(w = 1.08, h = .92, r = .38, cut = .16, deg = 14.0, arch = .20, oy = -.02, brightness = .98),
            mouth = mouth(MouthShape.ARC, .15, .034),
            durationMs = 2600, transitionMs = 200..340, hint = "weigh worse after the lock"),
        FaceExpressionSpec(16, FaceExpression.FAREWELL_SMILE, FacePriority.P3,
            pair(w = 1.08, h = .56, r = .50, arch = .54, oy = .01, brightness = .88),
            mouth = mouth(MouthShape.ARC, .12, .022),
            durationMs = 750, transitionMs = 220..380, hint = "card S4 dismissal"),
        FaceExpressionSpec(17, FaceExpression.HAPPY, FacePriority.P4,
            pair(w = 1.10, h = 1.04, r = .50, arch = .30, oy = -.02, brightness = .96),
            mouth = mouth(MouthShape.ARC, .14, .030),
            overlay = overlay(OverlayType.SHORT_TEXT, text = "Hi", durationMs = 900),
            durationMs = 2000, transitionMs = 200..320, hint = "GREETING; Hi only for the first 900ms"),
        FaceExpressionSpec(18, FaceExpression.CURIOUS, FacePriority.P4,
            EyePairSpec(
                eye(w = 1.08, h = 1.06, r = .50, ox = .07, oy = -.02, brightness = .92),
                eye(w = .96, h = .94, r = .50, ox = .07, oy = -.02, brightness = .92)),
            overlay = overlay(OverlayType.QUESTION_MARK, text = "?", durationMs = 1600),
            durationMs = 2400, transitionMs = 260..320, hint = "object inspection"),
        FaceExpressionSpec(19, FaceExpression.HAPPY_INTERACT, FacePriority.P4,
            pair(w = 1.12, h = .78, r = .50, arch = .48, oy = -.02, brightness = .98),
            mouth = mouth(MouthShape.ARC, .15, .036),
            durationMs = 2000, transitionMs = 180..320, hint = "light interaction"),
        FaceExpressionSpec(20, FaceExpression.SHY_AVERT, FacePriority.P4,
            pair(w = .90, h = .86, r = .50, cut = .10, deg = -8.0, arch = .14, ox = -.08, oy = .04, brightness = .82),
            mouth = mouth(MouthShape.ARC, .10, .012),
            durationMs = 1800, transitionMs = 260..340, hint = "praise / shy avert"),
        FaceExpressionSpec(21, FaceExpression.SLEEPY, FacePriority.P4,
            pair(w = .94, h = .18, r = .50, oy = .06, brightness = .46),
            overlay = overlay(OverlayType.ZZZ, animation = SymbolAnimation.BREATHE, periodMs = 3600),
            transitionMs = 450..700, hint = "DOZING; slow blink timeline"),
        FaceExpressionSpec(22, FaceExpression.IDLE, FacePriority.P5,
            pair(w = 1.00, h = 1.00, r = .50, brightness = .88),
            transitionMs = 320..320, hint = "NEUTRAL; TRACKING reuses this row + G4"),

        // ------------------------------------------------------------ extension rows
        FaceExpressionSpec(23, FaceExpression.LIFTED_PANIC, FacePriority.P0,
            pair(w = .86, h = 1.18), headRollDegrees = 6.0,
            mouth = mouth(MouthShape.OPEN_O, .14, 0.0),
            overlay = overlay(OverlayType.EXCLAMATION, OverlayAnchor.TOP_CENTER, "!!"),
            transitionMs = 90..240, hint = "lifted / large tilt (IMU, not wired in Phase 1)"),
        FaceExpressionSpec(24, FaceExpression.OVERHEAT_PANT, FacePriority.P0,
            pair(shape = EyeShape.WAVE_HEAT, w = .94, h = .72),
            tint = FaceTint.AMBER_ALERT,
            mouth = mouth(MouthShape.WAVY, .16, 0.0),
            overlay = overlay(OverlayType.SWEAT_DROP),
            transitionMs = 260..360, hint = "batteryTemperatureC / thermalStatus high"),
        FaceExpressionSpec(25, FaceExpression.WHEEL_STALL_DIZZY, FacePriority.P0,
            pair(shape = EyeShape.SPIRAL, w = 1.04, h = 1.04),
            headRollDegrees = 6.0, mouth = mouth(MouthShape.WAVY, .16, 0.0),
            overlay = overlay(OverlayType.SPARKLE_ORBIT, OverlayAnchor.AROUND_EYES),
            transitionMs = 140..320, hint = "wheel stall / slip (not wired in Phase 1)"),
        FaceExpressionSpec(27, FaceExpression.BLIND_OBSCURED, FacePriority.P1,
            pair(w = 1.10, h = .44, deg = -4.0),
            overlay = overlay(OverlayType.SHORT_TEXT, text = "…?"),
            transitionMs = 280..320, hint = "cameraHealthy==false / depth blocked"),
        FaceExpressionSpec(28, FaceExpression.CLOUD_FALLBACK, FacePriority.P1,
            pair(w = .94, h = .88), tint = FaceTint.CYAN_TECH,
            overlay = overlay(OverlayType.SYNC_ARCS, durationMs = 1400),
            durationMs = 1400, transitionMs = 200..260, hint = "cloud timeout, local fallback"),
        FaceExpressionSpec(29, FaceExpression.LOW_LIGHT_PEER, FacePriority.P1,
            pair(w = 1.14, h = 1.14, highlight = true),
            overlay = overlay(OverlayType.RADAR_RING),
            transitionMs = 260..300, hint = "very dark scene while searching"),
        FaceExpressionSpec(30, FaceExpression.MIC_NOISE_STRAIN, FacePriority.P1,
            EyePairSpec(
                eye(w = 1.10, h = 1.08, oy = 0.0),
                eye(w = .84, h = .72, oy = 0.0)),
            headRollDegrees = -7.0, mouth = mouth(MouthShape.WAVY, .16, 0.0),
            overlay = overlay(OverlayType.NOISE_WAVE, durationMs = 2200),
            durationMs = 2200, transitionMs = 200..280, rollout = FaceRollout.PENDING,
            hint = "asrLowConfidenceAtMs; ASR confidence source still pending"),
        FaceExpressionSpec(31, FaceExpression.SENSOR_CALIBRATING, FacePriority.P1,
            pair(shape = EyeShape.SCAN_BAR, w = 1.18, h = .26),
            tint = FaceTint.CYAN_TECH,
            overlay = overlay(OverlayType.SPINNER, animation = SymbolAnimation.ROTATE, periodMs = 2400),
            transitionMs = 260..280, suppressBlink = true,
            hint = "boot / IMU+radar re-zero"),
        FaceExpressionSpec(32, FaceExpression.WAKE_PERK, FacePriority.P2,
            pair(w = 1.14, h = 1.16, deg = -4.0, highlight = true),
            overlay = overlay(OverlayType.EXCLAMATION, text = "!", durationMs = 350),
            durationMs = 350, transitionMs = 100..180, hint = "wake-word transient before LISTENING"),
        FaceExpressionSpec(33, FaceExpression.DEEP_PONDER, FacePriority.P2,
            pair(w = .88, h = .76, deg = 5.0), tint = FaceTint.CYAN_TECH,
            overlay = overlay(OverlayType.SPINNER, animation = SymbolAnimation.ROTATE, periodMs = 2400),
            transitionMs = 260..320, hint = "THINKING > 4000ms; SPINNER+ELLIPSIS"),
        FaceExpressionSpec(34, FaceExpression.DISCOVERY, FacePriority.P2,
            pair(w = 1.18, h = 1.16, deg = -4.0, highlight = true), tint = FaceTint.WARM_COZY,
            overlay = overlay(OverlayType.LIGHTBULB, durationMs = 550),
            durationMs = 550, transitionMs = 120..200, hint = "EUREKA_FLASH / fresh success"),
        FaceExpressionSpec(35, FaceExpression.SKEPTICAL_QUERY, FacePriority.P2,
            EyePairSpec(
                eye(w = 1.04, h = 1.02, r = .5),
                eye(w = .98, h = .84, r = .5)),
            headRollDegrees = 7.0,
            overlay = overlay(OverlayType.QUESTION_MARK, text = "?", durationMs = 2200),
            durationMs = 2200, transitionMs = 220..280, hint = "CLARIFY / ambiguous instruction"),
        FaceExpressionSpec(36, FaceExpression.FAILED, FacePriority.P2,
            pair(w = .90, h = .86, deg = -6.0),
            mouth = mouth(MouthShape.WAVY, .16, 0.0),
            overlay = overlay(OverlayType.SWEAT_DROP, durationMs = 2400),
            durationMs = 2400, transitionMs = 220..320, hint = "APOLOGETIC_OOPS; nav failed/cancelled"),
        FaceExpressionSpec(37, FaceExpression.WHISPER_HUSH, FacePriority.P2,
            pair(w = .94, h = .78), tint = FaceTint.WARM_COZY,
            overlay = overlay(OverlayType.SHORT_TEXT, text = "shh"),
            transitionMs = 280..320, hint = "night window 22:00-07:00 + voice"),
        FaceExpressionSpec(38, FaceExpression.ACK_CONFIRMED, FacePriority.P2,
            pair(w = 1.08, h = .88),
            overlay = overlay(OverlayType.CHECK_MARK, text = "OK", durationMs = 1000),
            durationMs = 1000, transitionMs = 140..240, hint = "short command, no card"),
        FaceExpressionSpec(39, FaceExpression.SPEECH_INTERRUPTED, FacePriority.P2,
            pair(w = 1.12, h = 1.12), headRollDegrees = 3.0,
            mouth = mouth(MouthShape.OPEN_O, .14, 0.0),
            overlay = overlay(OverlayType.EXCLAMATION, text = "!", durationMs = 400),
            durationMs = 400, transitionMs = 90..180, rollout = FaceRollout.DEFERRED,
            hint = "data row only; no barge-in yet"),
        FaceExpressionSpec(40, FaceExpression.MEMORIZING_NOTE, FacePriority.P2,
            pair(w = 1.04, h = 1.02, deg = -3.0, highlight = true), tint = FaceTint.CYAN_TECH,
            overlay = overlay(OverlayType.SPARKLE_PLUS, durationMs = 1400),
            durationMs = 1400, transitionMs = 180..260, hint = "memo / memory / recording archived"),
        FaceExpressionSpec(41, FaceExpression.SEARCHING, FacePriority.P3,
            pair(w = 1.06, h = .76, highlight = true), tint = FaceTint.CYAN_TECH,
            overlay = overlay(OverlayType.RADAR_ARC),
            transitionMs = 240..260, hint = "NAV_SCANNING; G3 x=sin(now/900)*.34"),
        FaceExpressionSpec(42, FaceExpression.NAV_CAUTIOUS, FacePriority.P3,
            pair(w = 1.00, h = .68, highlight = true),
            mouth = mouth(MouthShape.WAVY, .16, 0.0),
            overlay = overlay(OverlayType.SWEAT_DROP),
            transitionMs = 220..280, hint = "narrow passage / close forward clearance"),
        FaceExpressionSpec(43, FaceExpression.NAV_RETURNING, FacePriority.P3,
            pair(w = .98, h = .76),
            overlay = overlay(OverlayType.CHEVRON_FLOW),
            transitionMs = 300..320, rollout = FaceRollout.DEFERRED,
            hint = "auto-return not implemented; DOCKING reserved"),
        FaceExpressionSpec(44, FaceExpression.CHARGING_COZY, FacePriority.P3,
            pair(w = 1.06, h = .50), headRollDegrees = 3.0, tint = FaceTint.WARM_COZY,
            overlay = overlay(OverlayType.WARM_MOTES),
            transitionMs = 400..500, rollout = FaceRollout.DEFERRED,
            hint = "charging && !full; battery accounting pending"),
        FaceExpressionSpec(45, FaceExpression.PROUD_BEAM, FacePriority.P3,
            pair(w = 1.16, h = .92, deg = -4.0), tint = FaceTint.WARM_COZY,
            overlay = overlay(OverlayType.SPARKLE_TRIO, durationMs = 2800),
            durationMs = 2800, transitionMs = 180..340, hint = "fat improving / high-score arrival"),
        FaceExpressionSpec(46, FaceExpression.CHEER_PUMP, FacePriority.P3,
            pair(w = 1.10, h = .96, highlight = true), tint = FaceTint.WARM_COZY,
            overlay = overlay(OverlayType.SHORT_TEXT, text = "GO!", durationMs = 2400),
            durationMs = 2400, transitionMs = 180..320, hint = "weigh worse pump-up, no workout check-in"),
        FaceExpressionSpec(49, FaceExpression.PET_BLISS, FacePriority.P4,
            pair(w = 1.14, h = .62), headRollDegrees = 6.0, tint = FaceTint.WARM_COZY,
            overlay = overlay(OverlayType.HEART_FLOAT),
            transitionMs = 220..420, hint = "phone touch petting; §1.1 gesture"),
        FaceExpressionSpec(50, FaceExpression.PLAYFUL_WINK, FacePriority.P4,
            EyePairSpec(eye(w = 1.0, h = 1.0, r = .5),
                eye(shape = EyeShape.CHEVRON_SQUINT, w = 1.0, h = 1.0, r = .5)),
            headRollDegrees = -6.0, mouth = mouth(MouthShape.ARC, .12, .02),
            overlay = overlay(OverlayType.SPARKLE, durationMs = 1200),
            durationMs = 1200, transitionMs = 140..260, hint = "light interaction end / FaceControl"),
        FaceExpressionSpec(51, FaceExpression.MISCHIEVOUS_GRIN, FacePriority.P4,
            pair(w = 1.08, h = .78), headRollDegrees = 5.0,
            mouth = mouth(MouthShape.ARC, .14, .03),
            overlay = overlay(OverlayType.SPARKLE, durationMs = 2000),
            durationMs = 2000, transitionMs = 200..300, rollout = FaceRollout.DEFERRED,
            hint = "brain emotion label contract pending"),
        FaceExpressionSpec(52, FaceExpression.GLARE_SQUINT, FacePriority.P4,
            pair(shape = EyeShape.CHEVRON_SQUINT, w = 1.16, h = .40), headRollDegrees = -4.0,
            mouth = mouth(MouthShape.WAVY, .16, 0.0),
            overlay = overlay(OverlayType.SUN_FLARE, durationMs = 1400),
            durationMs = 1400, transitionMs = 110..380, hint = "TYPE_LIGHT step spike; glareAtMs"),
        FaceExpressionSpec(53, FaceExpression.STARTLE_FLINCH, FacePriority.P4,
            pair(w = .74, h = .74, deg = -5.0),
            mouth = mouth(MouthShape.OPEN_O, .14, 0.0),
            overlay = overlay(OverlayType.EXCLAMATION, text = "!", durationMs = 1100),
            durationMs = 1100, transitionMs = 80..320, hint = "sudden loud sound / light bump"),
        FaceExpressionSpec(54, FaceExpression.BORED_SIGHS, FacePriority.P4,
            pair(w = .98, h = .88, cut = .44),
            overlay = overlay(OverlayType.ELLIPSIS, text = "…"),
            transitionMs = 360..480, hint = "5-10min no interaction / boredom>0.75"),
        FaceExpressionSpec(55, FaceExpression.YAWN_DROWSY, FacePriority.P4,
            pair(w = 1.06, h = .22), headRollDegrees = 4.0,
            mouth = mouth(MouthShape.OPEN_O, .14, 0.0),
            overlay = overlay(OverlayType.ZZZ, text = "z", durationMs = 1600),
            durationMs = 1600, transitionMs = 420..520, suppressBlink = true,
            hint = "BORED_SIGHS -> SLEEPY transition"),
        FaceExpressionSpec(56, FaceExpression.WAKE_GROGGY, FacePriority.P4,
            EyePairSpec(
                eye(w = .96, h = .58, r = .5),
                eye(w = .94, h = .40, r = .5)),
            headRollDegrees = -5.0,
            overlay = overlay(OverlayType.SHORT_TEXT, text = "…?", durationMs = 1200),
            durationMs = 1200, transitionMs = 320..380, hint = "SLEEPY/SLEEP -> awake"),
        FaceExpressionSpec(57, FaceExpression.ATTENTIVE, FacePriority.P4,
            pair(w = 1.12, h = 1.10, highlight = true),
            overlay = overlay(OverlayType.SPARKLE, durationMs = 600),
            durationMs = 1800, transitionMs = 160..280, hint = "EAGER_TRACK; PERSON first 900ms"),
        FaceExpressionSpec(58, FaceExpression.AWE_STARSTRUCK, FacePriority.P4,
            pair(shape = EyeShape.STAR_4, w = 1.18, h = 1.18), headRollDegrees = -3.0,
            tint = FaceTint.WARM_COZY, mouth = mouth(MouthShape.OPEN_O, .14, 0.0),
            overlay = overlay(OverlayType.SPARKLE_TRIO, durationMs = 2000),
            durationMs = 2000, transitionMs = 160..320, rollout = FaceRollout.PARTIAL,
            hint = "visual novelty retained; dialogue half deferred"),
        FaceExpressionSpec(59, FaceExpression.LONELY_POUT, FacePriority.P4,
            pair(w = .92, h = .86, deg = -5.0, highlight = true),
            overlay = overlay(OverlayType.ELLIPSIS, text = "…", durationMs = 1100),
            durationMs = 1100, transitionMs = 240..260, hint = "returning person after 24h; flash before HAPPY"),
        FaceExpressionSpec(62, FaceExpression.SPEECHLESS_DOTS, FacePriority.P4,
            pair(w = 1.00, h = .86, cut = .40),
            overlay = overlay(OverlayType.ELLIPSIS, text = "……", durationMs = 2000),
            durationMs = 2000, transitionMs = 180..300, rollout = FaceRollout.DEFERRED,
            hint = "brain emotion label contract pending"),
        FaceExpressionSpec(63, FaceExpression.LOVE_ADORE, FacePriority.P4,
            pair(shape = EyeShape.HEART, w = 1.12, h = 1.08), headRollDegrees = 4.0,
            tint = FaceTint.WARM_COZY, mouth = mouth(MouthShape.ARC, .14, .03),
            overlay = overlay(OverlayType.HEART_FLOAT, durationMs = 2200),
            durationMs = 2200, transitionMs = 180..360, rollout = FaceRollout.PARTIAL,
            hint = "FaceControl / anniversary retained; praise half deferred"),
        FaceExpressionSpec(64, FaceExpression.PHOTO_SHUTTER, FacePriority.P3,
            pair(w = 1.0, h = 1.0, shutter = true), tint = FaceTint.CYAN_TECH,
            overlay = overlay(OverlayType.VIEWFINDER_CORNERS, OverlayAnchor.AROUND_EYES, durationMs = 650),
            durationMs = 650, transitionMs = 100..220, suppressBlink = true,
            hint = "route-triggered photo; 90ms shutter blink"),

        // ------------------------------------------------------------ TRACKING compatibility row
        FaceExpressionSpec(22, FaceExpression.TRACKING, FacePriority.P5,
            pair(w = 1.00, h = 1.00, r = .50, brightness = .88),
            transitionMs = 320..320, hint = "compatibility: #22 geometry + G4 attention gaze"),
    )

    private val byExpression: Map<FaceExpression, FaceExpressionSpec> =
        entries.associateBy { it.expression }

    init {
        require(entries.size == SIZE) { "catalogue must have $SIZE rows, got ${entries.size}" }
        require(byExpression.size == FaceExpression.entries.size) {
            "catalogue must cover every FaceExpression exactly once"
        }
        require(byExpression.keys == FaceExpression.entries.toSet()) {
            "missing rows: ${FaceExpression.entries.filter { it !in byExpression }.map { it.name }}"
        }
        require(entries.none { it.number in RETIRED_NUMBERS }) { "retired number reused" }
        require(entries.map { it.number }.toSet().size == 59) { "expected 59 valid numbers + TRACKING" }
        require(entries.filter { it.number == 22 }.map { it.expression }.toSet() ==
            setOf(FaceExpression.IDLE, FaceExpression.TRACKING)) { "#22 is IDLE + TRACKING only" }
        entries.forEach { spec ->
            require(spec.number in 1..64) { "#${spec.number} out of range" }
            require(spec.transitionMs.first <= spec.transitionMs.last) { "#${spec.number} transition reversed" }
            require(spec.eyes.left.widthRatio > 0 && spec.eyes.left.heightRatio > 0 &&
                spec.eyes.right.widthRatio > 0 && spec.eyes.right.heightRatio > 0) {
                "#${spec.number} eye size must be positive"
            }
        }
    }

    fun specFor(expression: FaceExpression): FaceExpressionSpec =
        byExpression.getValue(expression)

    fun priorityOf(expression: FaceExpression): FacePriority = specFor(expression).priority

    fun byNumber(number: Int): List<FaceExpressionSpec> = entries.filter { it.number == number }
}
