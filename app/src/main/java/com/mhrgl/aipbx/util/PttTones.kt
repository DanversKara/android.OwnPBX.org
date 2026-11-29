package com.mhrgl.aipbx.util

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import kotlin.math.PI
import kotlin.math.sin

/**
 * The chirp before you talk and the roger beep after.
 *
 * Synthesised rather than shipped as assets. Three short tones would be three more files to
 * licence, translate nothing of, and keep in step across densities, and a generated sine is
 * a few hundred bytes of code that always sounds the same on every handset.
 *
 * They are built to be heard over a phone speaker in a noisy place, which is where a
 * walkie-talkie is used, so they sit near 1 kHz where small speakers are loudest and the ear
 * is most sensitive. Each tone is given a short fade in and out: a square-edged sine clicks,
 * and over a cheap speaker the click is louder than the tone.
 *
 * Played on the STT_NOTIFICATION usage, not MUSIC, so a chirp does not duck the caller's
 * music for a second and does not stop a podcast between transmissions.
 */
object PttTones {

    private const val TAG = "PttTones"
    private const val SAMPLE_RATE = 44100

    /** Pressed: a short rising pair, the "go ahead" the user hears before speaking. */
    fun playChirp() = play(listOf(Segment(900.0, 60), Segment(1300.0, 70)))

    /** Released: the classic two-tone roger beep that says the transmission ended. */
    fun playRogerBeep() = play(listOf(Segment(1200.0, 70), Segment(950.0, 110)))

    /** A transmission is arriving: lower and softer, so it does not compete with the voice. */
    fun playIncoming() = play(listOf(Segment(700.0, 50), Segment(1000.0, 60)), gain = 0.5)

    /** Something refused: a flat low pair, deliberately unlike the others. */
    fun playError() = play(listOf(Segment(400.0, 90), Segment(300.0, 140)), gain = 0.6)

    private data class Segment(val hz: Double, val ms: Int)

    /**
     * Each tone gets its own AudioTrack, played and released.
     *
     * Reusing one track would mean a tone that arrives while another is playing either cuts
     * it off or is dropped. Transmissions overlap - someone keys up as another ends - and
     * tones are short, so letting them overlap in the mixer is both simpler and closer to
     * what real radios sound like.
     *
     * Any failure is swallowed. A tone is a courtesy; losing one must never stop a
     * transmission being recorded or played, and a handset with its audio route in a strange
     * state should still work as a radio.
     */
    private fun play(segments: List<Segment>, gain: Double = 0.8) {
        try {
            val totalFrames = segments.sumOf { it.ms } * SAMPLE_RATE / 1000
            if (totalFrames <= 0) return
            val samples = ShortArray(totalFrames)

            var offset = 0
            for (segment in segments) {
                val frames = segment.ms * SAMPLE_RATE / 1000
                // 5 ms of fade at each end, or a quarter of a very short segment.
                val fade = minOf(SAMPLE_RATE / 200, frames / 4).coerceAtLeast(1)
                for (i in 0 until frames) {
                    val envelope = when {
                        i < fade -> i.toDouble() / fade
                        i > frames - fade -> (frames - i).toDouble() / fade
                        else -> 1.0
                    }
                    val value = sin(2.0 * PI * segment.hz * i / SAMPLE_RATE) * envelope * gain
                    samples[offset + i] = (value * Short.MAX_VALUE).toInt().toShort()
                }
                offset += frames
            }

            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(samples.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            track.write(samples, 0, samples.size)
            track.setNotificationMarkerPosition(samples.size)
            track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onMarkerReached(t: AudioTrack?) {
                    try {
                        t?.stop()
                        t?.release()
                    } catch (_: Exception) {
                    }
                }

                override fun onPeriodicNotification(t: AudioTrack?) {}
            })
            track.play()
        } catch (e: Exception) {
            Log.w(TAG, "tone not played: ${e.message}")
        }
    }

    /** Rejected: a single low tone, for a key press refused while someone else holds the floor. */
    fun playBusy() = play(listOf(Segment(180.0, 120)), gain = 0.7)
}
