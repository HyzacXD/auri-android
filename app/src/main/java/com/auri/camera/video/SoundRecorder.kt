package com.auri.camera.video

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.io.IOException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Cuts low rumble: wind and handling noise. Two channels in one array, one after the other. */
internal class LowCut(private val channels: Int, rate: Int, frequency: Double = 120.0) {
    private val state = DoubleArray(channels * 8)
    private val b0: Double
    private val a1: Double
    private val a2: Double
    private val b0s: Double
    private val a1s: Double
    private val a2s: Double

    init {
        // Butterworth of the fourth order in two halves
        fun half(q: Double): DoubleArray {
            val w = 2 * Math.PI * frequency / rate
            val alpha = kotlin.math.sin(w) / (2 * q)
            val a0 = 1 + alpha
            return doubleArrayOf((1 + kotlin.math.cos(w)) / 2 / a0, -2 * kotlin.math.cos(w) / a0, (1 - alpha) / a0)
        }
        val (x, y, z) = half(0.5412)
        b0 = x; a1 = y; a2 = z
        val (p, q, r) = half(1.3066)
        b0s = p; a1s = q; a2s = r
    }

    fun apply(data: ShortArray, count: Int) {
        for (i in 0 until count) {
            val s = (i % channels) * 8
            val first = step(data[i].toDouble(), s, b0, a1, a2)
            data[i] = step(first, s + 4, b0s, a1s, a2s).coerceIn(-32768.0, 32767.0).toInt().toShort()
        }
    }

    private fun step(x: Double, s: Int, b: Double, a: Double, c: Double): Double {
        val y = b * (x - 2 * state[s] + state[s + 1]) - a * state[s + 2] - c * state[s + 3]
        state[s + 1] = state[s]
        state[s] = x
        state[s + 3] = state[s + 2]
        state[s + 2] = y
        return y
    }
}

/** Microphone to AAC on a thread of its own. The times are those of [timeline], so picture and sound stay together. */
internal class SoundRecorder private constructor(private val record: AudioRecord, private val channels: Int, private val file: MovieFile, private val timeline: Timeline, lowCut: Boolean) {
    private val filter = if (lowCut) LowCut(channels, RATE) else null
    private val codec: MediaCodec
    private var track = -1

    @Volatile
    private var running = true

    /** Loudest moment lately, 0..1 on a scale of 60 decibels. */
    @Volatile
    var level = 0f
        private set

    private val thread = Thread({ run() }, "auri-sound")

    init {
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, RATE, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000 * channels)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, CHUNK * channels * 2)
        }
        codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start()
        } catch (e: IllegalStateException) {
            codec.release()
            throw IOException(e)
        }
    }

    private fun start() = thread.start()

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val data = ShortArray(CHUNK * channels)
        var frames = 0L
        var base = 0L
        val stamp = AudioTimestamp()
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                var got = 0
                while (got < data.size && running) {
                    val n = record.read(data, got, data.size - got)
                    if (n < 0) throw IllegalStateException("microphone error $n")
                    got += n
                }
                if (got < data.size) break
                val at = if (record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS) {
                    stamp.nanoTime + (frames - stamp.framePosition) * 1_000_000_000 / RATE
                } else SystemClock.elapsedRealtimeNanos() - CHUNK * 1_000_000_000L / RATE
                val spent = frames * 1_000_000_000 / RATE
                // Single measurements jump by milliseconds; the clock of the sound itself runs evenly
                base = if (frames == 0L || abs(at - spent - base) > 60_000_000) at - spent else base + (at - spent - base) / 32
                frames += CHUNK
                filter?.apply(data, got)
                meter(data, got)
                timeline.map(base + spent)?.let { feed(data, it / 1_000) }
                drain(info, 0)
            }
            val i = codec.dequeueInputBuffer(500_000)
            if (i >= 0) {
                codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                while (!drain(info, 200_000)) Unit
            }
        } catch (e: IllegalStateException) {
            // The picture goes on without sound
            Log.w("AuriVideo", "sound ended", e)
        } finally {
            level = 0f
        }
    }

    private fun meter(data: ShortArray, count: Int) {
        var top = 0
        for (i in 0 until count) top = max(top, abs(data[i].toInt()))
        val db = 20 * kotlin.math.log10(max(1, top) / 32768.0)
        level = max(((db + 60) / 60).coerceIn(0.0, 1.0).toFloat(), level * 0.85f)
    }

    private fun feed(data: ShortArray, us: Long) {
        val i = codec.dequeueInputBuffer(20_000)
        if (i < 0) return
        val b = codec.getInputBuffer(i)!!
        b.clear()
        b.asShortBuffer().put(data)
        codec.queueInputBuffer(i, 0, data.size * 2, us, 0)
    }

    /** `true` after the last piece, or when nothing more comes. */
    private fun drain(info: MediaCodec.BufferInfo, waitUs: Long): Boolean {
        while (true) {
            val i = codec.dequeueOutputBuffer(info, waitUs)
            when {
                i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> track = file.add(codec.outputFormat)
                i < 0 -> return waitUs > 0
                else -> {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) file.write(track, codec.getOutputBuffer(i)!!, info)
                    codec.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return true
                }
            }
        }
    }

    /** Blocks until the rest is written. */
    fun stop() {
        running = false
        thread.join(3_000)
        try {
            record.stop()
        } catch (e: IllegalStateException) {
            Log.d("AuriVideo", "microphone was gone: ${e.message}")
        }
        record.release()
        if (thread.isAlive) return
        codec.release()
    }

    companion object {
        const val RATE = 48_000
        private const val CHUNK = 1024

        fun isAllowed(context: Context) = context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

        /** The microphone, already listening, or `null` when it is not allowed or taken by a call. Must be known before [MovieFile] is made. */
        @SuppressLint("MissingPermission")
        fun open(context: Context): AudioRecord? {
            if (!isAllowed(context)) return null
            for (mask in intArrayOf(AudioFormat.CHANNEL_IN_STEREO, AudioFormat.CHANNEL_IN_MONO)) {
                try {
                    val least = AudioRecord.getMinBufferSize(RATE, mask, AudioFormat.ENCODING_PCM_16BIT)
                    if (least <= 0) continue
                    val r = AudioRecord(MediaRecorder.AudioSource.CAMCORDER, RATE, mask, AudioFormat.ENCODING_PCM_16BIT, max(least * 4, CHUNK * 16))
                    if (r.state == AudioRecord.STATE_INITIALIZED) {
                        r.startRecording()
                        if (r.recordingState == AudioRecord.RECORDSTATE_RECORDING) return r
                    }
                    r.release()
                } catch (e: RuntimeException) {
                    Log.w("AuriVideo", "microphone", e)
                }
            }
            return null
        }

        fun start(record: AudioRecord, file: MovieFile, timeline: Timeline, lowCut: Boolean) =
            SoundRecorder(record, record.channelCount, file, timeline, lowCut).also { it.start() }

        /** Root of the mean square, for tests. */
        internal fun rms(data: ShortArray) = sqrt(data.sumOf { it.toDouble() * it } / data.size)
    }
}
