package com.auri.camera.video

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.opengl.GLES31
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import com.auri.camera.gpu.CameraTexture
import com.auri.camera.gpu.Fmt
import com.auri.camera.gpu.Gpu
import com.auri.camera.gpu.GpuContext
import com.auri.camera.gpu.GpuImage
import com.auri.camera.gpu.TexturePool
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Reads a finished recording, reduces its noise with the frames before and after each one, and writes a second file with the
 * same times and the untouched sound. Not in a hurry: [pace] is called after every frame with the milliseconds it took.
 */
internal class CleaningPass(
    private val app: Context, private val gpu: GpuContext, private val source: Uri, private val strength: VideoDenoise, private val plan: VideoPlan,
    private val quality: Double, /** Later frames that are used too. */ private val ahead: Int,
    private val pace: suspend (ms: Long) -> Unit, private val onProgress: (Float) -> Unit
) {
    private class Held(val image: GpuImage, val us: Long)

    /** The clean file, already shown to other apps. Throws when it could not be made or does not fit the original, which is never touched. */
    suspend fun run(): Uri {
        val pictures = open()
        val sounds = open()
        var file: MovieFile? = null
        var done = false
        try {
            val at = track(pictures, "video/") ?: throw IOException("No picture in the video")
            val format = pictures.getTrackFormat(at)
            pictures.selectTrack(at)
            val sound = track(sounds, "audio/")
            sound?.let(sounds::selectTrack)
            val rotation = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
            // The player turns the clean file as it did the first; turned frames would have the wrong size for the encoder
            format.setInteger(MediaFormat.KEY_ROTATION, 0)
            val out = MovieFile(app, if (sound == null) 1 else 2, rotation, "AURI_clean").also { file = it }
            val copy = sound?.let { SoundCopy(sounds, out, it) }
            val counts = work(pictures, format, out, copy)
            copy?.until(Long.MAX_VALUE)
            Log.i(TAG, "cleaned ${counts.first} frames, wrote ${out.pictures}")
            done = out.close(keep = counts.first > 0 && counts.first == counts.second && out.pictures == counts.first) { looksLike(source, it) }
            if (!done) throw IOException("The clean copy did not pass its check")
            return out.uri
        } finally {
            if (!done) file?.close(keep = false)
            pictures.release()
            sounds.release()
        }
    }

    private fun open() = MediaExtractor().apply { setDataSource(app, source, null) }

    private fun track(e: MediaExtractor, kind: String) = (0 until e.trackCount).firstOrNull { e.getTrackFormat(it).getString(MediaFormat.KEY_MIME)!!.startsWith(kind) }

    /** Frames cleaned and frames in the original. */
    private suspend fun work(from: MediaExtractor, format: MediaFormat, file: MovieFile, sound: SoundCopy?): Pair<Int, Int> {
        val w = format.getInteger(MediaFormat.KEY_WIDTH)
        val h = format.getInteger(MediaFormat.KEY_HEIGHT)
        val length = if (format.containsKey(MediaFormat.KEY_DURATION)) format.getLong(MediaFormat.KEY_DURATION).coerceAtLeast(1) else 1
        val shape = FrameShape(w, h, w.toDouble())
        val arrivals = Semaphore(0)
        val listener = HandlerThread("auri-clean").apply { start() }
        val texture = CameraTexture(gpu, exact = true)
        texture.setDefaultBufferSize(w, h)
        texture.setOnFrameAvailableListener({ arrivals.release() }, Handler(listener.looper))
        val target = Surface(texture.surfaceTexture)
        var decoder: MediaCodec? = null
        var encoder: VideoEncoder? = null
        var sink: EncoderSurface? = null
        val before = VideoDenoiser()
        val after = VideoDenoiser()
        val window = ArrayDeque<Held>()
        var cleaned = 0
        var fed = 0
        try {
            val name = MediaCodecList(MediaCodecList.REGULAR_CODECS).findDecoderForFormat(format)
            decoder = (if (name != null) MediaCodec.createByCodecName(name) else MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)).apply {
                configure(format, target, null, 0)
                start()
            }
            encoder = VideoEncoder(plan, w, h, file, quality).apply { start() }
            val input = encoder.surface
            gpu.submit {
                gpu.pool.budgetBytes = maxOf(TexturePool.PREVIEW_BUDGET_BYTES, w * h * 8L * (ahead + 5))
                sink = EncoderSurface(gpu, input, plan.tenBit)
            }

            suspend fun next() {
                val first = window.first()
                val from0 = System.nanoTime()
                gpu.submit {
                    clean(this, before, after, window).use { c ->
                        uploadFloats(3, Bands.COUNT, Bands.texels(Bands.plain(0.0, w, h)), Fmt.RGBA32F).use { b ->
                            sink!!.draw(c, b, shape, EncoderSurface.toUpright(0, false), first.us * 1_000)
                        }
                    }
                    // The next one only when this is done: otherwise the queue of the GPU fills up and the viewfinder waits behind it
                    GLES31.glFinish()
                    window.removeFirst().image.close()
                }
                encoder.failure?.let { throw IOException("The encoder stopped", it) }
                cleaned++
                sound?.until(first.us)
                onProgress((first.us.toFloat() / length).coerceIn(0f, 1f))
                pace((System.nanoTime() - from0) / 1_000_000)
            }

            val info = MediaCodec.BufferInfo()
            var allFed = false
            var ended = false
            var quiet = System.nanoTime()
            while (!ended) {
                currentCoroutineContext().ensureActive()
                if (!allFed) {
                    val i = decoder.dequeueInputBuffer(0)
                    if (i >= 0) {
                        val size = from.readSampleData(decoder.getInputBuffer(i)!!, 0)
                        if (size < 0) {
                            decoder.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            allFed = true
                        } else {
                            decoder.queueInputBuffer(i, 0, size, from.sampleTime, 0)
                            fed++
                            from.advance()
                        }
                    }
                }
                val i = decoder.dequeueOutputBuffer(info, 10_000)
                if (i < 0) {
                    if (System.nanoTime() - quiet > STUCK_NS) throw IOException("The decoder stopped")
                    continue
                }
                ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                val us = info.presentationTimeUs
                val shows = info.size > 0
                decoder.releaseOutputBuffer(i, shows)
                if (shows) {
                    if (!arrivals.tryAcquire(5, TimeUnit.SECONDS)) throw IOException("A frame never came")
                    gpu.submit { window.addLast(Held(texture.acquireImage(w, h), us)) }
                    if (window.size > ahead) next()
                }
                quiet = System.nanoTime()
            }
            while (window.isNotEmpty()) next()
            gpu.submit {
                sink?.close()
                sink = null
            }
            encoder.finish()
            encoder.failure?.let { throw IOException("The encoder stopped", it) }
            return cleaned to fed
        } catch (e: IllegalStateException) {
            // Codecs that the system took away say so with this
            if (e is kotlinx.coroutines.CancellationException) throw e
            throw IOException("A codec stopped", e)
        } finally {
            gpu.run {
                sink?.close()
                window.forEach { it.image.close() }
                window.clear()
                before.close()
                after.close()
                gpu.pool.budgetBytes = TexturePool.PREVIEW_BUDGET_BYTES
                gpu.pool.trimOnGlThread(0)
            }
            encoder?.release()
            decoder?.release()
            target.release()
            texture.close()
            listener.quitSafely()
        }
    }

    /** The first of [window], made clean with everything before it and the others after it. */
    private fun clean(gpu: Gpu, before: VideoDenoiser, after: VideoDenoiser, window: List<Held>): GpuImage {
        if (!before.knows && window.size > 1) before.learn(gpu, window[0].image, window[1].image)
        val own = before.next(gpu, window[0].image, strength.frames)
        if (window.size < 2) return com.auri.camera.gpu.CiOps.copy(gpu, own)
        after.restart(before)
        for (i in window.lastIndex downTo 1) after.next(gpu, window[i].image, strength.frames)
        return before.join(gpu, after)
    }

    /** The sound goes over as it is, never far ahead of the picture. */
    private class SoundCopy(private val from: MediaExtractor, private val file: MovieFile, at: Int) {
        private val format = from.getTrackFormat(at)
        private val track = file.add(format)
        private val buffer = ByteBuffer.allocateDirect(if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) maxOf(format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE), 65_536) else 262_144)
        private val info = MediaCodec.BufferInfo()

        fun until(us: Long) {
            while (from.sampleTime in 0..us) {
                buffer.clear()
                val size = from.readSampleData(buffer, 0)
                if (size < 0) return
                info.set(0, size, from.sampleTime, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                file.write(track, buffer, info)
                if (!from.advance()) return
            }
        }
    }

    /** Colours, brightness and outlines at three moments. Phones differ in how they read back their own files. */
    private fun looksLike(first: Uri, second: Uri): Boolean = try {
        val a = MediaMetadataRetriever()
        val b = MediaMetadataRetriever()
        try {
            a.setDataSource(app, first)
            b.setDataSource(app, second)
            fun ms(r: MediaMetadataRetriever) = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
            val length = ms(a)
            var good = abs(length - ms(b)) < 150
            if (!good) Log.w(TAG, "clean copy of ${ms(b)} instead of $length ms")
            for (k in listOf(0.1, 0.5, 0.9)) {
                val t = (length * 1_000 * k).toLong()
                val x = a.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, 256, 256) ?: continue
                val y = b.getScaledFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST, 256, 256)
                val (mean, most) = if (y == null || x.width != y.width || x.height != y.height) 255f to 255f else apart(x, y)
                Log.i(TAG, "clean copy at $k: $mean, at most $most of 255 apart")
                if (mean > MEAN_LIMIT || most > CELL_LIMIT) good = false
            }
            good
        } finally {
            a.release()
            b.release()
        }
    } catch (e: RuntimeException) {
        Log.w(TAG, "clean copy could not be read", e)
        false
    }

    companion object {
        private const val TAG = "AuriVideo"
        private const val STUCK_NS = 10_000_000_000L
        private const val MEAN_LIMIT = 4f
        private const val CELL_LIMIT = 16f

        /** Mean and largest difference of the colours in 8 x 8 parts of two pictures. */
        fun apart(a: Bitmap, b: Bitmap): Pair<Float, Float> {
            fun cells(p: Bitmap): FloatArray {
                val px = IntArray(p.width * p.height).also { p.copy(Bitmap.Config.ARGB_8888, false).getPixels(it, 0, p.width, 0, 0, p.width, p.height) }
                val sum = FloatArray(192)
                val n = IntArray(64)
                for (i in px.indices) {
                    val c = i / p.width * 8 / p.height * 8 + i % p.width * 8 / p.width
                    sum[c * 3] += Color.red(px[i]).toFloat()
                    sum[c * 3 + 1] += Color.green(px[i]).toFloat()
                    sum[c * 3 + 2] += Color.blue(px[i]).toFloat()
                    n[c]++
                }
                return FloatArray(192) { sum[it] / n[it / 3].coerceAtLeast(1) }
            }
            val x = cells(a)
            val y = cells(b)
            val d = FloatArray(192) { abs(x[it] - y[it]) }
            return d.average().toFloat() to d.max()
        }
    }
}
