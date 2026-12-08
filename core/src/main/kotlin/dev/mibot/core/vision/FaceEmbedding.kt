package dev.mibot.core.vision

import kotlin.math.sqrt

/**
 * Local face descriptor — a privacy-preserving value object.
 *
 * Holds ONLY an L2-normalised float descriptor derived from a face crop. It deliberately carries no
 * pixels, no thumbnail, no image bytes, no file path and no network handle: the descriptor alone is
 * not a face image and cannot be rendered back. A test asserts this structurally.
 *
 * Persisted descriptors are still personal data — keep them on device and, in the Android layer,
 * encrypted at rest.
 *
 * Interaction-only: this type feeds personalisation (greeting a known person, remembering a
 * preference). It is NOT a motion-safety credential and must never be passed to
 * [dev.mibot.core.safety.SafetyValidator] or any actuator/motion permit path — knowing who a face is
 * says nothing about whether the floor ahead is clear.
 */
class FaceEmbedding private constructor(private val unit: FloatArray) {

    /** Number of descriptor components. Fixed for a given model. */
    val dimension: Int get() = unit.size

    /** Read-only component access; no mutable view of internal state is exposed. */
    operator fun get(index: Int): Float {
        require(index in unit.indices) { "Component index $index out of range 0..${unit.lastIndex}" }
        return unit[index]
    }

    /** Defensive copy so callers can never mutate registry state. */
    fun toFloatArray(): FloatArray = unit.copyOf()

    /**
     * Cosine similarity in [-1, 1]. Both operands are unit-norm by construction, so this is the dot
     * product; dimensions must agree because a descriptor is only meaningful against its own model.
     */
    fun cosineSimilarity(other: FaceEmbedding): Double {
        require(dimension == other.dimension) {
            "Face embedding dimension mismatch: $dimension vs ${other.dimension}"
        }
        var dot = 0.0
        for (i in 0 until dimension) dot += unit[i].toDouble() * other.unit[i]
        return dot.coerceIn(-1.0, 1.0)
    }

    override fun equals(other: Any?): Boolean =
        other is FaceEmbedding && dimension == other.dimension && unit.contentEquals(other.unit)

    override fun hashCode(): Int = unit.contentHashCode()

    /** Never prints components: descriptors are personal data and must not leak into logs. */
    override fun toString(): String = "FaceEmbedding(dimension=$dimension, unitNorm=true)"

    companion object {
        /** Guards against degenerate vectors and against a wrong-model descriptor. */
        const val MIN_DIMENSION = 8
        const val MAX_DIMENSION = 4096

        /** Below this L2 norm the vector is treated as all-zero / uninformative. */
        private const val MIN_NORM = 1e-6

        fun of(values: FloatArray): FaceEmbedding = normalize(values.size) { values[it] }

        fun of(values: DoubleArray): FaceEmbedding = normalize(values.size) { values[it].toFloat() }

        fun of(values: List<Double>): FaceEmbedding =
            normalize(values.size) { values[it].toFloat() }

        /**
         * Rejects non-finite, all-zero and out-of-range vectors, then L2-normalises. Rejection is
         * fail-fast: a NaN or zero descriptor is a broken model output, not a weak match.
         */
        private inline fun normalize(dimension: Int, component: (Int) -> Float): FaceEmbedding {
            require(dimension in MIN_DIMENSION..MAX_DIMENSION) {
                "Face embedding dimension must be in $MIN_DIMENSION..$MAX_DIMENSION, was $dimension"
            }
            val raw = FloatArray(dimension) { component(it) }
            require(raw.all { it.isFinite() }) { "Face embedding must be finite (no NaN/Inf)" }
            var sumSquares = 0.0
            for (value in raw) sumSquares += value.toDouble() * value
            val norm = sqrt(sumSquares)
            require(norm >= MIN_NORM) { "Face embedding must not be all-zero (L2 norm=$norm)" }
            val inverse = (1.0 / norm).toFloat()
            for (i in raw.indices) raw[i] = raw[i] * inverse
            return FaceEmbedding(raw)
        }
    }
}
