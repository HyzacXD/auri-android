package com.auri.camera.camera

import com.auri.camera.model.CaptureBody
import com.auri.camera.model.DeviceCaptureOrientation
import com.auri.camera.model.DeviceCaptureOrientation.LANDSCAPE_LEFT
import com.auri.camera.model.DeviceCaptureOrientation.LANDSCAPE_RIGHT
import com.auri.camera.model.DeviceCaptureOrientation.PORTRAIT
import com.auri.camera.model.DeviceCaptureOrientation.PORTRAIT_UPSIDE_DOWN
import com.auri.camera.model.LongExposureMode
import com.auri.camera.model.ManualCamParams
import com.auri.camera.model.SceneTier
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.min

class CameraRulesTest {
    private fun cam(id: String, focal: Int, front: Boolean = false, listed: Boolean = false, members: Set<String> = emptySet(), zoom: ClosedFloatingPointRange<Float> = 1f..10f, maxIso: Float = 6400f) =
        CameraInfo(id, front, focal, 1.8, listed = listed, physicalIds = members, zoom = zoom, limits = SensorLimits(maxIso = maxIso))

    /** As measured on the vivo X300 Pro. */
    private val vivo = listOf(
        cam("0", 24, listed = true, members = setOf("2", "3", "4"), zoom = 0.6f..103f), cam("1", 20, front = true, listed = true),
        cam("2", 24), cam("3", 85), cam("4", 15), cam("5", 200), cam("6", 400), cam("7", 0, front = true, maxIso = 0f)
    )

    @Test
    fun vivoLensesOpenDirectlyAndConvertersStayHidden() {
        val set = LensSet.of(vivo)
        assertEquals(listOf("4", "2", "3"), set.back.map { it.camera.id })
        assertEquals("1", set.front!!.camera.id)
        assertEquals(listOf(".6", "1", "2", "3.5"), set.stops(false).map { it.label })
        assertEquals(listOf(15, 24, 48, 85), set.stops(false).map { it.focalMM })
        assertEquals(17.7, set.maxZoom, 0.05)
        assertEquals("0", set.teles[0].routes[1].camera.id)
        assertEquals(85 / 24.0, set.teles[0].routes[1].zoomAtNative, 1e-9)
        assertEquals(listOf(85, 200, 400), LensSet.of(vivo, teleconverter = true).teles.map { it.focalMM })
    }

    @Test
    fun otherPhones() {
        val single = LensSet.of(listOf(cam("0", 27, listed = true), cam("1", 25, front = true, listed = true)))
        assertEquals(listOf("1", "2"), single.stops(false).map { it.label })
        assertEquals(1.0, single.minZoom, 0.0)
        val fixed = LensSet.of(listOf(cam("0", 27, listed = true, zoom = 1f..1f)))
        assertEquals("nothing to zoom", listOf("1"), fixed.stops(false).map { it.label })
        assertEquals(1.0, fixed.maxZoom, 0.0)
        // Two telephotos, one of them near 2x, behind a logical camera
        val many = LensSet.of(listOf(
            cam("0", 24, listed = true, members = setOf("2", "3", "4", "5"), zoom = 0.5f..100f),
            cam("2", 24), cam("3", 13), cam("4", 50), cam("5", 230)
        ))
        assertEquals(listOf(".5", "1", "2.1", "9.6"), many.stops(false).map { it.label })
        assertEquals(listOf("tele", "tele230"), many.stops(false).takeLast(2).map { it.id })
        assertTrue(LensSet.of(emptyList()).stops(false).isEmpty())
        val frontOnly = LensSet.of(listOf(cam("1", 25, front = true, listed = true)))
        assertNull(frontOnly.lensFor(1.0, null))
    }

