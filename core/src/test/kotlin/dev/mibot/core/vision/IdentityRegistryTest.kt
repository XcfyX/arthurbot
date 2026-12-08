package dev.mibot.core.vision

import java.lang.reflect.Modifier
import kotlin.math.sqrt
import kotlin.test.*

class IdentityRegistryTest {

    private companion object {
        const val DIM = 8

        /** Unit vector along one axis; cosine to itself is 1, to another axis is 0. */
        fun axis(index: Int, dim: Int = DIM) =
            FaceEmbedding.of(DoubleArray(dim) { if (it == index) 1.0 else 0.0 })

        /** Unit vector with a chosen cosine contribution on axis 0 and 1. */
        fun mix(a: Double, b: Double, dim: Int = DIM) =
            FaceEmbedding.of(DoubleArray(dim) { when (it) { 0 -> a; 1 -> b; else -> 0.0 } })

        /** Embedding whose cosine similarity to [axis](0) is exactly [cosine]. */
        fun withCosine(cosine: Double, dim: Int = DIM) = mix(cosine, sqrt((1 - cosine * cosine).coerceAtLeast(0.0)), dim)
    }

    @Test fun registerThenRecognizeIsKnown() {
        val registry = IdentityRegistry()
        val result = registry.register("alice", axis(0))
        assertEquals(RegistrationStatus.REGISTERED, result.status)
        assertTrue(result.accepted)
        assertTrue(registry.hasPerson("alice"))
        assertEquals(1, registry.templateCount("alice"))

        val identity = registry.recognize(axis(0))
        assertTrue(identity.isKnown)
        assertEquals("alice", identity.personId)
        assertEquals(1.0, identity.score!!, 1e-9)
        assertFalse(identity.retainedByHysteresis)
    }

    @Test fun unregisteredFaceIsUnknown() {
        val empty = IdentityRegistry()
        assertEquals(IdentityStatus.UNKNOWN, empty.recognize(axis(0)).status)
        assertNull(empty.recognize(axis(0)).personId)

        val registry = IdentityRegistry()
        registry.register("alice", axis(0))
        val orthogonal = registry.recognize(axis(1))
        assertEquals(IdentityStatus.UNKNOWN, orthogonal.status)
        assertNull(orthogonal.personId)
        assertNull(registry.lockedPersonId)
    }

    @Test fun twoCloseCandidatesAreUncertainNeverGuessed() {
        val registry = IdentityRegistry()
        registry.register("alice", axis(0))
        registry.register("bob", axis(1))
        val identity = registry.recognize(mix(0.8, 0.79))
        assertEquals(IdentityStatus.UNCERTAIN, identity.status)
        assertTrue(identity.isUncertain)
        assertNull(identity.personId)
        assertNotNull(identity.margin)
        assertTrue(identity.margin!! < registry.config.ambiguityMargin)
        assertNull(registry.lockedPersonId)
    }

    @Test fun aClearlyBetterCandidateIsKnown() {
        val registry = IdentityRegistry()
        registry.register("alice", axis(0))
        registry.register("bob", axis(1))
        val identity = registry.recognize(mix(0.95, 0.3))
        assertTrue(identity.isKnown)
        assertEquals("alice", identity.personId)
        assertTrue(identity.margin!! > registry.config.ambiguityMargin)
    }

    @Test fun hysteresisKeepsIdentityStableAcrossBorderlineFrames() {
        val registry = IdentityRegistry() // match=0.62, band=0.06 -> retain=0.56
        registry.register("alice", axis(0))
        assertTrue(registry.recognize(withCosine(0.90)).isKnown) // acquire lock

        // Borderline scores straddling the match threshold must NOT flip the identity.
        for (score in listOf(0.60, 0.64, 0.58, 0.61, 0.63, 0.57, 0.60)) {
            val identity = registry.recognize(withCosine(score))
            assertEquals(IdentityStatus.KNOWN, identity.status, "score=$score must stay KNOWN via hysteresis")
            assertEquals("alice", identity.personId)
            assertTrue(identity.retainedByHysteresis, "score=$score should be retained, not freshly acquired")
        }
        assertEquals("alice", registry.lockedPersonId)
    }

    @Test fun droppingBelowRetainClearsLockAndPreventsFlickerBack() {
        val registry = IdentityRegistry()
        registry.register("alice", axis(0))
        registry.recognize(withCosine(0.90)) // lock
        assertEquals(IdentityStatus.UNKNOWN, registry.recognize(withCosine(0.50)).status) // below retain 0.56
        assertNull(registry.lockedPersonId)
        // 0.60 is above retain but below match: with no lock it must stay UNKNOWN (no flicker back).
        assertEquals(IdentityStatus.UNKNOWN, registry.recognize(withCosine(0.60)).status)
        assertEquals(IdentityStatus.UNKNOWN, registry.recognize(withCosine(0.61)).status)
        // Crossing the full match threshold re-acquires.
        assertTrue(registry.recognize(withCosine(0.66)).isKnown)
        assertEquals("alice", registry.lockedPersonId)
    }

    @Test fun resetLockMakesTheNextPassFresh() {
        val registry = IdentityRegistry()
        registry.register("alice", axis(0))
        registry.recognize(withCosine(0.90))
        registry.resetLock()
        assertNull(registry.lockedPersonId)
        assertEquals(IdentityStatus.UNKNOWN, registry.recognize(withCosine(0.60)).status)
    }

