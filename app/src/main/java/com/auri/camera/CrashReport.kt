package com.auri.camera

import android.app.ActivityManager
import android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
import android.app.ApplicationExitInfo
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Remembers why the app closed unexpectedly, so that the next start can offer to report it. Everything stays on the phone
 * until the user shares it: nothing here goes online by itself.
 */
object CrashReport {
    private const val TAG = "AuriCrash"
    private const val ISSUES = "https://github.com/HyzacXD/auri-android/issues/new"
    private const val MAX_TRACE = 12_000
    /** Longer addresses are refused by GitHub. Encoded, a text grows. */
    private const val MAX_LINK = 6_000

    private fun folder(context: Context) = File(context.noBackupFilesDir, "crash")
    private fun trace(context: Context) = File(folder(context), "last.txt")
    private fun seen(context: Context) = File(folder(context), "seen")

    /** Writes the error down, then lets Android close the app as always. */
    fun install(context: Context) {
        val before = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                write(context, thread.name, error)
            } catch (_: Throwable) {
                // Out of memory or storage: the app must still close the normal way
            }
            before?.uncaughtException(thread, error)
        }
    }

    internal fun write(context: Context, thread: String, error: Throwable) {
        folder(context).mkdirs()
        trace(context).writeText("${time(System.currentTimeMillis())} · Auri ${BuildConfig.VERSION_NAME} · $thread\n${Log.getStackTraceString(error).ifEmpty { error.toString() }.take(MAX_TRACE)}")
    }

    /** What closed the app since [clear] was last called, or `null`. Not for the main thread. */
    fun pending(context: Context): String? = try {
        trace(context).takeIf { it.exists() }?.readText() ?: if (Build.VERSION.SDK_INT >= 30) fromSystem(context) else null
    } catch (e: Exception) {
        Log.w(TAG, "could not read the last crash", e)
        null
    }

    /** The user has seen it, whatever they chose. */
    fun clear(context: Context) {
        folder(context).mkdirs()
        trace(context).delete()
        seen(context).writeText(System.currentTimeMillis().toString())
    }

    /** Crashes in native code, freezes and lack of memory never reach the handler, but Android remembers them. */
    @RequiresApi(30)
    private fun fromSystem(context: Context): String? {
        val since = seen(context).takeIf { it.exists() }?.readText()?.toLongOrNull() ?: 0
        val end = context.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(context.packageName, 0, 10)
            .filter { it.processName == context.packageName && it.timestamp > since }.maxByOrNull { it.timestamp } ?: return null
        val what = when (end.reason) {
            ApplicationExitInfo.REASON_CRASH_NATIVE -> "Crash in native code"
            ApplicationExitInfo.REASON_ANR -> "Stopped responding"
            // In the background this is normal
            ApplicationExitInfo.REASON_LOW_MEMORY -> if (end.importance <= IMPORTANCE_FOREGROUND) "The phone ran out of memory" else return null
            else -> return null
        }
        val main = if (end.reason == ApplicationExitInfo.REASON_ANR) {
            end.traceInputStream?.bufferedReader()?.useLines { lines ->
                lines.dropWhile { !it.startsWith("\"main\"") }.takeWhile { it.isNotBlank() }.joinToString("\n").take(MAX_TRACE)
            }
        } else null
        return listOfNotNull(
            "${time(end.timestamp)} · $what", "${end.description ?: "no details"} · status ${end.status} · ${end.pss / 1024} MB", main
        ).joinToString("\n")
    }

    private fun time(millis: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(millis))

    fun share(context: Context, report: String) {
        val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_SUBJECT, "Auri report").putExtra(Intent.EXTRA_TEXT, report)
        context.startActivity(Intent.createChooser(send, null).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    /** A new GitHub issue with the report filled in; the user still has to send it there. */
    internal fun issueLink(report: String): String {
        val first = report.lineSequence().drop(1).firstOrNull { it.isNotBlank() }.orEmpty().take(90)
        fun link(text: String) = "$ISSUES?title=${Uri.encode("Report: $first")}&body=${Uri.encode("What were you doing?\n\n\n```\n$text\n```")}"
        var text = report
        while (link(text).length > MAX_LINK && text.isNotEmpty()) text = text.dropLast(maxOf(1, (link(text).length - MAX_LINK) / 3))
        return link(text)
    }

    fun openIssue(context: Context, report: String) = try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(issueLink(report))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        share(context, report)
    }
}
