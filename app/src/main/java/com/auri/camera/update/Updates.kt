package com.auri.camera.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import com.auri.camera.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** A version on GitHub. */
@Serializable
data class Release(val versionCode: Int, val versionName: String, val url: String)

/** `update.json` in the repository, written by `scripts/update_json.py` after every release. */
@Serializable
private data class UpdateFile(val release: Release? = null, val alpha: Release? = null)

sealed interface UpdateAnswer {
    data class Newer(val release: Release) : UpdateAnswer
    data object UpToDate : UpdateAnswer
    data object NoConnection : UpdateAnswer
}

/** The only thing in the app that goes online: reads one public file and sends nothing. */
object Updates {
    private const val TAG = "AuriUpdate"
    private const val FILE = "https://raw.githubusercontent.com/HyzacXD/auri-android/main/update.json"
    private const val PAGES = "https://github.com/HyzacXD/auri-android/releases/"
    private const val MAX_BYTES = 64 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    /** What [text] offers beyond the installed version. Alphas are only for those who already run one. */
    fun newer(text: String, versionCode: Int, versionName: String): Release? {
        val file = try {
            json.decodeFromString<UpdateFile>(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return listOfNotNull(file.release, file.alpha.takeIf { "alpha" in versionName })
            .filter { it.versionCode > versionCode && it.url.startsWith(PAGES) }.maxByOrNull { it.versionCode }
    }

    suspend fun check(): UpdateAnswer = withContext(Dispatchers.IO) {
        try {
            newer(read(), BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME)?.let(UpdateAnswer::Newer) ?: UpdateAnswer.UpToDate
        } catch (e: IOException) {
            Log.i(TAG, "no answer: $e")
            UpdateAnswer.NoConnection
        }
    }

    private fun read(): String {
        val c = URL(FILE).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 8_000
            c.readTimeout = 8_000
            c.instanceFollowRedirects = false
            // The default names the phone's model and system version
            c.setRequestProperty("User-Agent", "Auri")
            if (c.responseCode != HttpURLConnection.HTTP_OK) throw IOException("status ${c.responseCode}")
            val bytes = c.inputStream.use { stream ->
                val buffer = ByteArray(MAX_BYTES)
                var n = 0
                while (n < buffer.size) {
                    val got = stream.read(buffer, n, buffer.size - n)
                    if (got < 0) break
                    n += got
                }
                buffer.copyOf(n)
            }
            return bytes.decodeToString()
        } finally {
            c.disconnect()
        }
    }
}

/** The download page in the browser. */
fun openRelease(context: Context, release: Release) {
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(release.url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        Log.i("AuriUpdate", "no browser")
    }
}
