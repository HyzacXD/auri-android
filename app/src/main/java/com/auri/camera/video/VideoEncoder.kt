package com.auri.camera.video

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import java.io.IOException
import kotlin.math.min
import kotlin.math.roundToInt

/** Compresses the pictures drawn into [surface] and writes them to [file]. */
internal class VideoEncoder(plan: VideoPlan, private val width: Int, private val height: Int, private val file: MovieFile, private val quality: Double = 1.0) {
    private val thread = HandlerThread("auri-encoder").apply { start() }
    private val codec: MediaCodec
    val surface: Surface
    private var track = -1
    private val ended = CompletableDeferred<Unit>()

    @Volatile
    var failure: Exception? = null
        private set

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(c: MediaCodec, index: Int) = Unit

        override fun onOutputFormatChanged(c: MediaCodec, format: MediaFormat) = guarded { track = file.add(format) }

        override fun onOutputBufferAvailable(c: MediaCodec, index: Int, info: MediaCodec.BufferInfo) = guarded {
            val end = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            // The codec's own data is already part of the format
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) c.getOutputBuffer(index)?.let { file.write(track, it, info) }
            c.releaseOutputBuffer(index, false)
            if (end) ended.complete(Unit)
        }

        override fun onError(c: MediaCodec, e: MediaCodec.CodecException) = fail(e)
    }

    private inline fun guarded(block: () -> Unit) = try {
        block()
    } catch (e: IllegalStateException) {
        fail(e)
    } catch (e: IllegalArgumentException) {
        fail(e)
    }

    private fun fail(e: Exception) {
        Log.w(TAG, "video encoder", e)
        failure = failure ?: e
        ended.complete(Unit)
    }

    init {
        var made: Pair<MediaCodec, Surface>? = null
        var why: Exception? = null
        // The wishes that some encoders refuse are left out one after the other
        for (extras in listOf(true, false)) {
            if (made != null) break
            val format = format(plan, extras)
            val c = try {
                find(format)?.let(MediaCodec::createByCodecName) ?: MediaCodec.createEncoderByType(plan.codec.mime)
            } catch (e: Exception) {
                why = e
                continue
            }
            try {
                c.setCallback(callback, Handler(thread.looper))
                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                made = c to c.createInputSurface()
            } catch (e: Exception) {
                Log.w(TAG, "encoder refused $format", e)
                why = e
                c.release()
            }
        }
        val (c, s) = made ?: run {
            thread.quitSafely()
            throw IOException("This phone cannot encode ${plan.codec.label} at $width×$height", why)
        }
        codec = c
        surface = s
    }

    private fun format(plan: VideoPlan, extras: Boolean) = MediaFormat.createVideoFormat(plan.codec.mime, width, height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, bits(plan, width, height, if (extras) quality else min(1.0, quality)))
        setInteger(MediaFormat.KEY_FRAME_RATE, plan.fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        // Log has no number of its own in a video file; editors ask for it. BT.709 only says how colours were packed
        val hlg = plan.curve == VideoCurve.HLG
        setInteger(MediaFormat.KEY_COLOR_STANDARD, if (hlg) MediaFormat.COLOR_STANDARD_BT2020 else MediaFormat.COLOR_STANDARD_BT709)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, if (hlg) MediaFormat.COLOR_TRANSFER_HLG else MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        if (plan.tenBit) setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
        if (extras) {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_OPERATING_RATE, plan.fps)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
    }

    private fun find(format: MediaFormat): String? = MediaCodecList(MediaCodecList.REGULAR_CODECS).findEncoderForFormat(format)

    fun start() = codec.start()

    /** After the last picture: returns when everything is in the file. */
    suspend fun finish() {
        try {
            codec.signalEndOfInputStream()
        } catch (e: IllegalStateException) {
            fail(e)
        }
        kotlinx.coroutines.withTimeoutOrNull(FINISH_LIMIT) { ended.await() } ?: Log.w(TAG, "the encoder does not end")
    }

    fun release() {
        try {
            codec.stop()
        } catch (e: IllegalStateException) {
            Log.w(TAG, "encoder was gone", e)
        }
        codec.release()
        surface.release()
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "AuriVideo"
        private const val FINISH_LIMIT = 15_000L

        /** A chip that compresses 10-bit HEVC. Doing it in software would lose most frames. */
        val encodes10: Boolean by lazy {
            Build.VERSION.SDK_INT >= 33 && MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.isHardwareAccelerated && info.supportedTypes.any { it.equals(VideoCodec.HEVC.mime, true) } &&
                    info.getCapabilitiesForType(VideoCodec.HEVC.mime).profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10 }
            }
        }

        private val most = java.util.concurrent.ConcurrentHashMap<VideoCodec, Int>()

        /** The most bits a second that an encoder of this phone takes. */
        private fun most(codec: VideoCodec): Int = most.getOrPut(codec) {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { i -> i.isEncoder && i.supportedTypes.any { it.equals(codec.mime, true) } }
                .maxOfOrNull { it.getCapabilitiesForType(codec.mime).videoCapabilities.bitrateRange.upper } ?: 40_000_000
        }

        /** Bits a second of a recording with [VideoParams.bitrate] = [quality]. */
        fun bits(plan: VideoPlan, width: Int, height: Int, quality: Double): Int =
            (VideoPlan.bitrate(width, height, plan.fps, plan.codec, plan.curve) * quality).roundToInt().coerceAtMost(most(plan.codec))

        private val known = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

        fun encodes(codec: VideoCodec, width: Int, height: Int, fps: Int): Boolean = known.getOrPut("$codec $width $height $fps") { ask(codec, width, height, fps) }

        private fun ask(codec: VideoCodec, width: Int, height: Int, fps: Int): Boolean = try {
            val f = MediaFormat.createVideoFormat(codec.mime, width, height)
            f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
                info.isEncoder && info.supportedTypes.any { it.equals(codec.mime, true) } &&
                    info.getCapabilitiesForType(codec.mime).videoCapabilities.let { it.isSizeSupported(width, height) && it.areSizeAndRateSupported(width, height, fps.toDouble()) }
            }
        } catch (e: IllegalArgumentException) {
            false
        }
    }
}
