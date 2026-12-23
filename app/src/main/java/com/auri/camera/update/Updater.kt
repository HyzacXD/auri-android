package com.auri.camera.update

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.FileProvider
import com.auri.camera.BuildConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

sealed interface UpdateState {
    data object Idle : UpdateState
    data class Loading(val done: Long, val total: Long) : UpdateState
    data object Checking : UpdateState

    /** [fresh]: just loaded, the installer has not been opened yet. */
    data class Ready(val versionCode: Int, val file: File, val fresh: Boolean) : UpdateState
    data class Failed(val text: String) : UpdateState
}

/**
 * Loads a new version and hands it to Android's installer, which asks the user. The file lies in a folder of its own in the
 * cache. An update ends the app, so the file goes at the next start.
 */
object Updater {
    private const val TAG = "AuriUpdate"
    private const val SPARE_BYTES = 200L * 1024 * 1024
    private const val KEEP_MILLIS = 3L * 24 * 60 * 60 * 1000

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    val state: StateFlow<UpdateState> get() = _state.asStateFlow()

    private val _leftover = MutableStateFlow(0L)

    /** Bytes of update files on the phone. */
    val leftover: StateFlow<Long> get() = _leftover.asStateFlow()

    private var job: Job? = null

    fun folder(context: Context) = File(context.cacheDir, "updates")
    private fun file(context: Context, versionCode: Int) = File(folder(context), "auri-$versionCode.apk")

    /** At the start of the app: removes what is installed, incomplete or old. */
    fun tidy(context: Context, installed: Int = BuildConfig.VERSION_CODE, now: Long = System.currentTimeMillis()) {
        for (f in folder(context).listFiles().orEmpty()) {
            val version = Regex("""auri-(\d+)\.apk""").matchEntire(f.name)?.groupValues?.get(1)?.toIntOrNull()
            if (version == null || version <= installed || now - f.lastModified() > KEEP_MILLIS) f.delete()
        }
        measure(context)
    }

    private fun measure(context: Context) {
        _leftover.value = folder(context).listFiles().orEmpty().sumOf { it.length() }
    }

    /** Stops a download and removes every update file. */
    fun clear(context: Context): Job {
        val old = job
        // A connection that hangs may take a while to notice
        old?.cancel()
        _state.value = UpdateState.Idle
        return scope.launch {
            old?.join()
            folder(context).deleteRecursively()
            measure(context)
            _state.value = UpdateState.Idle
        }.also { job = it }
    }

    /** The page for [release] opens: a file loaded earlier need not be loaded again. */
    fun look(context: Context, release: Release) {
        if (job?.isActive == true || (_state.value as? UpdateState.Ready)?.versionCode == release.versionCode) return
        job = scope.launch {
            val f = file(context, release.versionCode)
            _state.value = if (f.exists() && problem(context, f, release) == null) UpdateState.Ready(release.versionCode, f, false) else UpdateState.Idle
        }
    }

    fun load(context: Context, release: Release, apk: ReleaseApk, open: () -> InputStream = { Updates.open(apk.url) }) {
        val old = job
        _state.value = UpdateState.Loading(0, apk.size)
        job = scope.launch {
            old?.cancelAndJoin()
            val dir = folder(context)
            val part = File(dir, "auri.part")
            try {
                dir.deleteRecursively()
                if (!dir.mkdirs()) throw IOException("no folder")
                if (dir.usableSpace < apk.size + SPARE_BYTES) {
                    _state.value = UpdateState.Failed("Not enough free storage")
                    return@launch
                }
                _state.value = UpdateState.Loading(0, apk.size)
                val sum = copy(open, part, apk.size) { _state.value = UpdateState.Loading(it, apk.size) }
                _state.value = UpdateState.Checking
                val target = file(context, release.versionCode)
                if (apk.sha256 != null && !apk.sha256.equals(sum, ignoreCase = true)) throw IOException("other checksum")
                val problem = problem(context, part, release)
                if (problem != null) {
                    Log.w(TAG, "refused: $problem")
                    _state.value = UpdateState.Failed("This file is not a genuine Auri update")
                    return@launch
                }
                if (!part.renameTo(target)) throw IOException("could not rename")
                coroutineContext.ensureActive()
                _state.value = UpdateState.Ready(release.versionCode, target, true)
            } catch (e: IOException) {
                coroutineContext.ensureActive()
                Log.i(TAG, "download failed: $e")
                _state.value = UpdateState.Failed("The download did not finish")
            } finally {
                part.delete()
                measure(context)
            }
        }
    }

    /** Copies exactly [size] bytes and returns their SHA-256. */
    private suspend fun copy(open: () -> InputStream, to: File, size: Long, progress: (Long) -> Unit): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var shown = 0L
        open().use { input ->
            to.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    done += n
                    if (done > size) throw IOException("longer than announced")
                    out.write(buffer, 0, n)
                    digest.update(buffer, 0, n)
                    if (done - shown > size / 200) {
                        shown = done
                        progress(done)
                    }
                }
            }
        }
        if (done != size) throw IOException("$done of $size bytes")
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    /** Android refuses files signed by others, too; found out here, the message is clearer. */
    private fun problem(context: Context, file: File, release: Release): String? {
        val pm = context.packageManager
        val theirs = pm.getPackageArchiveInfo(file.path, PackageManager.GET_SIGNING_CERTIFICATES) ?: return "not an app"
        if (theirs.packageName != context.packageName) return "another app"
        if (theirs.longVersionCode != release.versionCode.toLong()) return "version ${theirs.longVersionCode}"
        // Some systems do not read the signature of a file
        val signed = signers(theirs) ?: return null
        val ours = signers(pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES))
        return if (signed == ours) null else "another signature"
    }

    private fun signers(p: PackageInfo) = p.signingInfo?.apkContentsSigners?.map { it.toCharsString() }?.toSet()?.takeIf { it.isNotEmpty() }

    /** Opens Android's installer. */
    fun install(context: Context, ready: UpdateState.Ready) {
        _state.compareAndSet(ready, ready.copy(fresh = false))
        try {
            context.startActivity(installer(context, ready.file))
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no installer", e)
            _state.value = UpdateState.Failed("Android's installer did not open")
        }
    }

    internal fun installer(context: Context, file: File): Intent =
        Intent(Intent.ACTION_VIEW)
            .setDataAndType(FileProvider.getUriForFile(context, "${context.packageName}.updates", file), "application/vnd.android.package-archive")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)

    /** What the release page says; null without an answer. */
    suspend fun details(release: Release): ReleaseDetails? = withContext(Dispatchers.IO) {
        try {
            Updates.details(release)
        } catch (e: IOException) {
            Log.i(TAG, "no release notes: $e")
            null
        }
    }
}
