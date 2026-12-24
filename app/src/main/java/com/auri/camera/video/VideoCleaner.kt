package com.auri.camera.video

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.PowerManager
import android.os.StatFs
import android.provider.MediaStore
import android.util.Log
import com.auri.camera.gpu.GpuContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.IOException

/** A recording that waits for its noise reduction. */
@Serializable
internal data class CleaningJob(
    val uri: String, val strength: VideoDenoise, val codec: VideoCodec, val curve: VideoCurve, val fps: Int, val tenBit: Boolean, val quality: Double,
    /** How often it was begun; a video that brings the app down must not do so for ever. */
    val attempts: Int = 0
) {
    val plan get() = VideoPlan(null, fps, curve, null, codec, tenBit, maker = false, optical = false, margin = 0.0)
}

data class Cleaning(val progress: Float, val waiting: Int)
class Cleaned(val uri: Uri?, val note: String)

/**
 * Reduces the noise of recordings after they were made, one at a time and only while nothing is recorded. The list survives the
 * end of the app. A recording is replaced only by a finished copy that was compared with it.
 */
class VideoCleaner internal constructor(
    private val app: Context, private val scope: CoroutineScope,
    /** Photos are being taken or developed. */
    private val isBusy: () -> Boolean, /** Somebody looks through the camera. */ private val isWatched: () -> Boolean
) {
    private val prefs = app.getSharedPreferences("video_cleaning", Context.MODE_PRIVATE)
    private val jobs = ArrayList(load())
    private var worker: Job? = null
    private var recording = false
    private val _state = MutableStateFlow<Cleaning?>(null)
    /** `null`: nothing to do. */
    val state: StateFlow<Cleaning?> = _state.asStateFlow()
    private val _results = MutableSharedFlow<Cleaned>(extraBufferCapacity = 4, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val results: SharedFlow<Cleaned> = _results.asSharedFlow()

    internal fun add(job: CleaningJob) = synchronized(jobs) {
        jobs += job
        store()
        begin()
    }

    /** What an earlier start of the app left undone. */
    fun resume() = synchronized(jobs) { begin() }

    /** A recording gets the memory and the codecs for itself; the work on an older one begins anew afterwards. */
    suspend fun makeRoom() {
        val old = synchronized(jobs) {
            recording = true
            worker.also { worker = null }
        }
        old?.cancelAndJoin()
    }

    fun recordingEnded() = synchronized(jobs) {
        recording = false
        begin()
    }

    /** The current one stays as it was recorded. */
    fun skip() {
        scope.launch {
            val old = synchronized(jobs) { worker.also { worker = null } } ?: return@launch
            old.cancelAndJoin()
            synchronized(jobs) {
                jobs.removeFirstOrNull()
                store()
                begin()
            }
            _results.tryEmit(Cleaned(null, "The video stays as recorded"))
        }
    }

    private fun begin() {
        if (recording || jobs.isEmpty() || worker?.isActive == true) {
            if (jobs.isEmpty()) _state.value = null else _state.value = Cleaning(_state.value?.progress ?: 0f, jobs.size)
            return
        }
        _state.value = Cleaning(0f, jobs.size)
        CleaningService.start(app)
        worker = scope.launch(Dispatchers.Default) {
            val own = coroutineContext[Job]
            try {
                while (true) {
                    // Whoever adds one from now on has to begin anew
                    val job = synchronized(jobs) { jobs.firstOrNull().also { if (it == null && worker === own) worker = null } } ?: break
                    val result = clean(job)
                    synchronized(jobs) {
                        jobs.removeAll { it.uri == job.uri }
                        store()
                    }
                    result?.let(_results::tryEmit)
                }
            } finally {
                synchronized(jobs) {
                    if (worker == null || worker === own) {
                        _state.value = if (jobs.isEmpty()) null else Cleaning(0f, jobs.size)
                        CleaningService.stop()
                    }
                }
            }
        }
    }

    /** `null`: the recording is gone. */
    private suspend fun clean(job: CleaningJob): Cleaned? {
        val uri = Uri.parse(job.uri)
        val (_, size) = entry(uri) ?: return null
        if (job.attempts >= ATTEMPTS) return kept("it did not work")
        if (free() < size * 3 / 2 + 300_000_000L) return kept("not enough storage")
        count(job, job.attempts + 1)
        while (isBusy()) delay(300)
        val power = app.getSystemService(PowerManager::class.java)
        val memory = android.app.ActivityManager.MemoryInfo().also { app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(it) }.totalMem
        val ahead = if (job.strength == VideoDenoise.LIGHT) 1 else if (memory > 7_000_000_000L) 3 else 1
        val gpu = GpuContext("cleaning", lowPriority = true)
        val made = try {
            CleaningPass(app, gpu, uri, job.strength, job.plan, job.quality, ahead, pace = { ms ->
                while (isBusy()) delay(300)
                // Half of the time for the viewfinder, and air for a hot phone
                if (power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) delay(ms * 3 + 100) else if (isWatched()) delay(ms)
            }) { p -> _state.value = Cleaning(p, synchronized(jobs) { jobs.size }) }.run()
        } catch (e: CancellationException) {
            // Room for a recording was asked for, which says nothing against this one
            count(job, job.attempts)
            throw e
        } catch (e: IOException) {
            Log.w(TAG, "noise reduction of $uri", e)
            return kept("it did not work")
        } catch (e: RuntimeException) {
            Log.w(TAG, "noise reduction of $uri", e)
            return kept("it did not work")
        } finally {
            withContext(NonCancellable + Dispatchers.IO) { gpu.close() }
        }
        return withContext(NonCancellable) { replace(uri, made) }
    }

    private fun kept(why: String) = Cleaned(null, "Noise reduction left out: $why. The video stays as recorded")

    /** At every moment at least one of the two files is there and visible. */
    private fun replace(old: Uri, new: Uri): Cleaned? {
        val resolver = app.contentResolver
        // Deleted by its owner in the meantime: then the clean one is not wanted either
        val (name, _) = entry(old) ?: run {
            resolver.delete(new, null, null)
            return null
        }
        try {
            if (resolver.delete(old, null, null) != 1) return Cleaned(new, "Noise reduced · The original could not be removed, both are kept")
            resolver.update(new, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }, null, null)
        } catch (e: RuntimeException) {
            Log.w(TAG, "clean copy keeps its own name", e)
        }
        return Cleaned(new, "Noise reduction finished · Tap to play")
    }

    /** Name and size, or `null` when it no longer exists. */
    private fun entry(uri: Uri): Pair<String, Long>? = try {
        app.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst()) (it.getString(0) ?: return@use null) to it.getLong(1) else null
        }
    } catch (e: RuntimeException) {
        null
    }

    private fun free(): Long = try {
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    } catch (e: IllegalArgumentException) {
        Long.MAX_VALUE
    }

    private fun count(job: CleaningJob, attempts: Int) = synchronized(jobs) {
        val i = jobs.indexOfFirst { it.uri == job.uri }
        if (i >= 0) jobs[i] = job.copy(attempts = attempts)
        store()
    }

    private fun store() = prefs.edit().putString(KEY, json.encodeToString(jobs.toList())).commit()

    private fun load(): List<CleaningJob> = try {
        prefs.getString(KEY, null)?.let { json.decodeFromString<List<CleaningJob>>(it) }.orEmpty()
    } catch (_: IllegalArgumentException) {
        emptyList()
    }

    companion object {
        private const val TAG = "AuriVideo"
        private const val KEY = "jobs"
        private const val ATTEMPTS = 2
        /** Recordings that will be cleaned are compressed less, so that the noise is still noise and not blocks. */
        const val RECORD_QUALITY = 1.6
        private val json = Json { ignoreUnknownKeys = true }
    }
}
