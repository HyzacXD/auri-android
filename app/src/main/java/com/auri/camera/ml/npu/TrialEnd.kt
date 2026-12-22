package com.auri.camera.ml.npu

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Why the process of [NpuTrialService] died, as the system recorded it: a driver's crash leaves no other trace. */
internal object TrialEnd {
    private const val SHOWN = 6

    /** `null` when nothing is known, or it ended the way it should. */
    fun describe(context: Context): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        return runCatching {
            context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 0)
                .filter { it.processName.endsWith(":npu") }.maxByOrNull { it.timestamp }?.let(::describe)
        }.getOrNull()
    }

    private fun describe(e: ApplicationExitInfo): String {
        val reason = when (e.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "crash in native code"
            ApplicationExitInfo.REASON_CRASH -> "crash"
            ApplicationExitInfo.REASON_LOW_MEMORY -> "out of memory"
            ApplicationExitInfo.REASON_ANR -> "not responding"
            ApplicationExitInfo.REASON_SIGNALED -> "signal"
            ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "used too much"
            ApplicationExitInfo.REASON_USER_REQUESTED -> "closed by the user"
            ApplicationExitInfo.REASON_EXIT_SELF -> "ended itself"
            else -> "reason ${e.reason}"
        }
        val time = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(e.timestamp))
        val text = "$reason ${e.status} at $time, ${e.rss / 1024} MB" + e.description?.let { ", $it" }.orEmpty()
        val trace = if (e.reason != ApplicationExitInfo.REASON_CRASH_NATIVE) emptyList() else
            runCatching { e.traceInputStream?.use { highlights(it.readBytes()) } }.getOrNull().orEmpty()
        return text + trace.joinToString("") { "\n    $it" }
    }

    /** The readable words of a crash record (a protocol buffer): what the library complained about and which functions ran. */
    internal fun highlights(record: ByteArray): List<String> {
        val words = ArrayList<String>()
        val word = StringBuilder()
        for (b in record) {
            val c = b.toInt().toChar()
            if (c in ' '..'~') word.append(c) else {
                if (word.length > 5) words += word.toString()
                word.setLength(0)
            }
        }
        if (word.length > 5) words += word.toString()
        val complaint = Regex("abort|check failed|assert|fatal|sig[a-z]{3,4}\\b|null pointer", RegexOption.IGNORE_CASE)
        val library = Regex("(LiteRt|[Nn]euron|mtk|apusys|mdla|Qnn|onnxruntime).*\\.so")
        val complaints = words.filter { complaint.containsMatchIn(it) && !it.endsWith(".so") }.distinct().take(SHOWN / 2)
        val libraries = words.mapNotNull { library.find(it)?.value?.substringAfterLast('/') }.distinct().take(SHOWN - complaints.size)
        return (complaints + libraries).map { it.take(160) }
    }
}
