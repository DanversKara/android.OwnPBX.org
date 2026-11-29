package com.mhrgl.aipbx.util

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.File

/**
 * Records one push-to-talk transmission: key down starts, key up stops.
 *
 * Opus in an Ogg container. Opus is built for speech at low bitrates, is what the portal
 * already accepts for a .ogg upload, and a few seconds of talk comes out a handful of
 * kilobytes - which matters when the point of the feature is talking over a mobile network.
 *
 * Recording to a file rather than streaming while the key is held. A clip that exists before
 * it is sent is one that survives a dropped connection, retries without the speaker
 * repeating themselves, and is the same object that gets saved for playback later. Live
 * streaming would need the audio chunked over the socket and reassembled, and would still
 * need this file to save the recording afterwards.
 */
class PttRecorder(private val context: Context) {

    companion object {
        private const val TAG = "PttRecorder"

        /**
         * Below this a transmission is a fumbled button, not speech. Sending it would put a
         * clip in everyone's channel that chirps twice and plays nothing.
         */
        const val MIN_CLIP_MS = 350L

        /**
         * A radio transmission is short, and a key held down by a phone in a pocket should
         * not record until the disk fills. Recording stops itself here.
         */
        const val MAX_CLIP_MS = 120_000L
    }

    data class Clip(val file: File, val durationMs: Int, val mimeType: String)

    private var recorder: MediaRecorder? = null
    private var outputFile: File? = null
    private var startedAt = 0L

    val isRecording: Boolean get() = recorder != null

    /**
     * Begins recording. Returns false if the recorder could not start - the microphone is
     * held by a call, permission was revoked while the app was open, the device is in a
     * state that refuses the encoder - so the caller can play the error tone and leave the
     * button un-latched rather than showing a transmission that is not happening.
     */
    fun start(): Boolean {
        if (recorder != null) return false

        val dir = File(context.cacheDir, "ptt").apply { mkdirs() }
        // Named by the clock so two rapid transmissions cannot collide, and left in the
        // cache directory so Android can reclaim them if the user never clears anything.
        val file = File(dir, "ptt_${System.currentTimeMillis()}.ogg")

        val rec = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION")
            MediaRecorder()
        }

        return try {
            rec.setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            rec.setOutputFormat(MediaRecorder.OutputFormat.OGG)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.OPUS)
            // 16 kHz mono: speech bandwidth. Higher costs bytes on a mobile connection and
            // buys nothing a voice carries.
            rec.setAudioSamplingRate(16000)
            rec.setAudioChannels(1)
            rec.setAudioEncodingBitRate(24000)
            rec.setMaxDuration(MAX_CLIP_MS.toInt())
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            rec.start()

            recorder = rec
            outputFile = file
            startedAt = SystemClock.elapsedRealtime()
            true
        } catch (e: Exception) {
            Log.w(TAG, "recorder did not start: ${e.message}")
            try {
                rec.release()
            } catch (_: Exception) {
            }
            file.delete()
            false
        }
    }

    /**
     * Stops and returns the clip, or null if there is nothing worth sending.
     *
     * Null covers three cases that all mean the same thing to the caller: nothing was
     * recording, the press was too short to be speech, or the encoder produced no usable
     * file. In every one of them the temporary file is removed here, because a cache
     * directory that fills with unsent fragments is a bug the user would see as the app
     * growing without explanation.
     *
     * MediaRecorder.stop() throws when it is stopped before any frames are written - which
     * is exactly what a very short press does - so that is caught rather than left to crash
     * the activity on a mis-tap.
     */
    fun stop(): Clip? {
        val rec = recorder ?: return null
        val file = outputFile
        val elapsed = SystemClock.elapsedRealtime() - startedAt

        recorder = null
        outputFile = null

        var stoppedCleanly = true
        try {
            rec.stop()
        } catch (e: RuntimeException) {
            // Too short to have produced a frame; the file is unusable.
            stoppedCleanly = false
        } finally {
            try {
                rec.release()
            } catch (_: Exception) {
            }
        }

        if (file == null) return null

        if (!stoppedCleanly || elapsed < MIN_CLIP_MS || !file.exists() || file.length() <= 0) {
            file.delete()
            return null
        }

        return Clip(file = file, durationMs = elapsed.toInt(), mimeType = "audio/ogg")
    }

    /**
     * Abandons a recording in progress and deletes it - for a cancel gesture, or when the
     * screen goes away mid-transmission. Deliberately separate from stop(): the difference
     * between "I have finished talking" and "forget this" should be visible at the call
     * site, not inferred from a flag.
     */
    fun cancel() {
        val rec = recorder ?: return
        val file = outputFile
        recorder = null
        outputFile = null
        try {
            rec.stop()
        } catch (_: Exception) {
        }
        try {
            rec.release()
        } catch (_: Exception) {
        }
        file?.delete()
    }

    /** How long the current transmission has been running, for the on-screen timer. */
    fun elapsedMs(): Long = if (recorder == null) 0L else SystemClock.elapsedRealtime() - startedAt
}
