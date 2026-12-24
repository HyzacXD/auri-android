package com.auri.camera.video

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.io.IOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * An MP4 file in Movies/Auri that other apps see only when it is finished. Picture and sound arrive from their own threads;
 * the file begins when both have told their format, and keeps what comes before that.
 */
internal class MovieFile(private val context: Context, private val tracks: Int, rotation: Int, begin: String = "AURI") {
    private class Waiting(val track: Int, val data: ByteBuffer, val info: MediaCodec.BufferInfo)

    val name = "${begin}_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date()) + ".mp4"
    val uri: Uri
    private val file: ParcelFileDescriptor
    private val muxer: MediaMuxer
    private var known = 0
    private var started = false
    private var closed = false
    private val waiting = ArrayList<Waiting>()
    private val last = LongArray(4) { Long.MIN_VALUE }
    private var written = 0
    private var pictureTrack = -1
    /** Frames of the film so far. */
    var pictures = 0
        private set

    @Volatile
    var bytes = 0L
        private set

    init {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/Auri")
            put(MediaStore.MediaColumns.DATE_TAKEN, System.currentTimeMillis())
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        uri = try {
            resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        } catch (e: RuntimeException) {
            throw IOException("Gallery refused the video", e)
        } ?: throw IOException("Gallery refused the video")
        var opened: ParcelFileDescriptor? = null
        try {
            opened = resolver.openFileDescriptor(uri, "rw") ?: throw IOException("Cannot write the video")
            muxer = MediaMuxer(opened.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)
            file = opened
        } catch (t: Throwable) {
            opened?.close()
            // Only the empty entry made above
            resolver.delete(uri, null, null)
            throw if (t is RuntimeException) IOException("Cannot write the video", t) else t
        }
    }

    @Synchronized
    fun add(format: MediaFormat): Int {
        if (closed || started) return -1
        val track = muxer.addTrack(format)
        if (format.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) pictureTrack = track
        if (++known == tracks) begin()
        return track
    }

    private fun begin() {
        muxer.start()
        started = true
        waiting.forEach { put(it.track, it.data, it.info) }
        waiting.clear()
    }

    @Synchronized
    fun write(track: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        if (closed || track < 0 || info.size == 0) return
        if (started) return put(track, data, info)
        val copy = ByteBuffer.allocateDirect(info.size)
        data.position(info.offset)
        data.limit(info.offset + info.size)
        copy.put(data).flip()
        waiting += Waiting(track, copy, MediaCodec.BufferInfo().apply { set(0, info.size, info.presentationTimeUs, info.flags) })
    }

    private fun put(track: Int, data: ByteBuffer, info: MediaCodec.BufferInfo) {
        // Times that do not grow would make the whole file unreadable
        if (info.presentationTimeUs <= last[track]) info.presentationTimeUs = last[track] + 1
        last[track] = info.presentationTimeUs
        muxer.writeSampleData(track, data, info)
        written++
        if (track == pictureTrack) pictures++
        bytes += info.size
    }

    /**
     * Finishes the file and shows it to other apps. `false`: nothing usable was recorded and the entry is gone. [check] sees the
     * finished file before anybody else does and may refuse it.
     */
    @Synchronized
    fun close(keep: Boolean, check: (Uri) -> Boolean = { true }): Boolean {
        if (closed) return false
        var good = keep
        try {
            // Sound that never came must not cost the picture
            if (good && !started && known > 0) begin()
            good = good && written > 0
            if (started) muxer.stop()
        } catch (e: RuntimeException) {
            Log.w("AuriVideo", "file not finished", e)
            good = false
        }
        closed = true
        waiting.clear()
        try {
            muxer.release()
        } catch (e: RuntimeException) {
            Log.w("AuriVideo", "muxer", e)
        }
        file.close()
        good = good && check(uri)
        val resolver = context.contentResolver
        if (good) good = resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null) == 1
        if (!good) resolver.delete(uri, null, null)
        return good
    }
}