    @Test
    fun zoomKeepsALensWithinItsBand() {
        val s = LensSet.of(vivo)
        val tele = s.teles[0]
        // 85 mm is 3.54x: below it the telephoto cannot zoom out any further
        assertSame(s.wide, s.lensFor(3.5, tele))
        assertSame(tele, s.lensFor(3.6, tele))
        assertSame(s.wide, s.lensFor(3.5, s.wide))
        assertSame("a little longer when zooming in", s.wide, s.lensFor(3.6, s.wide))
        assertSame(tele, s.lensFor(3.7, s.wide))
        assertSame("its button", tele, s.lensFor(tele.displayZoom, s.wide))
        assertSame(s.ultraWide, s.lensFor(0.97, s.wide))
        assertSame(s.ultraWide, s.lensFor(1.01, s.ultraWide))
        assertSame("its button", s.wide, s.lensFor(1.0, s.ultraWide))
        assertSame(s.wide, s.lensFor(1.0, tele))
        for (from in s.back) for (i in 60..600) {
            val z = i / 100.0
            val l = s.lensFor(z, from)!!
            assertTrue("$z x on ${l.focalMM} mm", z >= l.displayZoom * 0.998 || l === s.ultraWide)
        }
        assertEquals(1.0, s.localZoom(3.45, tele, false), 0.0)
        assertEquals(1.6, s.localZoom(1.0, s.ultraWide!!, true), 1e-9)
    }

    @Test
    fun touchesMapToTheSensor() {
        fun at(x: Float, y: Float, front: Boolean, sensor: Int) = FrameGeometry.viewToSensor(x, y, 300f, 400f, 0.75f, front, sensor)
        // Top left of a back camera's upright picture is the bottom left of its sensor
        assertEquals(0.1f to 0.9f, at(30f, 40f, false, 90))
        // The mirrored front camera: screen left is the picture's right
        val (x, y) = at(30f, 40f, true, 270)
        assertEquals(0.9f, x, 1e-6f)
        assertEquals(0.9f, y, 1e-6f)
        // A square view shows only the middle of a 3:4 frame
        assertEquals(0.5f - 0.375f, FrameGeometry.viewToSensor(150f, 0f, 300f, 300f, 0.75f, false, 90).first, 1e-6f)
        assertArrayEquals(intArrayOf(0, 2640, 360, 3000), FrameGeometry.meteringRect(0.02f, 0.98f, 4000, 3000))
    }

    @Test
    fun exifOrientationsTurnThenMirror() {
        assertEquals(listOf(1, 6, 3, 8), listOf(0, 90, 180, 270).map { FrameGeometry.exifOrientation(it, false) })
        assertEquals(listOf(2, 5, 4, 7), listOf(0, 90, 180, 270).map { FrameGeometry.exifOrientation(it, true) })
        for (o in DeviceCaptureOrientation.entries) assertEquals(o.exifOrientation, FrameGeometry.toUpright(o))
    }

    @Test
    fun gravityDecidesOrientation() {
        assertEquals(PORTRAIT, MotionMath.orientation(0.0, -1.0, 0.0, LANDSCAPE_LEFT))
        assertEquals(LANDSCAPE_LEFT, MotionMath.orientation(-1.0, 0.0, 0.0, PORTRAIT))
        assertEquals(LANDSCAPE_RIGHT, MotionMath.orientation(1.0, 0.0, 0.0, PORTRAIT))
        assertEquals(PORTRAIT_UPSIDE_DOWN, MotionMath.orientation(0.0, 1.0, 0.0, PORTRAIT))
        assertEquals("diagonal keeps", PORTRAIT, MotionMath.orientation(-0.7, -0.7, 0.0, PORTRAIT))
        assertEquals("flat keeps", LANDSCAPE_LEFT, MotionMath.orientation(0.0, -0.1, -0.99, LANDSCAPE_LEFT))
        for ((g, o) in listOf((0.0 to -1.0) to PORTRAIT, (-1.0 to 0.0) to LANDSCAPE_LEFT, (1.0 to 0.0) to LANDSCAPE_RIGHT, (0.0 to 1.0) to PORTRAIT_UPSIDE_DOWN)) {
            val l = MotionMath.level(g.first, g.second, 0.0, 0.01, PORTRAIT)
            assertEquals(o, l.orientation)
            assertEquals(0.0, l.rollDeg, 1e-9)
            assertTrue(l.isTripodSteady)
        }
        assertFalse(MotionMath.level(0.0, -1.0, 0.0, 0.05, PORTRAIT).isTripodSteady)
    }

