package dev.mibot.core.vision

/**
 * Local, offline identity registry over face descriptors.
 *
 * ## Interaction-only contract (read before use)
 * An identity decision here is a SOCIAL/UX fact, never a physical-safety fact. Recognising a face
 * says nothing about whether the path ahead is clear, whether a motor may turn, or whether it is
 * safe to move. These results must never be passed to
 * [dev.mibot.core.safety.SafetyValidator] or any motion permit/actuator gate. The result type is
 * named [InteractionIdentity] and is asserted by tests to carry no safety authority.
 *
 * ## Privacy
 * Only [FaceEmbedding] descriptors are stored — never raw face images. Storage is behind
 * [FaceTemplateStore] so the Android layer can swap in an encrypted on-device implementation.
 * Nothing here performs network I/O.
 */
enum class IdentityStatus {
    /** A confident, stable match (or a match retained across a borderline frame via hysteresis). */
    KNOWN,

    /** No candidate reached the acceptance floor. */
    UNKNOWN,

    /** Two candidates are too close to choose between without guessing. */
    UNCERTAIN,
}

/**
 * Result of one recognition pass. Deliberately carries no safety/permit/motion field.
 *
 * @param personId present iff [status] is [IdentityStatus.KNOWN].
 * @param score best cosine score in this pass (diagnostics only).
 * @param runnerUpScore second-best person's score, or null when only one person is enrolled.
 * @param margin best minus runner-up, or null when there is no runner-up.
 * @param retainedByHysteresis true when the KNOWN decision was kept because the same person was
 *        already locked and stayed above the lower retain threshold — this is what stops the
 *        identity from flickering on borderline frames.
 */
data class InteractionIdentity(
    val status: IdentityStatus,
    val personId: String?,
    val score: Double?,
    val runnerUpScore: Double?,
    val margin: Double?,
    val retainedByHysteresis: Boolean,
) {
    init {
        require((status == IdentityStatus.KNOWN) == (personId != null)) {
            "personId must be present exactly when status is KNOWN"
        }
    }

    val isKnown: Boolean get() = status == IdentityStatus.KNOWN
    val isUncertain: Boolean get() = status == IdentityStatus.UNCERTAIN

    companion object {
        fun unknown(): InteractionIdentity =
            InteractionIdentity(IdentityStatus.UNKNOWN, null, null, null, null, false)
    }
}

/**
 * Thresholds and capacity limits. Every field is range-checked so a misconfiguration fails fast
 * instead of silently producing unusable matches.
 *
 * @param matchThreshold cosine score a NEW person must reach to become KNOWN (upper bound).
 * @param hysteresisBand gap below [matchThreshold]; an already-KNOWN person is retained while its
 *        score stays above `matchThreshold - hysteresisBand`. Must be smaller than [matchThreshold].
 * @param ambiguityMargin when the top two persons are both credible and within this gap of each
 *        other, the result is UNCERTAIN rather than an arbitrary pick.
 * @param maxTemplatesPerPerson per-person descriptor budget (multiple angles). Oldest is evicted.
 * @param maxPersons hard cap on enrolled people.
 */
data class IdentityConfig(
    val matchThreshold: Double = 0.62,
    val hysteresisBand: Double = 0.06,
    val ambiguityMargin: Double = 0.03,
    val maxTemplatesPerPerson: Int = 5,
    val maxPersons: Int = 64,
) {
    init {
        require(matchThreshold.isFinite() && matchThreshold in 0.0..1.0) {
            "matchThreshold must be finite in 0..1, was $matchThreshold"
        }
        require(hysteresisBand.isFinite() && hysteresisBand in 0.0..1.0) {
            "hysteresisBand must be finite in 0..1, was $hysteresisBand"
        }
        require(hysteresisBand < matchThreshold) {
            "hysteresisBand ($hysteresisBand) must be smaller than matchThreshold ($matchThreshold)"
        }
        require(ambiguityMargin.isFinite() && ambiguityMargin in 0.0..1.0) {
            "ambiguityMargin must be finite in 0..1, was $ambiguityMargin"
        }
        require(maxTemplatesPerPerson in 1..MAX_TEMPLATES_PER_PERSON) {
            "maxTemplatesPerPerson must be in 1..$MAX_TEMPLATES_PER_PERSON, was $maxTemplatesPerPerson"
        }
        require(maxPersons in 1..MAX_PERSONS) { "maxPersons must be in 1..$MAX_PERSONS, was $maxPersons" }
    }

    /** Lower bound an already-locked identity must stay above to be retained. */
    val retainThreshold: Double get() = matchThreshold - hysteresisBand

    companion object {
        const val MAX_TEMPLATES_PER_PERSON = 64
        const val MAX_PERSONS = 4096
    }
}

