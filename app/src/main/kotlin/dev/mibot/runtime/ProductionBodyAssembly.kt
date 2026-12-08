package dev.mibot.runtime

import dev.mibot.core.body.BodyService
import dev.mibot.core.body.EspBodyService
import dev.mibot.core.motion.CountGoalBodyService
import dev.mibot.core.motion.SimulatedBodyFactory

/** The only two body assemblies production may choose between. */
enum class BodyAssemblyMode { REAL_ESP, SIMULATED }

/**
 * The single production body factory.
 *
 * Production may install either the **real ESP body service** or the **simulated** body, and the
 * simulation choice must be explicit ([BodyAssemblyMode.SIMULATED], driven by the persisted
 * [SimulatedBodyPreference.KEY_SIMULATE_BODY] flag). It may never install a
 * [CountGoalBodyService] bound to a live [dev.mibot.core.motion.NativeFiniteGoalSink]: that class is
 * HIL/test evidence, not a production chassis.
 */
object ProductionBodyAssembly {
    fun create(
        mode: BodyAssemblyMode,
        monotonicMs: () -> Long,
        realEspBody: () -> BodyService,
    ): BodyService {
        val body = when (mode) {
            // Production simulation is the chassis-timed software body only. CountGoalBodyService is
            // HIL/test evidence and is not an assembly choice here.
            BodyAssemblyMode.SIMULATED -> SimulatedBodyFactory.create(countGoal = false, monotonicMs = monotonicMs)
            BodyAssemblyMode.REAL_ESP -> realEspBody()
        }
        verify(body, mode)
        return body
    }

    /**
     * Startup/assembly check. Throws instead of running a body that production must not install.
     */
    fun verify(body: BodyService, mode: BodyAssemblyMode) {
        if (body is CountGoalBodyService && body.nativeSinkBound) {
            throw IllegalStateException(
                "COUNT_GOAL_BODY_WITH_NATIVE_SINK_IN_PRODUCTION: CountGoalBodyService is HIL/test-only",
            )
        }
        when (mode) {
            BodyAssemblyMode.REAL_ESP -> {
                if (body is CountGoalBodyService) {
                    throw IllegalStateException("COUNT_GOAL_BODY_IN_PRODUCTION: CountGoalBodyService is HIL/test-only")
                }
                if (body !is EspBodyService) {
                    throw IllegalStateException("REAL_ESP_MODE_REQUIRES_ESP_BODY_SERVICE: got ${body::class.simpleName}")
                }
                if (body.isSimulated) {
                    throw IllegalStateException("REAL_ESP_MODE_REQUIRES_REAL_BODY: EspBodyService reports simulated")
                }
            }
            BodyAssemblyMode.SIMULATED -> {
                if (body is CountGoalBodyService) {
                    throw IllegalStateException("COUNT_GOAL_BODY_IN_PRODUCTION: CountGoalBodyService is HIL/test-only")
                }
                if (!body.isSimulated) {
                    throw IllegalStateException("SIMULATED_MODE_REQUIRES_SIMULATED_BODY: got ${body::class.simpleName}")
                }
            }
        }
    }
}
