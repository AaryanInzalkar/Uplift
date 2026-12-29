package com.uplift.app.platform.alarm

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationAttributes
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Actual OS-confirmed outcome of attempting alarm audio and vibration output.
 * Neither flag proves human perception; they record only that the OS accepted the output.
 */
data class AlertStartOutcome(
    val audioStarted: Boolean,
    val vibrationStarted: Boolean,
) {
    val anyOutputStarted: Boolean get() = audioStarted || vibrationStarted
}

/**
 * Manages looping `USAGE_ALARM` audio playback (with volume ducking for the S-028 maths
 * challenge) and alarm vibration. Gracefully falls back if system alarm URIs are unavailable.
 */
@Singleton
class AlarmAudioController @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private var mediaPlayer: MediaPlayer? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var currentVolumeRatio: Float = 1.0f

    private val audioManager: AudioManager?
        get() = context.getSystemService(AudioManager::class.java)

    private val vibrator: Vibrator?
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            context.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            context.getSystemService(Vibrator::class.java)
        }

    @Synchronized
    fun start(vibrateEnabled: Boolean, initialVolumeRatio: Float = 1.0f) {
        startWithOutcome(vibrateEnabled = vibrateEnabled, initialVolumeRatio = initialVolumeRatio)
    }

    @Synchronized
    fun startWithOutcome(vibrateEnabled: Boolean, initialVolumeRatio: Float = 1.0f): AlertStartOutcome {
        stop()
        currentVolumeRatio = initialVolumeRatio.coerceIn(0.0f, 1.0f)

        val alarmAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ALARM)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()

        runCatching {
            val focusReq = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(alarmAttrs)
                .setOnAudioFocusChangeListener { /* Keep alarm audible unless user explicitly stops it. */ }
                .build()
            audioFocusRequest = focusReq
            audioManager?.requestAudioFocus(focusReq)
        }

        val candidates = listOfNotNull(
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION),
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE),
        )

        var audioStarted = false
        for (uri in candidates) {
            val started = runCatching {
                val player = MediaPlayer().apply {
                    setAudioAttributes(alarmAttrs)
                    setDataSource(context, uri)
                    isLooping = true
                    setVolume(currentVolumeRatio, currentVolumeRatio)
                    prepare()
                    start()
                }
                if (player.isPlaying) {
                    mediaPlayer = player
                    true
                } else {
                    runCatching {
                        player.reset()
                        player.release()
                    }
                    false
                }
            }.getOrDefault(false)
            if (started) {
                audioStarted = true
                break
            }
        }

        val vibrationStarted = if (vibrateEnabled) startVibration() else false
        return AlertStartOutcome(
            audioStarted = audioStarted,
            vibrationStarted = vibrationStarted,
        )
    }

    @Synchronized
    fun setVolumeRatio(ratio: Float) {
        val clamped = ratio.coerceIn(0.0f, 1.0f)
        currentVolumeRatio = clamped
        runCatching {
            mediaPlayer?.setVolume(clamped, clamped)
        }
    }

    @Synchronized
    fun isPlaying(): Boolean = runCatching { mediaPlayer?.isPlaying == true }.getOrDefault(false)

    @Synchronized
    fun stop() {
        runCatching {
            mediaPlayer?.let { player ->
                if (player.isPlaying) player.stop()
                player.reset()
                player.release()
            }
        }
        mediaPlayer = null

        audioFocusRequest?.let { req ->
            runCatching { audioManager?.abandonAudioFocusRequest(req) }
        }
        audioFocusRequest = null

        runCatching { vibrator?.cancel() }
    }

    private fun startVibration(): Boolean {
        val vib = vibrator ?: return false
        if (!vib.hasVibrator()) return false
        val pattern = longArrayOf(0L, 500L, 400L, 500L, 700L)
        val effect = VibrationEffect.createWaveform(pattern, 0)
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val attrs = VibrationAttributes.Builder()
                    .setUsage(VibrationAttributes.USAGE_ALARM)
                    .build()
                vib.vibrate(effect, attrs)
            } else {
                val audioAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vib.vibrate(effect, audioAttrs)
            }
            true
        }.getOrDefault(false)
    }
}
