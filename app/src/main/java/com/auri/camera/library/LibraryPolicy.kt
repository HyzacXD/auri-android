package com.auri.camera.library

import kotlin.math.max

/** Rules of the Auri Library (`AuriLibraryPolicy.swift`). */
object LibraryPolicy {
    class Item(val id: String, val bytes: Long, val createdAt: Long, val isFavorite: Boolean)

    fun capBytes(gigabytes: Double): Long = max(0L, (gigabytes * 1_000_000_000).toLong())

    /**
     * Photos to delete once the library exceeds the cap: oldest first until 90 % of it, never a favorite and never the
     * newest photo. A cap of 0 means unlimited.
     */
    fun idsToPrune(items: List<Item>, capBytes: Long): List<String> {
        var total = items.sumOf { it.bytes }
        if (capBytes <= 0 || total <= capBytes) return emptyList()
        val target = (capBytes * 0.90).toLong()
        val out = ArrayList<String>()
        for (item in items.sortedBy { it.createdAt }.dropLast(1)) {
            if (item.isFavorite) continue
            if (total <= target) break
            out.add(item.id)
            total -= item.bytes
        }
        return out
    }

    /** Size of the centred crop for a body; [ratio] is long side over short side. */
    private fun crop(w: Double, h: Double, ratio: Double): Pair<Double, Double> {
        val target = if (h > w) 1 / ratio else ratio
        return if (w / target <= h) w to w / target else h * target to h
    }

    /** Moves a focus point (0..1 inside one crop) to the same subject in another crop; `null` when it was cropped away. */
    fun remapFocus(x: Double, y: Double, width: Double, height: Double, from: Double, to: Double): Pair<Double, Double>? {
        if (width <= 0 || height <= 0 || from <= 0 || to <= 0) return null
        val a = crop(width, height, from)
        val b = crop(width, height, to)
        val nx = 0.5 + (x - 0.5) * a.first / b.first
        val ny = 0.5 + (y - 0.5) * a.second / b.second
        return if (nx in 0.0..1.0 && ny in 0.0..1.0) nx to ny else null
    }

    /** Index of the crop that keeps most of a picture. */
    fun closestRatio(width: Double, height: Double, among: List<Double>): Int =
        among.indices.maxByOrNull { i -> crop(width, height, among[i]).let { it.first * it.second } } ?: 0
}
