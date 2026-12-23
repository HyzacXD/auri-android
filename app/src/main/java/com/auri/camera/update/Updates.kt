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
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL

/** A version on GitHub. */
@Serializable
data class Release(val versionCode: Int, val versionName: String, val url: String)

/** `update.json` in the repository, written by `scripts/update_json.py` after every release. */
@Serializable
private data class UpdateFile(val release: Release? = null, val dev: Release? = null)

/** Which versions the user wants to hear about. */
enum class UpdateChannel(val label: String) {
    /** Finished versions only: 1.0.0, 1.1, 2.0.3. */
    MAIN("Main"),

    /** Alphas, betas and other tries as well. */
    DEV("Dev (betas and alphas)")
}

sealed interface UpdateAnswer {
    data class Newer(val release: Release) : UpdateAnswer
    data object UpToDate : UpdateAnswer
    data object NoConnection : UpdateAnswer
}

/** The only thing in the app that goes online: reads public files on GitHub and sends nothing. */
object Updates {
    private const val TAG = "AuriUpdate"
    private const val FILE = "https://raw.githubusercontent.com/HyzacXD/auri-android/main/update.json"
    private const val API = "https://api.github.com/repos/HyzacXD/auri-android/releases/tags/"
    internal const val PAGES = "https://github.com/HyzacXD/auri-android/releases/"
    private const val MAX_BYTES = 256 * 1024
    private val json = Json { ignoreUnknownKeys = true }

    private val finished = Regex("""\d+(\.\d+)*""")

    /** What [text] offers on [channel] beyond the installed version. */
    fun newer(text: String, versionCode: Int, channel: UpdateChannel): Release? {
        val file = try {
            json.decodeFromString<UpdateFile>(text)
        } catch (_: IllegalArgumentException) {
            return null
        }
        return listOfNotNull(file.release, file.dev)
            .filter { channel == UpdateChannel.DEV || finished.matches(it.versionName) }
            .filter { it.versionCode > versionCode && it.url.startsWith(PAGES) }.maxByOrNull { it.versionCode }
    }

    suspend fun check(channel: UpdateChannel): UpdateAnswer = withContext(Dispatchers.IO) {
        try {
            newer(read(), BuildConfig.VERSION_CODE, channel)?.let(UpdateAnswer::Newer) ?: UpdateAnswer.UpToDate
        } catch (e: IOException) {
            Log.i(TAG, "no answer: $e")
            UpdateAnswer.NoConnection
        }
    }

    private fun read(): String = text(FILE)

    /** The release notes and the file of [release]. */
    @Throws(IOException::class)
    fun details(release: Release): ReleaseDetails? {
        val tag = release.url.removePrefix(PAGES + "tag/")
        if (!Regex("""[\w.-]+""").matches(tag)) return null
        return ReleaseDetails.parse(text(API + tag), BuildConfig.SNAPDRAGON)
    }

    private fun text(address: String): String = open(address).use { stream ->
        val buffer = ByteArray(MAX_BYTES)
        var n = 0
        while (n < buffer.size) {
            val got = stream.read(buffer, n, buffer.size - n)
            if (got < 0) break
            n += got
        }
        buffer.decodeToString(0, n)
    }

    /** GitHub keeps its files on another of its addresses. */
    internal fun allowed(url: URL) =
        url.protocol == "https" && (url.host == "github.com" || url.host == "api.github.com" || url.host.endsWith(".githubusercontent.com"))

    @Throws(IOException::class)
    fun open(address: String): InputStream {
        var url = URL(address)
        repeat(4) {
            if (!allowed(url)) throw IOException("not GitHub: ${url.host}")
            val c = url.openConnection() as HttpURLConnection
            c.connectTimeout = 8_000
            c.readTimeout = 15_000
            c.instanceFollowRedirects = false
            // The default names the phone's model and system version
            c.setRequestProperty("User-Agent", "Auri")
            // Otherwise the length may be that of a packed answer
            c.setRequestProperty("Accept-Encoding", "identity")
            val next = try {
                when (val status = c.responseCode) {
                    HttpURLConnection.HTTP_OK -> return Closing(c)
                    301, 302, 303, 307, 308 -> URL(url, c.getHeaderField("Location") ?: throw IOException("no address"))
                    else -> throw IOException("status $status")
                }
            } catch (e: IOException) {
                c.disconnect()
                throw e
            }
            c.disconnect()
            url = next
        }
        throw IOException("too many redirects")
    }

    private class Closing(private val c: HttpURLConnection) : FilterInputStream(c.inputStream) {
        // Closing alone would first read the rest of a cancelled download
        override fun close() {
            c.disconnect()
            super.close()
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
