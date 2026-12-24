package com.auri.camera.video

import android.graphics.Bitmap
import com.auri.camera.aperture.FaceFinder
import com.auri.camera.aperture.MlKitFaceFinder
import com.auri.camera.multiframe.GrayImage
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** What the focus follows; places in the upright frame, before any crop. */
data class Subject(val box: SubjectBox, val isFace: Boolean, /** Chosen by a tap; otherwise found by itself. */ val chosen: Boolean, val isSure: Boolean)

/** Keeps the focus on the tapped subject, or on the largest face while nobody tapped. Works beside the pictures, on its newest one. */
internal class SubjectFollower(private val faces: FaceFinder = MlKitFaceFinder(), private val clock: () -> Long = { System.nanoTime() }, private val onSubject: (Subject?) -> Unit) : AutoCloseable {
    private class Job(val picture: GrayImage, val turnsCW: Int)

    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "Auri-Follow").apply { isDaemon = true } }
    private val waiting = AtomicReference<Job?>()

    // Only on the worker
    private var tracker: SubjectTracker? = null
    private var isFace = false
    private var chosen = false
    private var lastLook = 0L
    private var newest: GrayImage? = null
    private var turns = 0

    /** A small grey copy of a frame. Pictures that come while it is busy replace each other. */
    fun see(picture: GrayImage, turnsCW: Int) {
        if (waiting.getAndSet(Job(picture, turnsCW)) == null) post { waiting.getAndSet(null)?.let(::follow) }
    }

    fun tap(x: Float, y: Float) = post {
        val p = newest ?: return@post
        val face = face(p)?.takeIf { it.copy(width = it.width * 1.3f, height = it.height * 1.3f).contains(x, y) }
        // Without a face: a square as wide as a fifth of the picture
        val box = face ?: SubjectBox(x, y, 0.2f, 0.2f * p.width / p.height)
        tracker = SubjectTracker(p, box)
        isFace = face != null
        chosen = true
        onSubject(Subject(box, isFace, chosen = true, isSure = true))
    }

    fun release() = post {
        waiting.set(null)
        drop()
    }

    private fun post(block: () -> Unit) {
        if (!worker.isShutdown) worker.execute(block)
    }

    private fun drop() {
        if (tracker != null) onSubject(null)
        tracker = null
        chosen = false
    }

    private fun follow(job: Job) {
        val p = job.picture
        newest = p
        turns = job.turnsCW
        var t = tracker
        val now = clock()
        val due = now - lastLook > if (t == null) 300_000_000 else 500_000_000
        if (due && (t == null || isFace)) {
            lastLook = now
            val face = face(p)
            if (t == null) {
                if (face == null) return
                t = SubjectTracker(p, face)
                tracker = t
                isFace = true
                chosen = false
            } else if (face != null) {
                val b = t.box(p)
                val near = hypot(face.x - b.x, face.y - b.y) < max(b.width, b.height) * 1.5f
                // Somebody else's larger face must not take over from a chosen one
                if ((near || !chosen) && apart(face, b)) t.correct(p, face)
            }
        }
        t ?: return
        val box = t.next(p)
        if (t.isLost) return drop()
        onSubject(Subject(box, isFace, chosen, t.isSure))
    }

    private fun apart(a: SubjectBox, b: SubjectBox): Boolean {
        val w = min(a.x + a.width / 2, b.x + b.width / 2) - max(a.x - a.width / 2, b.x - b.width / 2)
        val h = min(a.y + a.height / 2, b.y + b.height / 2) - max(a.y - a.height / 2, b.y - b.height / 2)
        val both = if (w <= 0 || h <= 0) 0f else w * h
        return both < 0.6f * (a.width * a.height + b.width * b.height - both) || abs(a.width / b.width - 1) > 0.3f
    }

    private fun face(p: GrayImage): SubjectBox? {
        val pixels = IntArray(p.width * p.height) { val v = (p.data[it].coerceIn(0f, 1f) * 255).toInt(); -0x1000000 or v * 0x10101 }
        val bitmap = Bitmap.createBitmap(pixels, p.width, p.height, Bitmap.Config.ARGB_8888)
        val f = faces.largest(bitmap, turns, false)
        bitmap.recycle()
        return f?.let { back(SubjectBox((it.x + it.width / 2).toFloat(), (it.y + it.height / 2).toFloat(), it.width.toFloat(), it.height.toFloat()), turns) }
    }

    override fun close() {
        worker.execute { tracker = null; newest = null }
        worker.shutdown()
    }

    companion object {
        /** From a picture that was turned clockwise by [turnsCW] back to the one before. */
        fun back(b: SubjectBox, turnsCW: Int): SubjectBox = when (Math.floorMod(turnsCW, 4)) {
            1 -> SubjectBox(b.y, 1 - b.x, b.height, b.width)
            2 -> SubjectBox(1 - b.x, 1 - b.y, b.width, b.height)
            3 -> SubjectBox(1 - b.y, b.x, b.height, b.width)
            else -> b
        }
    }
}