    @Test
    fun flashFiresOnlyInModesOfOnePicture() = assertEquals(
        listOf(com.auri.camera.model.CaptureMode.NORMAL, com.auri.camera.model.CaptureMode.FAST, com.auri.camera.model.CaptureMode.DOUBLE_EXP),
        com.auri.camera.model.CaptureMode.entries.filter { it.usesFlash }
    )

    private val limits = SensorLimits(72f, 19200f, 1e-4, 32.0)

    @Test
    fun nightExposures() {
        assertNull(ExposurePlans.night(Exposure(0.005, 200f), limits, false, 1.0, SceneTier.INDOOR, true))
        val dark = Exposure(0.05, 3200f)
        val hand = ExposurePlans.night(dark, limits, false, 1.0, SceneTier.DARK, true)!!
        assertEquals(0.10, hand.sec, 1e-9)
        assertEquals(2800f, hand.iso, 1f)
        val tripod = ExposurePlans.night(dark, limits, true, 1.0, SceneTier.DARK, true)!!
        assertEquals(0.5, tripod.sec, 1e-9)
        assertEquals(800f, tripod.iso, 1f)
        assertEquals(0.04, ExposurePlans.night(dark, limits, false, 5.0, SceneTier.DARK, true)!!.sec, 1e-9)
        assertEquals(3200f, ExposurePlans.night(dark, limits, false, 5.0, SceneTier.DARK, true)!!.iso, 0f)
        assertEquals("no stabiliser", 0.05, ExposurePlans.night(dark, limits, false, 1.0, SceneTier.DARK, false)!!.sec, 1e-9)
        fun sec(hand: Double, subject: Double = 0.0, tripod: Boolean = false, zoom: Double = 1.0, ois: Boolean = true) =
            ExposurePlans.night(dark, limits, tripod, zoom, SceneTier.DARK, ois, SceneMotion(hand, subject))!!.sec
        assertEquals("calm hand", 1.0 / 3, sec(3.0), 1e-9)
        assertEquals("usual hand", 0.1, sec(20.0), 1e-9)
        assertEquals("shaky hand", 0.05, sec(90.0), 1e-9)
        assertEquals("calm hand, long lens", 0.2, sec(10.0, zoom = 5.0), 1e-9)
        assertEquals("no stabiliser", 0.1, sec(3.0, ois = false), 1e-9)
        assertEquals("tripod", min(1.0, limits.maxSec), sec(0.5, tripod = true), 1e-9)
        assertEquals("a child", 1.0 / 40, sec(3.0, subject = 900.0), 1e-9)
        assertEquals("someone who talks", 0.1, sec(3.0, subject = 40.0, tripod = true), 1e-9)
        assertEquals("frames of a second each", 5, ExposurePlans.nightFrames(true, 5, true, 1.0))
        assertEquals(listOf(6, 10, 14, 7), listOf(3 to false, 5 to false, 8 to false, 5 to true).map { ExposurePlans.nightFrames(true, it.first, it.second) })
        assertEquals(0.025, ExposurePlans.nightHighlight(hand, limits, 1.0).sec, 1e-9)
        assertEquals(1 / 60.0, ExposurePlans.nightHighlight(tripod, limits, 5.0).sec, 1e-9)
        assertEquals(2944 to 2208, ExposurePlans.nightSize(4096, 3072))
        assertEquals(1000 to 750, ExposurePlans.nightSize(1000, 750))
    }

