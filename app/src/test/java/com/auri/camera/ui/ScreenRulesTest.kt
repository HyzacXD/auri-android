package com.auri.camera.ui

import com.auri.camera.audio.Synth
import com.auri.camera.camera.CameraStatus
import com.auri.camera.camera.FlashMode
import com.auri.camera.camera.LensStop
import com.auri.camera.camera.PhysicalLensKind
import com.auri.camera.model.CaptureBody
import com.auri.camera.model.CaptureMode
import com.auri.camera.model.NormalAlgo
import com.auri.camera.ui.camera.ScreenRules
import com.auri.camera.video.VideoOffer
import com.auri.camera.video.VideoParams
import com.auri.camera.video.VideoPlan
import com.auri.camera.video.VideoSize
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class ScreenRulesTest {
    private fun stop(z: Double, label: String) = LensStop(label, (24 * z).toInt(), z, label, PhysicalLensKind.WIDE)
    private val x300 = listOf(stop(0.625, ".6"), stop(1.0, "1"), stop(2.0, "2"), stop(3.54, "3.5"))

    @Test
    fun viewfinderFitsEveryScreenInItsShape() {
        for ((w, h) in listOf(320f to 220f, 360f to 500f, 411f to 640f, 800f to 480f, 840f to 1000f)) for (b in CaptureBody.entries) {
            val (vw, vh) = ScreenRules.viewfinder(b, w, h)
            assertTrue("$b in $w x $h: $vw x $vh", vw in 1f..w && vh in 1f..h)
            assertEquals("$b in $w x $h", b.aspectRatio, vh / vw, 0.01f)
        }
    }

    @Test
    fun recordingsShowTheirLengthAndSize() {
        assertEquals(listOf("0:00", "0:59", "1:00", "59:59", "1:00:00", "2:03:04"), listOf(0.0, 59.9, 60.0, 3599.9, 3600.0, 7384.0).map(ScreenRules::clock))
        val offer = VideoOffer(mapOf(VideoSize.HD to listOf(24, 30, 60), VideoSize.UHD to listOf(24, 30)))
        fun tag(p: VideoParams) = ScreenRules.videoTag(VideoPlan.of(p, offer, true))
        assertEquals("1080·30", tag(VideoParams()))
        assertEquals("4K·24", tag(VideoParams(size = VideoSize.UHD, fps = 24)))
        assertEquals("VIDEO", ScreenRules.videoTag(null))
    }

    @Test
    fun zeroLagIsOfferedOnlyWhereItChangesThePhoto() {
        val s = CameraStatus(canZeroLag = true, hasRaw = true)
        fun offers(m: CaptureMode = CaptureMode.NORMAL, a: NormalAlgo = NormalAlgo.HARDWARE_ISP, status: CameraStatus = s, auto: Boolean = true) =
            ScreenRules.offersZeroLag(m, a, status, auto)
        assertEquals(listOf(CaptureMode.NORMAL), CaptureMode.entries.filter { offers(it) })
        assertEquals(listOf(NormalAlgo.HARDWARE_ISP), NormalAlgo.entries.filter { offers(a = it) })
        assertTrue("without RAW the phone processes the photo", offers(a = NormalAlgo.RAW_HDR, status = s.copy(hasRaw = false)))
        assertTrue("the torch is no flash", offers(status = s.copy(flash = FlashMode.TORCH)))
        assertFalse(offers(status = s.copy(flash = FlashMode.ON)) || offers(status = s.copy(canZeroLag = false)) || offers(auto = false))
    }

    @Test
    fun dialDoublesSnapsAndStaysInRange() {
        assertEquals(4.6, ScreenRules.scrubbed(2.3, -122f, 0.6..30.0, x300), 1e-9)
        assertEquals("snaps", 2.0, ScreenRules.scrubbed(1.0, -121f, 0.6..30.0, x300), 0.0)
        assertEquals(30.0, ScreenRules.scrubbed(20.0, -900f, 0.6..30.0, x300), 0.0)
        assertEquals("a lens outside the range attracts nothing", 0.65, ScreenRules.scrubbed(0.65, 0f, 0.64..3.0, x300), 1e-9)
        assertNotEquals(ScreenRules.zoomMark(1.0), ScreenRules.zoomMark(1.1))
        assertEquals(listOf(".6×", "1×", "2×", "3.5×", "5×", "10×", "15×"), ScreenRules.dialMarks(x300, 0.6..30.0).map { it.second })
    }

    @Test
    fun evAndTimer() {
        assertEquals(3f, ScreenRules.evAt(-1f), 0f)
        assertEquals(0f, ScreenRules.evAt(0.51f), 0f)
        assertEquals(-1.5f, ScreenRules.evAt(0.75f), 0f)
        assertEquals(5.0, ScreenRules.timerAfterDrag(3.0, 36f), 0.0)
        assertEquals(1.0, ScreenRules.timerAfterDrag(3.0, -500f), 0.0)
        assertEquals(1, ScreenRules.countdown(0.02))
        assertEquals(3, ScreenRules.countdown(2.4))
    }

    @Test
    fun computedSoundsAreCleanAndAudible() {
        for (s in Synth.entries) {
            val pcm = s.samples()
            val peak = pcm.maxOf { abs(it.toInt()) }
            assertTrue("$s peak $peak", peak in 3000..32767)
            assertTrue("$s begins and ends silent", abs(pcm.first().toInt()) < 400 && abs(pcm.last().toInt()) < 400)
        }
    }
}
