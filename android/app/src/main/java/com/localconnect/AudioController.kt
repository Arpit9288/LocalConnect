package com.localconnect

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/**
 * Owns the Android audio session for a call: MODE_IN_COMMUNICATION routing (so the platform
 * applies echo cancellation + voice routing), audio focus, and speaker/earpiece selection.
 * Audio-focus loss (incoming GSM call, another app's playback) is reported to the controller.
 */
class AudioController(
    ctx: Context,
    private val onFocus: (lost: Boolean, transient: Boolean) -> Unit,
) {
    private val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null
    private var active = false
    private var prevMode = AudioManager.MODE_NORMAL
    private var prevSpeaker = false

    var speakerOn = true
        private set

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> onFocus(true, false)
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> onFocus(true, true)
            AudioManager.AUDIOFOCUS_GAIN -> onFocus(false, true)
        }
    }

    @Suppress("DEPRECATION")
    fun start(speaker: Boolean = true) {
        if (active) return
        active = true
        prevMode = am.mode
        prevSpeaker = am.isSpeakerphoneOn
        am.mode = AudioManager.MODE_IN_COMMUNICATION
        requestFocus()
        setSpeaker(speaker)
    }

    @Suppress("DEPRECATION")
    fun requestFocus(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setOnAudioFocusChangeListener(focusListener)
                .build().also { focusRequest = it }
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            am.requestAudioFocus(focusListener, AudioManager.STREAM_VOICE_CALL, AudioManager.AUDIOFOCUS_GAIN) ==
                AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
    }

    @Suppress("DEPRECATION")
    fun setSpeaker(on: Boolean) {
        speakerOn = on
        am.isSpeakerphoneOn = on
    }

    @Suppress("DEPRECATION")
    fun stop() {
        if (!active) return
        active = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            am.abandonAudioFocus(focusListener)
        }
        am.isSpeakerphoneOn = prevSpeaker
        am.mode = prevMode
    }
}