/**
 * Template-only persistence boundary. Implementations may be in-memory (tests, default) or an
 * encrypted on-device file (Android). They must store only [FaceEmbedding] descriptors — never raw
 * face images, crops or paths — and must not perform any network I/O.
 */
interface FaceTemplateStore {
    fun personIds(): List<String>
    fun templates(personId: String): List<FaceEmbedding>
    fun put(personId: String, templates: List<FaceEmbedding>)
    fun remove(personId: String): Boolean
    fun clear()
    val personCount: Int
    val templateCount: Int
}

/** Default store: descriptors held in memory only; nothing touches disk or the network. */
class InMemoryFaceTemplateStore : FaceTemplateStore {
    private val entries = LinkedHashMap<String, MutableList<FaceEmbedding>>()

    override fun personIds(): List<String> = entries.keys.toList()

    override fun templates(personId: String): List<FaceEmbedding> = entries[personId]?.toList().orEmpty()

    override fun put(personId: String, templates: List<FaceEmbedding>) {
        entries[personId] = templates.toMutableList()
    }

    override fun remove(personId: String): Boolean = entries.remove(personId) != null

    override fun clear() = entries.clear()

    override val personCount: Int get() = entries.size

    override val templateCount: Int get() = entries.values.sumOf { it.size }
}

enum class RegistrationStatus {
    /** A brand-new person was enrolled. */
    REGISTERED,

    /** Templates were appended to an existing person without eviction. */
    TEMPLATE_ADDED,

    /** The per-person budget was exceeded; the oldest template was dropped (deterministic FIFO). */
    TEMPLATE_EVICTED,

    /** [IdentityConfig.maxPersons] reached and this is a new person: rejected, store unchanged. */
    REJECTED_CAPACITY,

    /** Descriptor dimension does not match the registry's established model dimension: rejected. */
    REJECTED_DIMENSION,
}

data class RegistrationResult(
    val status: RegistrationStatus,
    val personId: String,
    val templateCount: Int,
) {
    val accepted: Boolean
        get() = status == RegistrationStatus.REGISTERED ||
            status == RegistrationStatus.TEMPLATE_ADDED ||
            status == RegistrationStatus.TEMPLATE_EVICTED
}

/**
 * Stateful registry with hysteresis. The registry remembers the currently locked identity so that a
 * borderline frame does not flip KNOWN -> UNKNOWN -> KNOWN. Call [resetLock] when the subject has
 * left the frame so the next person is judged fresh.
 */