    @Test
    fun longExposures() {
        fun plan(m: LongExposureMode, live: Exposure, steady: Boolean = false, burnt: Float = 0f) = ExposurePlans.longExposure(m, live, limits, steady, burnt)
        val room = Exposure(0.01, 400f)
        // The lowest ISO first, and then only as slow as the scene allows
        assertEquals(72f, plan(LongExposureMode.SILKY_WATER, room).exposure.iso)
        assertEquals(4.0 / 72, plan(LongExposureMode.SILKY_WATER, room).exposure.sec, 1e-6)
        val street = plan(LongExposureMode.NEON_TRAILS, Exposure(0.05, 800f)).exposure
        assertEquals(0.05, street.sec, 1e-9)
        assertEquals(282.9f, street.iso, 0.5f)
        // Handheld no slower than on a tripod
        val dusk = Exposure(0.05, 800f)
        assertEquals(1.0 / 15, plan(LongExposureMode.SILKY_WATER, dusk).exposure.sec, 1e-9)
        assertEquals(0.25, plan(LongExposureMode.SILKY_WATER, dusk, steady = true).exposure.sec, 1e-9)
        // The light stays the same in every mode that can keep it
        for (m in listOf(LongExposureMode.SILKY_WATER, LongExposureMode.MOVING_CROWD, LongExposureMode.STARRY_SKY)) {
            for (steady in listOf(false, true)) assertEquals("$m", dusk.product, plan(m, dusk, steady).exposure.product, 0.5)
        }
        // Full sun: many short frames instead of a grey filter, not a white picture
        val sun = Exposure(0.0002, 100f)
        for (m in LongExposureMode.entries.filter { it != LongExposureMode.LIGHT_PAINTING }) assertTrue("$m", plan(m, sun).exposure.product <= sun.product * 1.01)
        val bright = plan(LongExposureMode.SILKY_WATER, sun, burnt = 0.05f)
        assertEquals(sun.product * 0.7, bright.exposure.product, 1e-3)
        assertEquals(1 / 0.7f, bright.gain, 1e-4f)
        assertEquals("1/20 ISO 283", street.label)
        // Six frames at least, however dark the sky
        val sky = ExposurePlans.longExposure(LongExposureMode.STARRY_SKY, Exposure(0.1, 6400f), limits, true, seconds = 2.0).exposure
        assertTrue("${sky.sec}", sky.sec <= 1.0 / 3 + 1e-9)
        assertEquals(752 to 2006, ExposurePlans.longExposureSize(CaptureBody.PHOTO_43, PORTRAIT, 2006).let { (it.first / 2) to it.second })
        assertEquals(2006 to 740, ExposurePlans.longExposureSize(CaptureBody.XPAN, LANDSCAPE_LEFT, 2006))
        assertEquals(2400 to 2400, ExposurePlans.longExposureSize(CaptureBody.RATIO_11, PORTRAIT, 4012))
    }

    @Test
    fun manualExposure() {
        val live = Exposure(0.02, 333f)
        assertNull(ExposurePlans.manual(ManualCamParams(ev = 1f), live, limits))
        assertEquals(Exposure(0.5, 333f), ExposurePlans.manual(ManualCamParams(shutterIndex = 13), live, limits))
        assertEquals(Exposure(0.02, 72f), ExposurePlans.manual(ManualCamParams(isoIndex = 1), live, limits))
    }

    @Test
    fun gateLimitsLengthAndMemory() {
        val counts = ArrayList<Int>()
        val g = CaptureGate(100) { counts += it }
        assertTrue(g.hasRoom(true, 500)) // one photo always fits
        assertEquals(1, g.framesThatFit(5, 500))
        g.beginSingle(60)
        assertFalse(g.hasRoom(false, 50))
        assertTrue(g.hasRoom(false, 40))
        assertEquals(2, g.framesThatFit(5, 20))
        g.jobQueued(60)
        g.endSingle(60)
        assertEquals(listOf(1, 2, 1), counts)
        g.jobDone(60)
        assertEquals(0L, g.pendingBytes)
        repeat(8) { g.jobQueued(0) }
        assertFalse(g.hasRoom(true, 0))
        assertTrue(g.hasRoom(false, 0))
        assertTrue(g.tryExclusive())
        assertFalse(g.tryExclusive())
        g.endExclusive()
        assertTrue(g.tryExclusive())
    }

    @Test
    fun partsMeetByTimestampInAnyOrder() {
        val done = ArrayList<String>()
        val dropped = ArrayList<String>()
        val m = FrameMatcher<String, String, String, String>({ k, meta, j, r -> done += "$k $meta $j $r" }, { dropped += it })
        m.started(1, "a", wantsJpeg = true, wantsRaw = true)
        m.raw(1, "R1")
        m.meta(1, "M1")
        assertTrue(done.isEmpty())
        m.jpeg(1, "J1")
        m.raw(2, "R2") // before its exposure is announced
        m.meta(2, "lost")
        m.started(2, "b", wantsJpeg = false, wantsRaw = true)
        m.meta(2, "M2")
        assertEquals(listOf("a M1 J1 R1", "b M2 null R2"), done)
        m.started(3, "c", wantsJpeg = true, wantsRaw = true)
        m.raw(3, "R3")
        m.forget("c")
        m.jpeg(3, "late")
        for (t in 10L..14L) m.raw(t, "early$t")
        assertEquals("R3", dropped[0])
        m.clear()
        assertEquals(6, dropped.size)
        assertEquals(2, done.size)
    }

