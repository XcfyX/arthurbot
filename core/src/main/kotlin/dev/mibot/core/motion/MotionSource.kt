package dev.mibot.core.motion

/**
 * Where a count-goal task's observations come from.
 *
 * The distinction is not cosmetic. Only [PHYSICAL] describes a real body, and nothing in this package
 * may promote a modelled source into one: `COUNT_TARGET_HARDWARE_QUALIFIED` is false, so every entry
 * point here refuses [PHYSICAL] outright rather than forwarding it. A run that completed against a
 * simulated endpoint is therefore software evidence about the *Runtime* path — it is never evidence
 * that physical count-target motion is authorised, and it must not be reported as device acceptance.
 */
enum class MotionSource {
    /** A deterministic software body that speaks the W1 grammar and models encoder counts. */
    SOFTWARE_SIM,

    /** Hardware-in-the-loop: a real transport, but a body whose output is still cut. */
    HIL,

    /** A real body. Refused everywhere in this package while the count target is unqualified. */
    PHYSICAL;

    /** True for sources that model the body in software rather than commanding one. */
    val simulated: Boolean get() = this != PHYSICAL
}
