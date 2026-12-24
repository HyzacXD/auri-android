package com.auri.camera.video

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoRulesTest {
    private val full = VideoOffer(mapOf(VideoSize.HD to listOf(24, 25, 30, 60), VideoSize.UHD to listOf(24, 30)), hlg = true, curvePoints = 64, makerSteady = true, optical = true)

    @Test
    fun pausesAreMissingFromTheRecording() {
        val t = Timeline(1_000)
        assertNull(t.map(999))
        assertEquals(0L, t.map(1_000))
        assertEquals(500L, t.map(1_500))
        t.pause(2_000)
        assertTrue(t.isPaused)
        t.pause(2_100)
        assertEquals(1_000L, t.length(2_700))
        assertNull(t.map(2_050))
        t.resume(3_000)
        t.resume(3_500)
        assertNull(t.map(2_999))
        assertEquals(1_000L, t.map(3_000))
        t.pause(4_000)
        t.resume(4_500)
        assertEquals(2_100L, t.map(4_600))
        assertEquals(2_100L, t.length(4_600))
        // Sound arrives late: a moment before the pause still belongs to the recording
        assertEquals(900L, t.map(1_900))
    }

    @Test
    fun workIsShedOnlyWhenFramesGetLost() {
        val g = LoadGuard(30)
        var t = 0L
        repeat(300) { assertFalse(g.frame(t)); t += 33_333_333 }
        // One hiccup is nothing
        t += 200_000_000
        repeat(200) { assertFalse(g.frame(t)); t += 33_333_333 }
        var shed = 0
        repeat(100) { if (g.frame(t)) shed++; t += 50_000_000 }
        assertTrue("$shed", shed in 1..2)
    }

    @Test
    fun aPhoneThatOffersEverythingGetsWhatWasChosen() {
        val p = VideoPlan.of(VideoParams(VideoSize.UHD, 30, curve = VideoCurve.S_LOG3, codec = VideoCodec.AVC), full, encodes10 = true)
        assertEquals(VideoSize.UHD, p.size)
        assertEquals(LightSource.HLG, p.source)
        assertTrue(p.tenBit && p.maker && p.optical && !p.ownSteady)
        assertEquals("10 bit exist only in HEVC", VideoCodec.HEVC, p.codec)
        assertTrue(VideoPlan.of(VideoParams(steadiness = Steadiness.ACTIVE), full, true).let { it.ownSteady && !it.maker })
        assertTrue("the maker's is for 30 frames", VideoPlan.of(VideoParams(fps = 60), full, true).let { it.ownSteady && !it.maker })
        assertFalse(VideoPlan.of(VideoParams(steadiness = Steadiness.OFF), full, true).let { it.ownSteady || it.maker || it.optical })
    }

    @Test
    fun aPlainPhoneGetsTheNextBest() {
        val plain = VideoOffer(mapOf(VideoSize.HD to listOf(30)))
        val p = VideoPlan.of(VideoParams(VideoSize.UHD, 60, curve = VideoCurve.HLG), plain, encodes10 = false)
        assertEquals(VideoSize.HD, p.size)
        assertEquals(30, p.fps)
        assertEquals(VideoCurve.STANDARD, p.curve)
        assertNull(p.source)
        val log = VideoPlan.of(VideoParams(curve = VideoCurve.V_LOG), plain, encodes10 = false)
        assertEquals(LightSource.APPROXIMATE, log.source)
        assertFalse(log.tenBit)
        assertEquals(LightSource.CARRIER, VideoPlan.of(VideoParams(curve = VideoCurve.V_LOG), plain.copy(curvePoints = 64), false).source)
    }

    @Test
    fun bitratesGrowWithTheWork() {
        fun rate(w: Int, h: Int, fps: Int, codec: VideoCodec = VideoCodec.HEVC, c: VideoCurve = VideoCurve.STANDARD) = VideoPlan.bitrate(w, h, fps, codec, c)
        assertTrue(rate(1920, 1080, 30) in 12_000_000..20_000_000)
        assertTrue(rate(3840, 2160, 30) in 40_000_000..60_000_000)
        assertTrue(rate(1920, 1080, 60) > rate(1920, 1080, 30))
        assertTrue(rate(1920, 1080, 30, VideoCodec.AVC) > rate(1920, 1080, 30))
        assertTrue(rate(1920, 1080, 30, c = VideoCurve.S_LOG3) > rate(1920, 1080, 30))
    }

    @Test
    fun theFullSensorIsUsedWhereItIsFastEnough() {
        val o = full.copy(whole = mapOf(VideoSize.HD to listOf(24, 30), VideoSize.UHD to listOf(24)))
        fun plan(shape: VideoShape, size: VideoSize, fps: Int) = VideoPlan.of(VideoParams(size, fps, shape), o, true)
        assertTrue(plan(VideoShape.SENSOR, VideoSize.HD, 30).let { it.whole && !it.maker && it.ownSteady })
        assertTrue(plan(VideoShape.SQUARE, VideoSize.UHD, 24).whole)
        assertFalse("too slow", plan(VideoShape.SENSOR, VideoSize.UHD, 30).whole)
        assertTrue("60 is cut from 16:9", plan(VideoShape.POST, VideoSize.HD, 60).let { !it.whole && it.fps == 60 })
        for (s in listOf(VideoShape.WIDE, VideoShape.SCOPE, VideoShape.XPAN)) assertFalse(plan(s, VideoSize.HD, 30).whole)
        assertEquals(listOf(24, 25, 30, 60), o.rates(VideoSize.HD, VideoShape.SENSOR))
    }

    @Test
    fun filmsAreCutWithoutChangingPixels() {
        val wide = Pixels(3840, 2160)
        val whole = Pixels(4096, 3072)
        fun film(from: Pixels, s: VideoShape, off: Double = 0.01, ok: (Pixels) -> Boolean = { true }) = VideoCut.of(from, s, ok).also {
            assertEquals("$s", s.ratio, it.film.long.toDouble() / it.film.short, s.ratio * off)
            assertTrue("$s in even places", (it.stream.long - it.part.long) % 2 == 0 && (it.stream.short - it.part.short) % 2 == 0)
            assertTrue("$s fits", it.part.long <= from.long && it.part.short <= from.short)
        }
        assertEquals(wide, film(wide, VideoShape.WIDE).film)
        assertEquals(Pixels(1920, 1080), film(Pixels(1920, 1080), VideoShape.WIDE).film)
        assertEquals(whole, film(whole, VideoShape.SENSOR).film)
        assertEquals(Pixels(3840, 1606), film(wide, VideoShape.SCOPE).film)
        assertEquals(Pixels(3840, 1418), film(wide, VideoShape.XPAN).film)
        assertEquals(Pixels(1350, 1080), film(Pixels(1920, 1080), VideoShape.POST).film)
        assertEquals(Pixels(3072, 3072), film(whole, VideoShape.SQUARE).film)
        for (from in listOf(wide, whole, Pixels(4080, 3060), Pixels(1920, 1440), Pixels(1280, 720), Pixels(640, 480))) for (s in VideoShape.entries) {
            film(from, s)
            // Steps of 16 cannot meet every shape in a small picture
            val coarse = film(from, s, 0.04) { it.long % 16 == 0 && it.short % 16 == 0 }.film
            assertTrue("$from $s $coarse", coarse.long % 16 == 0 && coarse.short % 16 == 0)
            // An encoder that ends at 4K or 1080p: the whole part in fewer pixels
            val most = if (from.long > 2_000) 3840 * 2160 else 1920 * 1080
            val c = film(from, s, 0.04) { it.long * it.short <= most }
            assertTrue("$from $s ${c.film}", c.film.long * c.film.short in most / 3..most || from.long < 1_500)
        }
    }

    @Test
    fun pointsOfTheFilmAreFoundInTheFrame() {
        val p = VideoPlan.of(VideoParams(shape = VideoShape.SQUARE, steadiness = Steadiness.ACTIVE), full, true).copy(cut = VideoCut.of(Pixels(1920, 1080), VideoShape.SQUARE) { true })
        val (u, v) = p.kept(sideways = true)
        assertEquals(1f, u, 1e-6f)
        assertEquals(1080f / 1920, v, 1e-6f)
        assertEquals(v to u, p.kept(sideways = false))
        assertEquals("the upper edge of the film", 0.1f + 0.8f * (1 - v) / 2, p.inFrame(0f, v), 1e-5f)
        for (x in listOf(0f, 0.3f, 1f)) assertEquals(x, p.inView(p.inFrame(x, v), v), 1e-5f)
    }

    @Test
    fun theWholeSensorComesInASizeThatIsFastEnough() {
        fun ms(vararg sizes: Triple<Int, Int, Double>) = sizes.associate { (w, h, t) -> Pixels(w, h) to (t * 1e6).toLong() }
        // What a vivo X300 Pro lists for its main lens
        val vivo = ms(
            Triple(4096, 3072, 33.333333), Triple(4080, 3072, 33.333333), Triple(4032, 3024, 50.0), Triple(3840, 2160, 16.666666), Triple(3264, 2448, 33.333333),
            Triple(1920, 1440, 33.333333), Triple(1920, 1080, 16.666666), Triple(1440, 1080, 33.333333)
        )
        assertEquals(Pixels(4080, 3072), Pixels.whole(vivo, VideoSize.UHD))
        assertEquals(Pixels(1920, 1440), Pixels.whole(vivo, VideoSize.HD))
        assertEquals("the nearest if all are slow", Pixels(4032, 3024), Pixels.whole(ms(Triple(4096, 3072, 50.0), Triple(4032, 3024, 50.0)), VideoSize.UHD))
        assertEquals("speed not told", Pixels(4000, 3000), Pixels.whole(ms(Triple(4000, 3000, 0.0), Triple(4096, 3072, 0.0)), VideoSize.UHD))
        assertNull(Pixels.whole(ms(Triple(3840, 2160, 16.0)), VideoSize.UHD))
    }
}