    @Test
    fun brandsWithKnownLimits() {
        assertEquals(PhoneQuirks(), PhoneQuirks.of("vivo", "vivo"))
        assertEquals(PhoneQuirks(), PhoneQuirks.of("Google", "google"))
        val samsung = PhoneQuirks.of("samsung", "samsung")
        assertFalse(samsung.hiddenCameras)
        assertTrue(samsung.ownProcessing && samsung.mayStayBlack && samsung.maxJpegQuality < 98)
        for (b in listOf("OPPO", "OnePlus", "realme")) assertEquals(samsung.copy(busyRetries = 4, torchAsFlash = false), PhoneQuirks.of(b, b))
        assertEquals("a brand of OPPO", 4, PhoneQuirks.of("OPPO", "OnePlus").busyRetries)
    }

    @Test
    fun unlistedLensesGoThroughTheLogicalCameraWhereTheyAreLocked() {
        val cameras = listOf(
            cam("0", 24, listed = true, members = setOf("2", "3"), zoom = 0.5f..20f), cam("2", 13), cam("3", 70), cam("4", 24, listed = true)
        )
        fun routes(locked: Boolean) = LensSet.of(cameras, throughLogical = locked).back.associate { l -> l.focalMM to l.routes.map { it.camera.id } }
        assertEquals(mapOf(13 to listOf("2", "0"), 24 to listOf("4"), 70 to listOf("3", "0")), routes(false))
        assertEquals(mapOf(13 to listOf("0", "2"), 24 to listOf("4"), 70 to listOf("0", "3")), routes(true))
    }

    @Test
    fun rawIsOnlyUsedWhereTheOpenCameraIsNotZoomed() {
        // Like the Galaxy S23 FE: the telephoto is reached by zooming camera 0, whose RAW stays that of the main lens
        val cameras = listOf(cam("0", 23, listed = true, members = setOf("5", "6", "7"), zoom = 0.5f..10f), cam("5", 23), cam("6", 13), cam("7", 76))
        val locked = LensSet.of(cameras, throughLogical = true)
        val tele = locked.teles.single()
        assertEquals("0", tele.camera.id)
        assertFalse(tele.routes[0].rawMatchesView(1.0))
        assertFalse("ultra-wide through the main camera", locked.ultraWide!!.routes[0].rawMatchesView(1.0))
        assertTrue("opened by itself", tele.routes[1].rawMatchesView(1.0))
        assertFalse(tele.routes[1].rawMatchesView(1.5))
        val main = locked.wide!!.routes[0]
        assertTrue(main.rawMatchesView(1.0))
        assertFalse(main.rawMatchesView(2.0))
        assertTrue("23 and 24 mm are the same lens", LensRoute(cameras[0], 24 / 23.0).rawMatchesView(1.0))
    }

    @Test
    fun theTorchStandsInForAFlashThatDoesNotFire() {
        val always = android.hardware.camera2.CameraMetadata.CONTROL_AE_MODE_ON_ALWAYS_FLASH
        assertTrue(Controls.usesTorch(PhoneQuirks.of("samsung", "samsung"), listOf(1, always)))
        assertFalse(Controls.usesTorch(PhoneQuirks.of("vivo", "vivo"), listOf(1, always)))
        assertTrue("a phone without that way of metering", Controls.usesTorch(PhoneQuirks(), listOf(1)))
    }

    @Test
    fun hqRawTakesMoreFramesTheDarkerItIs() {
        assertEquals(listOf(3, 3, 4, 5, 6), (1..5).map(com.auri.camera.raw.RawCapturePolicy::hqFrames))
    }
}
