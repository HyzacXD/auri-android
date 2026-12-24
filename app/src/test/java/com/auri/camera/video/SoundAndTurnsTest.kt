package com.auri.camera.video

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class SoundAndTurnsTest {
    private fun tone(hz: Double) = ShortArray(48_000 * 2) { (10_000 * sin(2 * PI * hz * (it / 2) / 48_000)).toInt().toShort() }

    /** How much of a tone comes through, after the filter has settled. */
    private fun passes(hz: Double): Double {
        val data = tone(hz)
        val before = SoundRecorder.rms(data)
        val filter = LowCut(2, 48_000)
        // In pieces, as from the microphone
        val out = data.toList().chunked(2048).flatMap { val a = it.toShortArray(); filter.apply(a, a.size); a.toList() }.toShortArray()
        return SoundRecorder.rms(out.copyOfRange(48_000, out.size)) / before
    }

    @Test
    fun windIsCutAndVoicesStay() {
        assertTrue("wind at 40 Hz: ${passes(40.0)}", passes(40.0) < 0.03)
        assertEquals("the limit", 0.707, passes(120.0), 0.03)
        for (hz in listOf(300.0, 1_000.0, 8_000.0)) assertEquals("$hz Hz", 1.0, passes(hz), 0.03)
    }

    @Test
    fun masksTurnLikePictures() {
        val v = floatArrayOf(1f, 2f, 3f, 4f, 5f, 6f) // 3 wide, 2 high
        assertArrayEquals(floatArrayOf(4f, 1f, 5f, 2f, 6f, 3f), PersonFollower.turn(v, 3, 2, 1), 0f)
        assertArrayEquals(floatArrayOf(6f, 5f, 4f, 3f, 2f, 1f), PersonFollower.turn(v, 3, 2, 2), 0f)
        assertArrayEquals(v, PersonFollower.turn(PersonFollower.turn(v, 3, 2, 1), 2, 3, 3), 0f)
    }

    /** A face found in the turned picture has to end up where it is in the frame. */
    @Test
    fun boxesTurnBack() {
        val r = Random(1)
        repeat(20) {
            val x = r.nextFloat()
            val y = r.nextFloat()
            // One turn clockwise takes the top edge to the right one
            assertBox(SubjectBox(x, y, 0.1f, 0.2f), SubjectFollower.back(SubjectBox(1 - y, x, 0.2f, 0.1f), 1))
            assertBox(SubjectBox(x, y, 0.1f, 0.2f), SubjectFollower.back(SubjectBox(1 - x, 1 - y, 0.1f, 0.2f), 2))
            assertBox(SubjectBox(x, y, 0.1f, 0.2f), SubjectFollower.back(SubjectBox(y, 1 - x, 0.2f, 0.1f), 3))
        }
    }

    private fun assertBox(a: SubjectBox, b: SubjectBox) {
        assertArrayEquals(floatArrayOf(a.x, a.y, a.width, a.height), floatArrayOf(b.x, b.y, b.width, b.height), 1e-5f)
    }

    /** Sensor upright by the hint: what the player shows must be the upright frame, for the selfie seen by others. */
    @Test
    fun encoderPicturesAreUprightAfterThePlayersTurn() {
        for (orientation in listOf(0, 90, 180, 270)) for (mirrored in listOf(false, true)) {
            val m = EncoderSurface.toUpright(orientation, mirrored)
            val x = 0.2f
            val y = 0.3f
            // The player turns the file clockwise: the shown point (x, y) is this one of the file
            val (u, v) = when (orientation) {
                90 -> y to 1 - x
                180 -> 1 - x to 1 - y
                270 -> 1 - y to x
                else -> x to y
            }
            assertEquals("$orientation $mirrored", if (mirrored) 1 - x else x, m[0] * u + m[3] * v + m[6], 1e-5f)
            assertEquals("$orientation $mirrored", y, m[1] * u + m[4] * v + m[7], 1e-5f)
        }
    }

    /** The corners of a cut film are those of the middle part of the upright frame. */
    @Test
    fun aCutFilmShowsTheMiddle() {
        val cut = VideoCut.of(Pixels(1920, 1080), VideoShape.SQUARE) { true }
        for (orientation in listOf(0, 90, 180, 270)) for (mirrored in listOf(false, true)) {
            val whole = EncoderSurface.toUpright(orientation, mirrored)
            val m = EncoderSurface.toUpright(orientation, mirrored, cut)
            for ((u, v) in listOf(0f to 0f, 1f to 0f, 0.3f to 0.8f)) {
                val a = 0.5f + (u - 0.5f) * cut.keepLong
                for (k in 0..1) assertEquals("$orientation $mirrored", whole[k] * a + whole[3 + k] * v + whole[6 + k], m[k] * u + m[3 + k] * v + m[6 + k], 1e-5f)
            }
        }
    }
}
