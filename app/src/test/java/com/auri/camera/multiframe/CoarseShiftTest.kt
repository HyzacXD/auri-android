package com.auri.camera.multiframe

import java.util.Random
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CoarseShiftTest {
    private val w = 400
    private val h = 300

    /** A dim room: soft shapes, seen from [dx], [dy] further. [noise] 0.025 is nearly their contrast and twice that of a very dark photo at this size. */
    private fun view(dx: Int, dy: Int, seed: Long, noise: Float, offset: Float = 0f): GrayImage {
        val r = Random(seed)
        return GrayImage(w, h, FloatArray(w * h) {
            val x = it % w + dx
            val y = it / w + dy
            val v = 0.03 * sin(x / 23.0 + 0.4 * cos(y / 31.0)) * cos(y / 19.0) + if (x in 120..180 && y in 90..200) 0.04 else 0.0
            (0.3 + v).toFloat() + offset + noise * r.nextGaussian().toFloat()
        })
    }

    @Test
    fun findsTheShiftWhereNoPointCanBeSeen() {
        for ((dx, dy) in listOf(0 to 0, 9 to -7, -26 to 14, 31 to 30)) {
            // View b shows at x - dx what view a shows at x
            val (x, y) = CoarseShift.find(view(0, 0, 1, 0.025f), view(dx, dy, 2, 0.025f, offset = 0.05f), 0.085)
            assertTrue("$dx, $dy: found $x, $y", abs(x + dx) <= 2 && abs(y + dy) <= 2)
        }
    }

    @Test
    fun neverFurtherThanAllowed() {
        val (x, y) = CoarseShift.find(view(0, 0, 1, 0f), view(80, 0, 1, 0f), 0.05)
        assertTrue("$x, $y", abs(x) <= 0.05 * w && abs(y) <= 0.05 * w)
        assertEquals(0 to 0, CoarseShift.find(view(0, 0, 1, 0f), view(0, 0, 1, 0f), 0.085))
    }
}
