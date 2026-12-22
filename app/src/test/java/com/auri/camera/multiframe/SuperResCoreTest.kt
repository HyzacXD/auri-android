package com.auri.camera.multiframe

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min

/** Cases of `scripts/superres/main.swift`. The y flip of Core Image does not exist here. */
class SuperResCoreTest {
    private val h = SRMatrix(doubleArrayOf(1.002, 0.013, 5.25, -0.012, 0.998, -3.5, 1.5e-6, -2e-6, 1.0))

    @Test
    fun inverse() {
        val round = (h * h.inverse!!).normalized()!!
        for (i in 0 until 9) assertEquals(SRMatrix.IDENTITY.m[i], round.m[i], 1e-9)
        assertNull(SRMatrix(DoubleArray(9)).inverse)
        for ((x, y) in listOf(0.0 to 0.0, 4031.0 to 0.0, 0.0 to 3023.0, 4031.0 to 3023.0, 1234.0 to 987.0)) {
            val i = h.inverse!!
            assertEquals(x, i.x(h.x(x, y), h.y(x, y)), 1e-6)
            assertEquals(y, i.y(h.x(x, y), h.y(x, y)), 1e-6)
        }
        val f = h.toFloats()
        val fx = (f[0] * 4031f + f[1] * 3023f + f[2]) / (f[6] * 4031f + f[7] * 3023f + f[8])
        assertEquals("float is enough at the far corner", h.x(4031.0, 3023.0), fx.toDouble(), 0.002)
    }

    @Test
    fun pixelScaleKeepsEdges() {
        // Pixel 0 of a half-size picture covers pixels 0 and 1, so its centre is at 0.5
        assertEquals(0.5, SRMatrix.pixelScale(2.0).x(0.0, 0.0), 1e-12)
        assertEquals(-0.25, SRMatrix.pixelScale(0.5).y(0.0, 0.0), 1e-12)
    }

    @Test
    fun stripRows() {
        assertEquals(0 until 129, SuperResGeometry.anchorRows(0, 256, 3024))
        assertEquals(127 until 257, SuperResGeometry.anchorRows(256, 512, 3024))
        assertEquals(3023, SuperResGeometry.anchorRows(5888, 6048, 3024).last)
        val tilt = SRMatrix(doubleArrayOf(0.9998, -0.0175, 20.0, 0.0175, 0.9998, -30.0, 0.0, 0.0, 1.0))
        for (y0 in 0 until 6048 step 256) {
            val a = SuperResGeometry.anchorRows(y0, y0 + 256, 3024)
            val m = SuperResGeometry.movingRows(tilt, a, 4032, 3024)!!
            for (x in 0 until 4032 step 31) for (y in a) {
                val v = tilt.y(x.toDouble(), y.toDouble())
                if (v in 0.0..3023.0) assertTrue(m.first <= max(0.0, v - 2) && m.last >= min(3023.0, v + 2))
            }
        }
        assertNull(SuperResGeometry.movingRows(SRMatrix.translation(0.0, 5000.0), 0 until 129, 4032, 3024))
    }
}
