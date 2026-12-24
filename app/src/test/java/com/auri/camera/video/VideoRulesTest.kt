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
}
