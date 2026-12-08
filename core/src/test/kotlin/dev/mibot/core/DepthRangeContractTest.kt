package dev.mibot.core

import dev.mibot.core.perception.DepthRange
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Guards the *shape* of the API, not its arithmetic.
 *
 * CB-B's point: "C4 must choose explicitly" written as a comment stops nobody. The fallback risk is
 * not a wrong branch in `evaluate`, it is someone later adding an overload with a defaulted
 * [DepthRange.Calibration] so call sites get shorter. That compiles, looks harmless, and silently
 * routes an undeclared source through the uncalibrated path.
 *
 * So the rule is asserted by reflection, not prose.
 */
class DepthRangeContractTest {

    private val entryPoints = setOf("evaluate", "fuse")
    private val marker by lazy { Class.forName("kotlin.jvm.internal.DefaultConstructorMarker") }
    /**
     * `DepthRange` is a Kotlin object, so its entry points are instance methods. `invoke(null, ...)`
     * throws `NullPointerException` for the missing receiver, which made every reflection assertion
     * pass no matter what the method did. Invoke on the real singleton instead.
     */
    private val instance: Any by lazy { DepthRange::class.java.getField("INSTANCE").get(null) }

    private fun declared() = DepthRange::class.java.declaredMethods
        .filter { it.name in entryPoints }

    @Test fun everyEntryPointTakesACalibration() {
        assertTrue(declared().isNotEmpty(), "expected public entry points, found none")
        for (method in declared()) {
            val types = method.parameterTypes.toList()
            assertTrue(
                DepthRange.Calibration::class.java in types,
                "${method.name}(${types.joinToString { it.simpleName }}) must take a Calibration",
            )
        }
    }

    @Test fun noOverloadLetsACallerDefaultTheCalibrationAway() {
        for (method in declared()) {
            val types = method.parameterTypes.toList()
            val calibrationIndex = types.indexOf(DepthRange.Calibration::class.java)
            val maskIndex = types.indexOf(Integer.TYPE)
            val isDefaultPath = method.isSynthetic && types.lastOrNull() == marker && maskIndex > 0
            if (!isDefaultPath) continue

            // Bit n of the mask means "use the default for parameter n". Defaulting the calibration
            // must be impossible: with the other parameters supplied as real values, the only way this
            // invocation can succeed is if a default Calibration was substituted for the null.
            val arguments = arrayOfNulls<Any?>(types.size)
            for ((index, type) in types.withIndex()) {
                arguments[index] = when {
                    index == maskIndex -> 1 shl calibrationIndex
                    type == DepthRange.Calibration::class.java -> null
                    type == DepthRange.Frame::class.java ->
                        DepthRange.Frame(1, 1_000, 3, listOf(1.0, 1.0, 1.0), DepthRange.Source.TOF)
                    type == Long::class.javaPrimitiveType -> 1_000L
                    type == Integer.TYPE -> 3
                    type == marker -> null
                    else -> null
                }
            }
            val failed = runCatching { method.invoke(instance, *arguments) }.isFailure
            assertTrue(
                failed,
                "${method.name} must not permit omitting the Calibration; " +
                    "a defaulted overload silently picks a source for the caller",
            )
        }
    }

    @Test fun calibrationCannotBeBuiltWithoutNamingItsSource() {
        val real = DepthRange.Calibration::class.java.constructors.filter { !it.isSynthetic }
        assertEquals(1, real.size, "expected exactly one declared constructor")
        assertTrue(
            real.single().parameterTypes.first() == DepthRange.Source::class.java,
            "source must stay the first parameter",
        )

        val synthetic = DepthRange.Calibration::class.java.constructors.firstOrNull { it.isSynthetic }
            ?: return // no defaults at all: strictly safer, nothing to guard.
        val parameters = synthetic.parameterTypes
        val maskIndex = parameters.indexOfFirst { it == Integer.TYPE }
        assertTrue(parameters.last() == marker && maskIndex > 0, "unexpected default constructor shape")

        // Bit 0 set = "use the default for source". There must be no such default, so this must throw
        // rather than quietly producing a monocular calibration. The thresholds may default; supplying
        // them explicitly is what makes a failure mean "the source was null", not "some other argument
        // was null/unboxed incorrectly".
        val sourceDefaulted = arrayOfNulls<Any?>(parameters.size)
        for ((index, type) in parameters.withIndex()) {
            sourceDefaulted[index] = when {
                index == maskIndex -> 1
                type == java.lang.Double.TYPE -> 0.35
                type == Integer.TYPE -> 1
                else -> null
            }
        }
        // The mask bit is the only default bit set, so a defaulted Source would replace the null with a
        // real enum and the constructor would succeed; without one, the non-null parameter check throws.
        assertTrue(
            runCatching { synthetic.newInstance(*sourceDefaulted) }.isFailure,
            "a caller must not be able to default the Source",
        )
    }

    @Test fun evaluateSignatureRequiresFrameTimeAndCalibration() {
        val evaluate = declared()
            .filter { it.name == "evaluate" && !it.isSynthetic }
            .maxByOrNull { it.parameterCount }
            ?: error("no evaluate found")
        val types = evaluate.parameterTypes.toList()
        assertTrue(DepthRange.Frame::class.java in types, "evaluate must take the frame explicitly")
        assertTrue(Long::class.javaPrimitiveType in types, "evaluate must take nowMs explicitly")
        assertTrue(DepthRange.Calibration::class.java in types, "evaluate must take a calibration explicitly")
        // Exactly frame + nowMs + calibration. A fourth parameter would be a tunable the caller can
        // widen on purpose (a longer horizon buys stale frames extra time).
        assertTrue(evaluate.parameterCount == 3,
            "evaluate must stay (frame, nowMs, calibration); found ${evaluate.parameterCount} parameters")
        assertTrue(declared().none { it.name == "evaluate" && it.isSynthetic },
            "evaluate must not gain a default-argument path")
    }
}
