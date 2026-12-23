package com.auri.camera.camera

import android.content.Context
import android.os.Build
import com.auri.camera.camera.FullRes.Way

/**
 * Which way to the full resolution worked on this phone, so that it is found out once and not with every photo. Forgotten
 * after a system update, which can bring another camera driver.
 */
internal class FullResMemory(private val store: Store, private val phone: String) {
    interface Store {
        fun get(): String?
        fun put(value: String)
    }

    private val best = HashMap<String, Way>()
    /** On how many starts of the app a way failed. */
    private val failures = HashMap<Pair<String, Way>, Int>()
    private val failedNow = HashSet<Pair<String, Way>>()

    init {
        val lines = store.get()?.lines().orEmpty()
        if (lines.firstOrNull() == phone) for (line in lines.drop(1)) {
            val (camera, name, count) = line.split('|').takeIf { it.size == 3 } ?: continue
            val way = Way.entries.find { it.name == name } ?: continue
            if (count == BEST) best[camera] = way else failures[camera to way] = count.toIntOrNull() ?: 0
        }
    }

    val isEmpty get() = best.isEmpty() && failures.isEmpty()
    fun best(camera: String): Way? = best[camera]

    /** Not again in this run of the app; for good after two runs, because one failure may have had another reason. */
    fun isOut(camera: String, way: Way) = (camera to way) in failedNow || (failures[camera to way] ?: 0) >= 2

    /** What worked on this camera, then what worked on another one of this phone, then the usual order. */
    fun rank(camera: String, way: Way): Int = when (way) {
        best[camera] -> -2
        in best.values -> -1
        else -> way.ordinal
    }

    fun worked(camera: String, way: Way) {
        failures.remove(camera to way)
        if (best.put(camera, way) != way) save()
    }

    fun failed(camera: String, way: Way) {
        if (!failedNow.add(camera to way)) return
        if (best[camera] == way) best.remove(camera)
        failures.merge(camera to way, 1, Int::plus)
        save()
    }

    fun forget() {
        best.clear()
        failures.clear()
        failedNow.clear()
        save()
    }

    private fun save() = store.put(
        (listOf(phone) + best.map { "${it.key}|${it.value}|$BEST" } + failures.map { "${it.key.first}|${it.key.second}|${it.value}" }).joinToString("\n")
    )

    override fun toString() = when {
        best.isNotEmpty() -> best.entries.joinToString(" · ") { "camera ${it.key} through ${it.value}" }
        failures.isNotEmpty() -> "no way worked (${failures.keys.joinToString(" · ") { "camera ${it.first} ${it.second}" }})"
        else -> "not tried yet"
    }

    companion object {
        private const val BEST = "best"
        /** Raise it when the ways themselves change. */
        private const val RULES = 1

        fun of(context: Context): FullResMemory {
            val prefs = context.getSharedPreferences("auri_full_res", Context.MODE_PRIVATE)
            return FullResMemory(object : Store {
                override fun get() = prefs.getString("found", null)
                override fun put(value: String) = prefs.edit().putString("found", value).apply()
            }, "${Build.FINGERPRINT}, $RULES")
        }
    }
}
