package dev.mibot.core.vision

import java.lang.reflect.Modifier
import kotlin.math.sqrt
import kotlin.test.*

class FaceEmbeddingTest {

    @Test fun normalisesToUnitNorm() {
        val embedding = FaceEmbedding.of(DoubleArray(8) { 3.0 })
        val expected = 1.0 / sqrt(8.0)
        // Descriptors are Float-backed; allow float precision, not double-exact.
        for (i in 0 until embedding.dimension) assertEquals(expected, embedding[i].toDouble(), 1e-6)
        assertEquals(1.0, embedding.cosineSimilarity(embedding), 1e-6)
    }

    @Test fun cosineSimilarityHasKnownValues() {
        val a = FaceEmbedding.of(DoubleArray(8) { if (it == 0) 1.0 else 0.0 })
        val b = FaceEmbedding.of(DoubleArray(8) { if (it == 1) 1.0 else 0.0 })
        val opposite = FaceEmbedding.of(DoubleArray(8) { if (it == 0) -1.0 else 0.0 })
        assertEquals(1.0, a.cosineSimilarity(a), 1e-9)
        assertEquals(0.0, a.cosineSimilarity(b), 1e-9)
        assertEquals(-1.0, a.cosineSimilarity(opposite), 1e-9)
    }

    @Test fun rejectsNonFiniteZeroAndBadDimension() {
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(DoubleArray(8) { Double.NaN }) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(DoubleArray(8) { Double.POSITIVE_INFINITY }) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(DoubleArray(8) { Double.NEGATIVE_INFINITY }) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(DoubleArray(8) { 0.0 }) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(DoubleArray(4) { 1.0 }) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(DoubleArray(FaceEmbedding.MAX_DIMENSION + 1) { 1.0 }) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(emptyList()) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(floatArrayOf(1f, 0f, 0f)) }
        assertFailsWith<IllegalArgumentException> { FaceEmbedding.of(FloatArray(8) { Float.NaN }) }
    }

    @Test fun cosineRequiresMatchingDimensions() {
        val a = FaceEmbedding.of(DoubleArray(8) { 1.0 })
        val b = FaceEmbedding.of(DoubleArray(16) { 1.0 })
        assertFailsWith<IllegalArgumentException> { a.cosineSimilarity(b) }
    }

    @Test fun copyIsDefensiveAndEqualityIsByContent() {
        val raw = DoubleArray(8) { if (it == 0) 1.0 else 0.0 }
        val a = FaceEmbedding.of(raw)
        val copy = a.toFloatArray()
        copy[0] = 99f
        assertEquals(1f, a[0])
        val b = FaceEmbedding.of(raw)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertFailsWith<IllegalArgumentException> { a[-1] }
        assertFailsWith<IllegalArgumentException> { a[8] }
    }

    @Test fun carriesNoImageBytesPathsOrNetworkHandles() {
        val stateFields = FaceEmbedding::class.java.declaredFields.filter { !Modifier.isStatic(it.modifiers) }
        assertTrue(stateFields.isNotEmpty(), "expected at least one state field")
        assertTrue(stateFields.all { it.type == FloatArray::class.java },
            "FaceEmbedding must hold only a FloatArray descriptor, found: ${stateFields.map { it.type.name }}")
        val forbidden = setOf("ByteArray", "Bitmap", "Image", "String", "File", "Path", "Url", "URL", "Buffer", "Stream")
        for (field in stateFields) {
            assertFalse(forbidden.any { field.type.simpleName.contains(it, ignoreCase = true) },
                "field ${field.name} of type ${field.type.simpleName} looks like image/path/network state")
        }
        // Descriptor values must never leak through toString.
        val text = FaceEmbedding.of(DoubleArray(8) { 0.25 }).toString()
        assertFalse(text.contains("0.25"))
    }
}