    @Test fun deleteSingleTemplateWholePersonAndAllStopMatching() {
        val registry = IdentityRegistry()
        registry.register("alice", listOf(axis(0), axis(2), axis(3)))
        assertEquals(3, registry.templateCount("alice"))

        assertTrue(registry.removeTemplate("alice", 1)) // single template
        assertEquals(2, registry.templateCount("alice"))
        assertFalse(registry.removeTemplate("alice", 5)) // out of range

        assertTrue(registry.removePerson("alice")) // whole person
        assertFalse(registry.hasPerson("alice"))
        assertEquals(IdentityStatus.UNKNOWN, registry.recognize(axis(0)).status)

        registry.register("bob", axis(1))
        registry.register("carol", axis(2))
        registry.clear() // all
        assertEquals(0, registry.personCount)
        assertEquals(0, registry.templateCount)
        assertEquals(IdentityStatus.UNKNOWN, registry.recognize(axis(1)).status)
    }

    @Test fun removingTheLastTemplateRemovesThePerson() {
        val registry = IdentityRegistry()
        registry.register("alice", axis(0))
        assertTrue(registry.removeTemplate("alice", 0))
        assertFalse(registry.hasPerson("alice"))
        assertEquals(0, registry.personCount)
    }

    @Test fun perPersonTemplateLimitEvictsOldestDeterministically() {
        val registry = IdentityRegistry(config = IdentityConfig(maxTemplatesPerPerson = 3))
        val e0 = axis(0); val e1 = axis(1); val e2 = axis(2); val e3 = axis(3)

        assertEquals(RegistrationStatus.REGISTERED, registry.register("alice", listOf(e0, e1)).status)
        assertEquals(RegistrationStatus.TEMPLATE_ADDED, registry.register("alice", e2).status)
        assertEquals(RegistrationStatus.TEMPLATE_EVICTED, registry.register("alice", e3).status)

        assertEquals(3, registry.templateCount("alice"))
        assertEquals(listOf(e1, e2, e3), registry.templates("alice")) // oldest (e0) dropped, FIFO
    }

    @Test fun personCapacityRejectsNewPersonWithoutCorruptingStore() {
        val registry = IdentityRegistry(config = IdentityConfig(maxPersons = 2))
        assertEquals(RegistrationStatus.REGISTERED, registry.register("alice", axis(0)).status)
        assertEquals(RegistrationStatus.REGISTERED, registry.register("bob", axis(1)).status)

        val rejected = registry.register("carol", axis(2))
        assertEquals(RegistrationStatus.REJECTED_CAPACITY, rejected.status)
        assertFalse(rejected.accepted)
        assertEquals(2, registry.personCount)
        assertFalse(registry.hasPerson("carol"))

        // An already-enrolled person can still gain a template while at capacity.
        assertEquals(RegistrationStatus.TEMPLATE_ADDED, registry.register("alice", axis(3)).status)
    }

    @Test fun dimensionMismatchIsRejected() {
        val registry = IdentityRegistry()
        assertEquals(RegistrationStatus.REGISTERED, registry.register("alice", axis(0, dim = 8)).status)

        val mismatched = registry.register("bob", axis(0, dim = 16))
        assertEquals(RegistrationStatus.REJECTED_DIMENSION, mismatched.status)
        assertFalse(registry.hasPerson("bob"))

        assertFailsWith<IllegalArgumentException> { registry.recognize(axis(0, dim = 16)) }
    }

    @Test fun invalidConfigAndIdsAreRejected() {
        assertFailsWith<IllegalArgumentException> { IdentityConfig(matchThreshold = 1.5) }
        assertFailsWith<IllegalArgumentException> { IdentityConfig(matchThreshold = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { IdentityConfig(hysteresisBand = -0.1) }
        assertFailsWith<IllegalArgumentException> { IdentityConfig(matchThreshold = 0.1, hysteresisBand = 0.2) }
        assertFailsWith<IllegalArgumentException> { IdentityConfig(ambiguityMargin = Double.NaN) }
        assertFailsWith<IllegalArgumentException> { IdentityConfig(maxTemplatesPerPerson = 0) }
        assertFailsWith<IllegalArgumentException> { IdentityConfig(maxPersons = 0) }

        val registry = IdentityRegistry()
        assertFailsWith<IllegalArgumentException> { registry.register("  ", axis(0)) }
        assertFailsWith<IllegalArgumentException> { registry.register("alice", emptyList()) }
    }

    @Test fun storeHoldsOnlyDescriptorsAndResultCarriesNoSafetyAuthority() {
        val store = InMemoryFaceTemplateStore()
        val registry = IdentityRegistry(store)
        registry.register("alice", listOf(axis(0), axis(1)))
        registry.register("bob", axis(2))
        assertEquals(2, store.personCount)
        assertEquals(3, store.templateCount)
        // The store is typed to descriptors only, so raw images cannot be persisted through it.
        assertEquals(2, store.templates("alice").size)

        val identityFields = InteractionIdentity::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        assertTrue(identityFields.none { it.type.packageName?.startsWith("dev.mibot.core.safety") == true },
            "identity result must not reference safety types")
        assertTrue(identityFields.none {
            it.type.simpleName.contains("Permit") || it.type.simpleName.contains("Evidence")
        }, "identity result must carry no motion permit/evidence")

        val registryFields = IdentityRegistry::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        assertTrue(registryFields.none { it.type.packageName?.startsWith("dev.mibot.core.safety") == true },
            "registry must not depend on safety types")
    }
}
