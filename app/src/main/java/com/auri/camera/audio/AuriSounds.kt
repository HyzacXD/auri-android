package com.auri.camera.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.SoundPool
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.auri.camera.camera.CaptureFeedback
import com.auri.camera.camera.Haptic
import com.auri.camera.model.AppSettings
import com.auri.camera.model.ShutterSoundOption
import com.auri.camera.ui.common.UiFeedback
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

/**
 * All sounds and vibrations (`AudioHapticsEngine`). Sounds follow the media volume and never interrupt other audio. They are
 * loaded between [start] and [stop]; outside of that, and until loaded, calls only vibrate. Any thread.
 */
class AuriSounds(context: Context, private val settings: AppSettings) : CaptureFeedback, UiFeedback {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)
    private val vibrator: Vibrator =
        if (Build.VERSION.SDK_INT >= 31) app.getSystemService(VibratorManager::class.java).defaultVibrator
        else @Suppress("DEPRECATION") (app.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator)
    private val main = Handler(Looper.getMainLooper())
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    private val lock = Any()
    private var pool: SoundPool? = null
    private val ids = HashMap<String, Int>()
    private val loaded = ConcurrentHashMap.newKeySet<Int>()
    private val tracks = ArrayList<AudioTrack>()
    private var timer = 0

    fun start() = synchronized(lock) {
        if (pool == null) pool = SoundPool.Builder().setMaxStreams(6).setAudioAttributes(attributes).build().also { p ->
            p.setOnLoadCompleteListener { _, id, status -> if (status == 0) loaded += id }
            for (name in FILES) try {
                app.assets.openFd("sfx/$name.wav").use { ids[name] = p.load(it, 1) }
            } catch (e: IOException) {
                Log.e(TAG, "sound $name", e)
            }
        }
    }

    fun stop() = synchronized(lock) {
        pool?.release()
        pool = null
        timer = 0
        ids.clear()
        loaded.clear()
        tracks.forEach { it.release() }
        tracks.clear()
    }

    private fun audible() = !settings.respectSilentSwitch.value || audio.ringerMode == AudioManager.RINGER_MODE_NORMAL

    /** Returns the stream, 0 when nothing plays. */
    private fun play(name: String, volume: Float, always: Boolean = false, loop: Boolean = false): Int = synchronized(lock) {
        if (!always && !settings.soundEnabled.value || !audible()) return 0
        val id = ids[name]?.takeIf { it in loaded } ?: return 0
        return pool?.play(id, volume, volume, 1, if (loop) -1 else 0, 1f) ?: 0
    }

    // --- camera

    override fun shutter(isCurtain: Boolean, isX2D: Boolean) {
        haptic(Haptic.MEDIUM)
        if (isCurtain) {
            play(if (isX2D) "x2d_curtain" else "curtain", 0.90f)
            if (isX2D && settings.soundEnabled.value) main.postDelayed({ haptic(Haptic.LIGHT) }, 395)
        } else when (settings.shutterSound.value) {
            ShutterSoundOption.CAMERA_SIM -> play("shutter_classic", 0.90f)
            ShutterSoundOption.OPPO -> play("shutter_oppo", 0.90f)
            ShutterSoundOption.LEICA_MECH -> play("shutter_leica_mech", 0.92f)
            ShutterSoundOption.LEICA_MODERN -> play("shutter_leica_modern", 0.92f)
        }
    }

    override fun focusLocked() {
        haptic(Haptic.LIGHT)
        if (settings.focusSoundEnabled.value) play("focus_click", 0.55f)
    }

    override fun tick() {
        selection()
        play("filter_tick", 0.40f)
    }

    override fun lensShutter(closing: Boolean) {
        play(if (closing) "lens_shutter_close" else "lens_shutter_open", 0.72f)
    }

    fun startTimer() {
        stopTimer()
        val stream = play("selftimer_run", 0.65f, loop = true)
        synchronized(lock) { timer = stream }
    }

    fun stopTimer() = synchronized(lock) {
        if (timer != 0) pool?.stop(timer)
        timer = 0
    }

    // --- intro: also with interface sounds switched off, as on iOS

    fun letterSuck() {
        play("sfx_letter_suck", 0.92f, always = true)
    }

    fun dotDrop() {
        play("sfx_dot_drop", 0.95f, always = true)
        haptic(Haptic.HEAVY)
        main.postDelayed({ haptic(Haptic.LIGHT) }, 52)
    }

    fun play(s: Synth) {
        when (s) {
            Synth.HOLD_PRESS, Synth.WHOOSH_1, Synth.WHOOSH_2 -> haptic(Haptic.LIGHT)
            Synth.HOLD_COMPLETE -> haptic(Haptic.HEAVY)
            else -> Unit
        }
        if (!audible()) return
        val pcm = s.samples()
        synchronized(lock) {
            if (pool == null) return  // stopped meanwhile
            tracks.removeAll { t -> (t.playbackHeadPosition >= t.bufferSizeInFrames).also { if (it) t.release() } }
            val track = try {
                AudioTrack.Builder().setAudioAttributes(attributes).setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(pcm.size * 2)
                    .setAudioFormat(
                        AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(Synth.RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
                    ).build()
            } catch (e: UnsupportedOperationException) {
                Log.w(TAG, "no audio track", e)
                return
            }
            if (track.write(pcm, 0, pcm.size) != pcm.size || track.state != AudioTrack.STATE_INITIALIZED) return track.release()
            tracks += track
            track.play()
        }
    }

    // --- vibrations

    override fun haptic(strength: Haptic) = vibrate(
        when (strength) {
            Haptic.LIGHT -> VibrationEffect.EFFECT_TICK
            Haptic.MEDIUM -> VibrationEffect.EFFECT_CLICK
            Haptic.HEAVY -> VibrationEffect.EFFECT_HEAVY_CLICK
        }
    )

    override fun light() = haptic(Haptic.LIGHT)

    override fun selection() {
        // Lighter than a tick where the motor can do it
        if (Build.VERSION.SDK_INT >= 31 && vibrator.areAllPrimitivesSupported(VibrationEffect.Composition.PRIMITIVE_LOW_TICK)) {
            vibrate(VibrationEffect.startComposition().addPrimitive(VibrationEffect.Composition.PRIMITIVE_LOW_TICK, 0.7f).compose())
        } else vibrate(VibrationEffect.EFFECT_TICK)
    }

    private fun vibrate(effect: Int) = vibrate(VibrationEffect.createPredefined(effect))

    private fun vibrate(effect: VibrationEffect) {
        // Marked as touch feedback, so the phone's own setting for it counts
        if (Build.VERSION.SDK_INT >= 33) vibrator.vibrate(effect, VibrationAttributes.createForUsage(VibrationAttributes.USAGE_TOUCH))
        else @Suppress("DEPRECATION") vibrator.vibrate(
            effect, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION).build()
        )
    }

    internal val loadedForTest: Int get() = loaded.size

    internal companion object {
        const val TAG = "AuriSounds"
        val FILES = listOf(
            "curtain", "x2d_curtain", "filter_tick", "focus_click", "lens_shutter_close", "lens_shutter_open", "selftimer_run",
            "sfx_dot_drop", "sfx_letter_suck", "shutter_classic", "shutter_leica_mech", "shutter_leica_modern", "shutter_oppo"
        )
    }
}