class IdentityRegistry(
    private val store: FaceTemplateStore = InMemoryFaceTemplateStore(),
    val config: IdentityConfig = IdentityConfig(),
) {
    private var expectedDimension: Int? = null
    private var lock: String? = null

    /** Currently retained identity, or null. Exposed for diagnostics and tests. */
    val lockedPersonId: String? get() = lock

    /** Forgets the current lock; the next recognition pass is judged without hysteresis credit. */
    fun resetLock() {
        lock = null
    }

    /** Enrol a new person or append to an existing one. */
    fun register(personId: String, embedding: FaceEmbedding): RegistrationResult =
        register(personId, listOf(embedding))

    /** Enrol/append several descriptors at once (e.g. several angles in one shot). */
    fun register(personId: String, embeddings: List<FaceEmbedding>): RegistrationResult {
        validatePersonId(personId)
        require(embeddings.isNotEmpty()) { "At least one embedding is required to register $personId" }
        val dimension = embeddings.first().dimension
        require(embeddings.all { it.dimension == dimension }) {
            "All embeddings in one call must share a dimension"
        }
        val existing = store.templates(personId)
        if (existing.isEmpty() && store.personCount >= config.maxPersons) {
            return RegistrationResult(RegistrationStatus.REJECTED_CAPACITY, personId, 0)
        }
        if (expectedDimension?.let { it != dimension } == true) {
            return RegistrationResult(RegistrationStatus.REJECTED_DIMENSION, personId, existing.size)
        }
        expectedDimension = dimension
        val budget = config.maxTemplatesPerPerson
        val combined = existing + embeddings
        val kept = combined.takeLast(budget)
        val evicted = combined.size > budget
        store.put(personId, kept)
        val status = when {
            evicted -> RegistrationStatus.TEMPLATE_EVICTED
            existing.isEmpty() -> RegistrationStatus.REGISTERED
            else -> RegistrationStatus.TEMPLATE_ADDED
        }
        return RegistrationResult(status, personId, kept.size)
    }

    /** Append one extra template (another angle). Equivalent to a single-embedding [register]. */
    fun addTemplate(personId: String, embedding: FaceEmbedding): RegistrationResult =
        register(personId, listOf(embedding))

    /** Remove one template by index; removing the last template removes the person. */
    fun removeTemplate(personId: String, index: Int): Boolean {
        validatePersonId(personId)
        val existing = store.templates(personId)
        if (index !in existing.indices) return false
        val remaining = existing.toMutableList().also { it.removeAt(index) }
        if (remaining.isEmpty()) removePerson(personId) else store.put(personId, remaining)
        return true
    }

    /** Remove a whole person (all templates). */
    fun removePerson(personId: String): Boolean {
        validatePersonId(personId)
        val removed = store.remove(personId)
        if (removed && lock == personId) lock = null
        return removed
    }

    /** Remove every enrolled person. */
    fun clear() {
        store.clear()
        lock = null
        expectedDimension = null
    }

    fun hasPerson(personId: String): Boolean = store.templates(personId).isNotEmpty()

    /** Query by id: the person's descriptors (defensive copies via [FaceEmbedding]). */
    fun templates(personId: String): List<FaceEmbedding> = store.templates(personId)

    fun templateCount(personId: String): Int = store.templates(personId).size

    val personCount: Int get() = store.personCount
    val templateCount: Int get() = store.templateCount

    /**
     * Three-state recognition with hysteresis and ambiguity handling. Never guesses between two
     * near-equal people. Returns [InteractionIdentity] — an interaction fact, not a safety permit.
     */
    fun recognize(embedding: FaceEmbedding): InteractionIdentity {
        val expected = expectedDimension
        require(expected == null || expected == embedding.dimension) {
            "Query embedding dimension ${embedding.dimension} does not match registry dimension $expected"
        }
        val ranked = store.personIds()
            .mapNotNull { id -> bestScore(id, embedding)?.let { id to it } }
            .sortedByDescending { it.second }
        val best = ranked.getOrNull(0) ?: run { lock = null; return InteractionIdentity.unknown() }
        val runnerUp = ranked.getOrNull(1)
        val margin = runnerUp?.let { best.second - it.second }

        // Ambiguity: both candidates credible and too close to separate. Do not guess.
        if (runnerUp != null && margin != null && margin < config.ambiguityMargin &&
            best.second >= config.retainThreshold && runnerUp.second >= config.retainThreshold
        ) {
            lock = null
            return InteractionIdentity(IdentityStatus.UNCERTAIN, null, best.second, runnerUp.second, margin, false)
        }

        // Hysteresis: the already-locked person only has to clear the lower retain bound.
        val retained = best.first == lock
        val required = if (retained) config.retainThreshold else config.matchThreshold
        if (best.second >= required) {
            lock = best.first
            return InteractionIdentity(IdentityStatus.KNOWN, best.first, best.second, runnerUp?.second, margin, retained)
        }
        lock = null
        return InteractionIdentity(IdentityStatus.UNKNOWN, null, best.second, runnerUp?.second, margin, false)
    }

    private fun bestScore(personId: String, query: FaceEmbedding): Double? =
        store.templates(personId)
            .filter { it.dimension == query.dimension }
            .maxOfOrNull { it.cosineSimilarity(query) }

    private fun validatePersonId(personId: String) {
        require(personId.isNotBlank() && personId.length <= MAX_PERSON_ID_CHARS) {
            "personId must be non-blank and at most $MAX_PERSON_ID_CHARS chars"
        }
    }

    private companion object {
        const val MAX_PERSON_ID_CHARS = 64
    }
}
