package com.blindnav.app.ui.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Log
import com.blindnav.app.data.logging.BlackBoxSettings
import com.blindnav.app.domain.crossing.CrossingCue
import kotlin.math.PI
import kotlin.math.sin

/**
 * Avisos del paso de cebra, de más corto a más largo:
 *
 * - Pitido estéreo en el oído hacia el que hay que corregir (grave a la izquierda,
 *   agudo a la derecha, para distinguirlos también con un solo auricular).
 * - Vibración: dos pulsos cortos = izquierda, un pulso largo = derecha.
 * - Frase corta ("gira un poco a la izquierda", "vas recto"...).
 *
 * Cada canal se puede apagar en Ajustes.
 */
class CrossingCuePlayer(context: Context, private val audioManager: PriorityAudioManager) {

    private val settings = BlackBoxSettings(context)
    private val vibrator: Vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
    } else {
        @Suppress("DEPRECATION")
        context.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
    }
    private val leftTone = buildTone(frequency = 520.0, left = 1f, right = 0f)
    private val rightTone = buildTone(frequency = 880.0, left = 0f, right = 1f)

    fun play(cue: CrossingCue) {
        if (cue.beep && cue.pan != 0) {
            if (settings.crossingTones) playTone(if (cue.pan < 0) leftTone else rightTone)
            if (settings.crossingVibration) vibrate(if (cue.pan < 0) LEFT_PATTERN else RIGHT_PATTERN)
        }
        val speech = cue.speech ?: return
        // Los avisos de "no fiable" y de final se dicen siempre: son de seguridad.
        if (settings.crossingVoice || !cue.type.isGuidance) audioManager.speakCrossing(speech)
    }

    private fun buildTone(frequency: Double, left: Float, right: Float): AudioTrack? = try {
        val samples = SAMPLE_RATE * TONE_MS / 1000
        val pcm = ShortArray(samples * 2)
        for (i in 0 until samples) {
            // Envolvente suave para que el pitido no haga "clic".
            val envelope = minOf(1.0, i / 200.0, (samples - i) / 400.0)
            val value = sin(2 * PI * frequency * i / SAMPLE_RATE) * envelope * 0.8 * Short.MAX_VALUE
            pcm[2 * i] = (value * left).toInt().toShort()
            pcm[2 * i + 1] = (value * right).toInt().toShort()
        }
        AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(SAMPLE_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(pcm.size * 2)
            .build().also { it.write(pcm, 0, pcm.size) }
    } catch (e: Exception) {
        Log.w(TAG, "Sin pitidos estéreo", e)
        null
    }

    private fun playTone(track: AudioTrack?) {
        try {
            track ?: return
            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
            track.reloadStaticData()
            track.play()
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo reproducir el pitido", e)
        }
    }

    private fun vibrate(pattern: LongArray) {
        try {
            if (!vibrator.hasVibrator()) return
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (e: Exception) {
            Log.w(TAG, "No se pudo vibrar", e)
        }
    }

    fun release() {
        try { leftTone?.release(); rightTone?.release() } catch (e: Exception) { /* ya liberado */ }
    }

    private companion object {
        const val TAG = "CrossingCuePlayer"
        const val SAMPLE_RATE = 22_050
        const val TONE_MS = 130
        val LEFT_PATTERN = longArrayOf(0, 60, 70, 60)
        val RIGHT_PATTERN = longArrayOf(0, 220)
    }
}
