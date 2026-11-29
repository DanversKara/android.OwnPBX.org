package com.mhrgl.aipbx.util

import android.media.AudioAttributes
import android.media.MediaPlayer
import android.util.Log
import java.util.ArrayDeque

/**
 * Plays incoming transmissions one after another, never on top of each other.
 *
 * This is the difference between a walkie-talkie and a pile of voice notes. On a busy
 * channel two people key up within a second of each other, and if both clips play at once
 * neither is understood. A real radio is half duplex and only one voice is ever heard; this
 * queue is how that is kept true when the transport underneath is not.
 *
 * The queue holds URLs, not audio. Clips are streamed from the portal as they play, so a
 * backlog costs no memory and a transmission that is never reached costs no download.
 */
class PttPlaybackQueue(
    /** The transmission being played, or null when the queue falls silent. */
    private val onStateChanged: (speaking: Item?) -> Unit = {},
) {

    companion object {
        private const val TAG = "PttPlaybackQueue"

        /**
         * A backlog longer than this is not worth hearing in order: someone who comes back
         * to forty transmissions wants the recent ones, and the rest are in the channel
         * history to play deliberately. The oldest are dropped, not the newest.
         */
        private const val MAX_QUEUED = 12
    }

    data class Item(val url: String, val senderExt: String, val senderName: String)

    private val queue = ArrayDeque<Item>()
    private var player: MediaPlayer? = null
    private var current: Item? = null

    @Volatile
    var isMuted: Boolean = false
        private set

    val isPlaying: Boolean get() = player != null
    val queueDepth: Int get() = synchronized(queue) { queue.size }

    /**
     * Adds a transmission and starts playing if nothing else is.
     *
     * Muted means do-not-disturb: the clip is not queued at all, because it has already
     * been stored and counted as unread on the server. Holding it to play later would mean
     * a user who turns DND off is suddenly talked at by the last hour, which is the
     * opposite of what they asked for.
     */
    fun enqueue(item: Item) {
        if (isMuted) return
        synchronized(queue) {
            while (queue.size >= MAX_QUEUED) {
                queue.pollFirst()
            }
            queue.addLast(item)
        }
        if (player == null) playNext()
    }

    /**
     * Stops the current transmission and forgets the backlog - for leaving the screen, or
     * for a user who has heard enough. Deliberately not the same as muting: this is about
     * now, muting is about what arrives next.
     */
    fun stopAll() {
        synchronized(queue) { queue.clear() }
        releasePlayer()
        current = null
        onStateChanged(null)
    }

    /** Turning do-not-disturb on also drops anything already waiting, for the reason above. */
    fun setMuted(muted: Boolean) {
        isMuted = muted
        if (muted) stopAll()
    }

    private fun playNext() {
        val next = synchronized(queue) { queue.pollFirst() }
        if (next == null) {
            current = null
            onStateChanged(null)
            return
        }

        current = next
        onStateChanged(next)

        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    // VOICE_COMMUNICATION, not MUSIC: a transmission should come out of the
                    // same route a call would and should duck other audio rather than mix
                    // into it.
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            mp.setDataSource(next.url)
            mp.setOnCompletionListener {
                releasePlayer()
                playNext()
            }
            // A clip that will not play must not stall the queue behind it. One bad URL
            // should cost one transmission, not every transmission after it.
            mp.setOnErrorListener { _, what, extra ->
                Log.w(TAG, "clip failed ($what/$extra): ${next.url}")
                releasePlayer()
                playNext()
                true
            }
            mp.setOnPreparedListener { it.start() }
            mp.prepareAsync()
            player = mp
        } catch (e: Exception) {
            Log.w(TAG, "clip not played: ${e.message}")
            releasePlayer()
            playNext()
        }
    }

    private fun releasePlayer() {
        val mp = player ?: return
        player = null
        try {
            if (mp.isPlaying) mp.stop()
        } catch (_: Exception) {
        }
        try {
            mp.release()
        } catch (_: Exception) {
        }
    }
}
