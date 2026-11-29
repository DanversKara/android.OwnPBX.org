package com.mhrgl.aipbx.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.widget.ArrayAdapter
import android.widget.ImageButton
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ApiClient
import com.mhrgl.aipbx.data.AppPreferences
import com.mhrgl.aipbx.data.ChatWebSocketManager
import com.mhrgl.aipbx.util.PttPlaybackQueue
import com.mhrgl.aipbx.util.PttRecorder
import com.mhrgl.aipbx.util.PttTones
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The walkie-talkie screen.
 *
 * Hold the button, talk, let go: the clip is recorded to a file, uploaded, and sent as a
 * chat message with msg_type "ptt". Everyone on the channel hears it in turn, and because
 * it is an ordinary message it is also saved, so anyone who missed it can play it later.
 *
 * Deliberately a touch listener on the button rather than a click listener. A walkie-talkie
 * key is held; the press and the release are two separate events the user controls, and
 * onClick only fires after both, by which time the recording would already have been missed.
 */
class PttActivity : BaseActivity(), com.mhrgl.aipbx.data.ChatEventListener {

    private lateinit var prefs: AppPreferences
    private val apiClient by lazy { ApiClient { prefs } }
    private lateinit var recorder: PttRecorder
    private lateinit var playback: PttPlaybackQueue

    private lateinit var talkButton: View
    private lateinit var talkLabel: TextView
    private lateinit var statusLine: TextView
    private lateinit var channelSpinner: Spinner
    private lateinit var dndSwitch: SwitchMaterial
    private lateinit var availabilityDot: View
    private lateinit var availabilityLabel: TextView
    private lateinit var missedButton: MaterialButton
    private lateinit var roster: androidx.recyclerview.widget.RecyclerView
    private lateinit var rosterAdapter: PttRosterAdapter

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val ticker = Handler(Looper.getMainLooper())

    private var channels: List<Channel> = emptyList()
    private var selectedChannel: Channel? = null

    /**
     * True from the moment the finger lands until the clip has been sent. The button is
     * ignored while it is set: a second press during an upload would start a recording the
     * first one is still using the microphone for.
     */
    private var busy = false

    companion object {
        fun start(context: android.content.Context) =
            context.startActivity(android.content.Intent(context, PttActivity::class.java))
    }

    private data class Channel(
        val id: Int,
        val title: String,
        val missed: Int,
        val members: List<String>,
    )

    /** ext -> display name, filled from the contact list the app already holds. */
    private var memberNames: Map<String, String> = emptyMap()

