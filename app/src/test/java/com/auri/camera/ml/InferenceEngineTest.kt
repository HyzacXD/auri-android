package com.auri.camera.ml

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class InferenceEngineTest {

    @Test
    fun floatTensorValidatesShapeAndEquality() {
        val a = FloatTensor(longArrayOf(1L, 3L, 2L, 2L), FloatArray(12) { it * 0.5f })
        val b = FloatTensor(longArrayOf(1L, 3L, 2L, 2L), FloatArray(12) { it * 0.5f })
        val c = FloatTensor(longArrayOf(1L, 3L, 2L, 2L), FloatArray(12) { it * 0.25f })

        assertEquals(4, a.rank)
        assertEquals(12, a.elementCount)
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
        assertNotEquals(a, c)
    }

    @Test(expected = IllegalArgumentException::class)
    fun floatTensorRejectsEmptyShape() {
        FloatTensor(LongArray(0), FloatArray(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun floatTensorRejectsNonPositiveDim() {
        FloatTensor(longArrayOf(1L, 0L, 4L), FloatArray(0))
    }

    @Test(expected = IllegalArgumentException::class)
    fun floatTensorRejectsDataSizeMismatch() {
        FloatTensor(longArrayOf(1L, 3L, 4L, 4L), FloatArray(10))
    }

    @Test
    fun defaultPolicySelectsPlainCpuWithNoVendorBackend() {
        val policy = InferencePolicySelector.DEFAULT.select("m9_distill_lowres")
        assertEquals(InferenceBackend.ORT_CPU, policy.backend)
        assertTrue(policy.intraOpNumThreads in 2..4)
        assertEquals(1, policy.interOpNumThreads)
        assertTrue(policy.allowCpuFallback)

        // Verify no vendor EPs (NNAPI, QNN, NeuroPilot) exist in InferenceBackend yet
        val names = InferenceBackend.entries.map { it.name }.toSet()
        assertEquals(setOf("ORT_CPU_XNNPACK", "ORT_CPU"), names)
    }

    @Test
    fun memoryAndAssetModelResolversResolveAliasesAndOverrides() {
        val mem = MemoryModelResolver(mapOf("m1" to byteArrayOf(1, 2, 3)))
        assertTrue(mem.isAvailable("m1"))
        assertFalse(mem.isAvailable("missing"))
        assertArrayEquals(byteArrayOf(1, 2, 3), mem.loadBytes("m1"))
        assertNull(mem.loadBytes("missing"))

        val assetResolver = AssetModelResolver(
            assets = null,
            initialAliases = mapOf("m9_distill_lowres" to "leica_engine/m9_distill_lowres.onnx")
        )
        assertEquals("leica_engine/m9_distill_lowres.onnx", assetResolver.resolveAssetPath("m9_distill_lowres"))
        assertEquals("other/model.onnx", assetResolver.resolveAssetPath("other/model.onnx"))
        assertFalse(assetResolver.isAvailable("m9_distill_lowres"))

        assetResolver.registerBytes("m9_distill_lowres", byteArrayOf(7, 8, 9))
        assertTrue(assetResolver.isAvailable("m9_distill_lowres"))
        assertArrayEquals(byteArrayOf(7, 8, 9), assetResolver.loadBytes("m9_distill_lowres"))
    }
}
