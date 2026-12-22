package com.auri.camera.ui

import android.accessibilityservice.AccessibilityServiceInfo
import android.graphics.Rect
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry

/**
 * Uses the screen as a person does: finds things by what the screen reader says and touches them. Compose's own test rule waits
 * until nothing moves, which never happens over a running viewfinder.
 */
class Hand {
    private val ui = InstrumentationRegistry.getInstrumentation().uiAutomation.apply {
        serviceInfo = serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS }
    }

    /** The tool remembers old texts of things that changed in place. */
    private fun root(): AccessibilityNodeInfo? {
        if (android.os.Build.VERSION.SDK_INT >= 34) ui.clearCache()
        return ui.rootInActiveWindow
    }

    private fun find(label: String, part: Boolean): Rect? {
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        queue += root() ?: return null
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (n.isVisibleToUser && listOf(n.text, n.contentDescription).any { it != null && if (part) label in it else it.toString() == label })
                return Rect().also(n::getBoundsInScreen)
            for (i in 0 until n.childCount) n.getChild(i)?.let(queue::add)
        }
        return null
    }

    /** Everything a screen reader finds, for failure messages. */
    fun everything(): String {
        val start = SystemClock.uptimeMillis()
        val out = ArrayList<String>()
        val queue = ArrayDeque<AccessibilityNodeInfo>()
        root()?.let(queue::add)
        var n = 0
        while (queue.isNotEmpty()) {
            val node = queue.removeFirst()
            n++
            listOfNotNull(node.text, node.contentDescription).forEach { out += if (node.isVisibleToUser) "$it" else "($it)" }
            for (i in 0 until node.childCount) node.getChild(i)?.let(queue::add)
        }
        return "$n nodes in ${SystemClock.uptimeMillis() - start} ms, windows ${ui.windows.map { it.title }}: $out"
    }

    fun sees(label: String, part: Boolean = false) = find(label, part) != null

    /** Where it is, once it is there and no longer moves. */
    fun bounds(label: String, part: Boolean = false, ms: Long = 10_000): Rect {
        val end = SystemClock.uptimeMillis() + ms
        var last: Rect? = null
        while (SystemClock.uptimeMillis() < end) {
            val now = find(label, part)
            if (now != null && now == last) return now
            last = now
            Thread.sleep(60)
        }
        throw AssertionError("nothing called \"$label\" on the screen")
    }

    fun tap(label: String, part: Boolean = false, x: Float = 0.5f, y: Float = 0.5f) = at(bounds(label, part), x, y).let { (px, py) -> tap(px, py) }
    fun at(r: Rect, x: Float, y: Float) = r.left + r.width() * x to r.top + r.height() * y

    fun tap(x: Float, y: Float) {
        down(x, y)
        Thread.sleep(40)
        up()
    }

    private var downTime = 0L
    private var last = listOf(0f to 0f)

    fun down(x: Float, y: Float) {
        downTime = SystemClock.uptimeMillis()
        send(MotionEvent.ACTION_DOWN, listOf(x to y))
    }

    fun move(x: Float, y: Float) = send(MotionEvent.ACTION_MOVE, listOf(x to y))

    /** In small steps, as a finger. */
    fun drag(dx: Float, dy: Float, steps: Int = 12) {
        val (x, y) = last[0]
        for (i in 1..steps) {
            Thread.sleep(16)
            move(x + dx * i / steps, y + dy * i / steps)
        }
    }

    fun up() = send(MotionEvent.ACTION_UP, last.take(1))

    fun pinch(x: Float, y: Float, from: Float, to: Float) {
        fun pair(d: Float) = listOf(x - d to y, x + d to y)
        down(x - from, y)
        send(MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pair(from))
        for (i in 1..15) {
            Thread.sleep(16)
            send(MotionEvent.ACTION_MOVE, pair(from + (to - from) * i / 15))
        }
        send(MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT), pair(to))
        up()
    }

    private fun send(action: Int, points: List<Pair<Float, Float>>) {
        last = points
        val ids = Array(points.size) { MotionEvent.PointerProperties().apply { id = it; toolType = MotionEvent.TOOL_TYPE_FINGER } }
        val at = Array(points.size) { i -> MotionEvent.PointerCoords().apply { x = points[i].first; y = points[i].second; pressure = 1f; size = 1f } }
        val e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, points.size, ids, at, 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
        ui.injectInputEvent(e, true)
        e.recycle()
    }
}