    private val micPermission = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) toast(getString(R.string.ptt_mic_permission))
    }

    private val tick = object : Runnable {
        override fun run() {
            if (recorder.isRecording) {
                val seconds = recorder.elapsedMs() / 1000
                statusLine.text = getString(R.string.ptt_transmitting) + "  " +
                    String.format("%d:%02d", seconds / 60, seconds % 60)
                ticker.postDelayed(this, 200)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_ptt)

        prefs = AppPreferences(this)
        recorder = PttRecorder(this)
        playback = PttPlaybackQueue { speaking -> onSpeakingChanged(speaking) }

        talkButton = findViewById(R.id.pttTalkButton)
        talkLabel = findViewById(R.id.pttTalkLabel)
        statusLine = findViewById(R.id.pttStatus)
        channelSpinner = findViewById(R.id.pttChannelSpinner)
        dndSwitch = findViewById(R.id.pttDndSwitch)
        availabilityDot = findViewById(R.id.pttAvailabilityDot)
        availabilityLabel = findViewById(R.id.pttAvailabilityLabel)
        missedButton = findViewById(R.id.pttMissedButton)
        roster = findViewById(R.id.pttRoster)
        rosterAdapter = PttRosterAdapter(prefs.extension.orEmpty())
        roster.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(this)
        roster.adapter = rosterAdapter

        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        ChatWebSocketManager.instance.selfExtension = prefs.extension

        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
        }

        dndSwitch.setOnCheckedChangeListener { _, isChecked ->
            val state = if (isChecked) ChatWebSocketManager.AVAILABILITY_DND
            else ChatWebSocketManager.AVAILABILITY_ONLINE
            ChatWebSocketManager.instance.setAvailability(state)
            playback.setMuted(isChecked)
            renderAvailability(isChecked)
            // Written over REST as well as the socket, so the state survives the socket
            // being down - which is exactly when someone reaches for do-not-disturb.
            scope.launch { pushAvailability(state) }
        }

        talkButton.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    view.performClick()
                    onKeyDown()
                    true
                }
                // UP and CANCEL are both a release. CANCEL arrives when a scroll or a
                // system gesture steals the touch, and treating it as anything else leaves
                // the microphone open with the button stuck red.
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    onKeyUp()
                    true
                }
                else -> false
            }
        }

        ChatWebSocketManager.instance.addListener(this)
        loadChannels()
    }

    /**
     * A transmission arrived.
     *
     * Only clips on the channel being watched are played out loud. A PTT message on another
     * channel is still stored and still counts as unread - it appears in the missed list -
     * but playing every channel at once is how a radio becomes unusable.
     *
     * Own transmissions are skipped: the server echoes them back, and hearing yourself a
     * second after speaking is disorienting.
     */
    override fun onNewMessage(message: com.mhrgl.aipbx.model.ChatMessage) {
        if (message.msgType != "ptt") return
        val url = message.attachmentUrl
        if (url.isNullOrEmpty()) return
        if (message.senderExt == prefs.extension) return
        if (message.conversationId != selectedChannel?.id) return
        if (recorder.isRecording) return   // half duplex: the floor is ours

        PttTones.playIncoming()
        playback.enqueue(
            PttPlaybackQueue.Item(
                url = absoluteUrl(url),
                senderExt = message.senderExt,
                senderName = message.senderName,
            )
        )
    }

    /**
     * Presence changed for somebody. The roster is redrawn from the socket's own view
     * rather than patched in place: the manager already holds the authoritative set, and
     * two copies of that state would be one too many.
     */
    override fun onPresence(extension: String, isOnline: Boolean) {
        runOnUiThread { renderRoster() }
    }

    private fun renderRoster() {
        val channel = selectedChannel ?: run {
            rosterAdapter.submitList(emptyList())
            return
        }
        val ws = ChatWebSocketManager.instance
        rosterAdapter.submitList(
            channel.members.map { ext ->
                PttRosterAdapter.Member(
                    extension = ext,
                    name = memberNames[ext] ?: ext,
                    online = ws.isOnline(ext),
                    availability = ws.getAvailability(ext),
                )
            }
        )
    }

    /**
     * The server sends attachment paths relative to the portal; MediaPlayer needs a whole
     * URL. Anything already absolute is left alone, so a deployment serving attachments
     * from somewhere else keeps working.
     */
    private fun absoluteUrl(path: String): String =
        if (path.startsWith("http://") || path.startsWith("https://")) path
        else prefs.serverUrl.trimEnd('/') + "/" + path.trimStart('/')

    override fun onDestroy() {
        super.onDestroy()
        ChatWebSocketManager.instance.removeListener(this)
        // A recording still running when the screen goes is abandoned, not sent: nobody
        // meant to transmit by leaving.
        recorder.cancel()
        playback.stopAll()
        ticker.removeCallbacksAndMessages(null)
    }

    private fun onKeyDown() {
        if (busy) return
        val channel = selectedChannel ?: run {
            PttTones.playError()
            toast(getString(R.string.ptt_no_channel))
            return
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            PttTones.playError()
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }

        // Anything still playing is stopped before the microphone opens, or the handset
        // records the previous speaker through its own loudspeaker.
        playback.stopAll()

        if (!recorder.start()) {
            PttTones.playError()
            toast(getString(R.string.ptt_mic_failed))
            return
        }

        busy = true
        PttTones.playChirp()
        talkButton.setBackgroundResource(R.drawable.ptt_button_recording)
        talkLabel.text = getString(R.string.ptt_transmitting)
        ticker.post(tick)
        @Suppress("UNUSED_EXPRESSION") channel
    }

    private fun onKeyUp() {
        if (!recorder.isRecording) {
            busy = false
            return
        }
        ticker.removeCallbacks(tick)
        val clip = recorder.stop()
        PttTones.playRogerBeep()
        resetButton()

        if (clip == null) {
            busy = false
            statusLine.text = getString(R.string.ptt_too_short)
            return
        }

        val channel = selectedChannel
        if (channel == null) {
            clip.file.delete()
            busy = false
            return
        }

        statusLine.text = getString(R.string.ptt_sending)
        scope.launch {
            val baseUrl = prefs.serverUrl
            val token = prefs.token.orEmpty()
            val result = withContext(Dispatchers.IO) {
                apiClient.uploadChatFile(baseUrl, token, clip.file, clip.mimeType)
            }
            // The clip is on the server now, or it never will be; either way the local copy
            // has done its job and should not sit in the cache.
            clip.file.delete()

            result.onSuccess { uploaded ->
                ChatWebSocketManager.instance.sendMessage(
                    convId = channel.id,
                    msgType = "ptt",
                    message = "",
                    attachmentUrl = uploaded.attachmentUrl,
                    fileName = uploaded.fileName,
                    fileSize = uploaded.fileSize,
                    mimeType = uploaded.mimeType ?: clip.mimeType,
                    durationMs = clip.durationMs,
                )
                statusLine.text = getString(R.string.ptt_idle)
            }.onFailure {
                PttTones.playError()
                statusLine.text = getString(R.string.ptt_send_failed)
            }
            busy = false
        }
    }

    private fun resetButton() {
        talkButton.setBackgroundResource(R.drawable.ptt_button_idle)
        talkLabel.text = getString(R.string.ptt_hold_to_talk)
    }

    private fun onSpeakingChanged(speaking: PttPlaybackQueue.Item?) {
        runOnUiThread {
            if (recorder.isRecording) return@runOnUiThread
            rosterAdapter.setSpeaking(speaking?.senderExt)
            if (speaking == null) {
                statusLine.text = getString(R.string.ptt_idle)
                resetButton()
            } else {
                val who = speaking.senderName.ifEmpty { speaking.senderExt }
                statusLine.text = getString(R.string.ptt_speaking, who)
                talkButton.setBackgroundResource(R.drawable.ptt_button_receiving)
            }
        }
    }

    private fun renderAvailability(dnd: Boolean) {
        availabilityDot.setBackgroundResource(
            if (dnd) R.drawable.ptt_dot_dnd else R.drawable.ptt_dot_online
        )
        availabilityLabel.text =
            getString(if (dnd) R.string.ptt_dnd_on else R.string.ptt_available)
    }

    private suspend fun pushAvailability(state: String) {
        try {
            withContext(Dispatchers.IO) {
                apiClient.setPttAvailability(prefs.serverUrl, prefs.token.orEmpty(), state)
            }
        } catch (_: Exception) {
            // The socket has already carried it; this is the belt to that braces.
        }
    }

    private fun loadChannels() {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                apiClient.pttChannels(prefs.serverUrl, prefs.token.orEmpty())
            }
            loaded.onSuccess { response ->
                channels = response.channels.map {
                    Channel(id = it.id, title = it.title, missed = it.missed, members = it.members)
                }
                // One map across all channels: the same person on two channels is the same
                // person, and the server sends the same name for them either way.
                memberNames = response.channels
                    .flatMap { it.memberNames.entries }
                    .associate { it.key to it.value }
                renderChannels()
                val dnd = response.availability == ChatWebSocketManager.AVAILABILITY_DND
                dndSwitch.isChecked = dnd
                playback.setMuted(dnd)
                renderAvailability(dnd)

                val missed = response.missedTotal
                missedButton.visibility = if (missed > 0) View.VISIBLE else View.GONE
                missedButton.text = getString(R.string.ptt_missed, missed)
            }.onFailure {
                statusLine.text = getString(R.string.ptt_offline)
            }
        }
    }

    private fun renderChannels() {
        if (channels.isEmpty()) {
            statusLine.text = getString(R.string.ptt_no_channels)
            selectedChannel = null
            return
        }
        channelSpinner.adapter = ArrayAdapter(
            this,
            android.R.layout.simple_spinner_dropdown_item,
            channels.map { it.title },
        )
        channelSpinner.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    selectedChannel = channels.getOrNull(position)
                    renderRoster()
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {
                    selectedChannel = null
                }
            }
        selectedChannel = channels.firstOrNull()
        renderRoster()
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
}
