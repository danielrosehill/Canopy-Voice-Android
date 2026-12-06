package com.danielrosehill.canopyvoice

import android.content.ComponentName
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.ToneGenerator
import android.service.quicksettings.TileService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.coroutines.resume

data class ChatMessage(val fromUser: Boolean, val text: String)

enum class Phase { Idle, Listening, Thinking, Speaking }

/**
 * One assistant per process, shared by the screen, the wake word service and the system assist session.
 * [mic] is held by whoever is capturing: the wake word loop gives it up as soon as [phase] leaves Idle.
 */
object Assistant {
    val phase = MutableStateFlow(Phase.Idle)
    val level = MutableStateFlow(0)
    /** The conversation on screen; cleared when the next turn starts a new conversation on the server. */
    val thread = MutableStateFlow<List<ChatMessage>>(emptyList())
    val error = MutableStateFlow("")
    /** Smoothed wake word probability, for the readout in Settings. */
    val wakeLevel = MutableStateFlow(0f)
    val wakeRunning = MutableStateFlow(false)
    /** Mirrors [Settings.listeningPaused] for the screen; refreshed by [syncPaused]. */
    val paused = MutableStateFlow(false)
    /** Mirrors [Settings.wakeWordEnabled] for the screen; refreshed by [syncPaused]. */
    val wakeEnabled = MutableStateFlow(false)

    val mic = Mutex()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var job: Job? = null
    private var player: MediaPlayer? = null
    private var recorder: Recorder? = null

    /** Who the server says the token belongs to, for the header ("Hannah"); empty until learned. */
    val speaker = MutableStateFlow("")

    /**
     * Sessions: a conversation lasts while turns keep coming. After [idleMs] without one (Settings, default 5 min)
     * the next turn starts a fresh conversation and the old thread is cleared, so a one-off instruction an hour
     * later doesn't land in the middle of an old exchange. The server keeps conversations for its session_ttl_s,
     * which must be at least as long (the household server runs 1800 s).
     */
    private var conversationId: String? = null
    private var lastTurnAt = 0L
    @Volatile private var idleMs = 5 * 60_000L

    fun syncPaused(context: Context) {
        val settings = Settings(context)
        paused.value = settings.listeningPaused
        wakeEnabled.value = settings.wakeWordEnabled
        speaker.value = settings.speakerName
        idleMs = settings.sessionMinutes * 60_000L
    }

    fun setSessionMinutes(context: Context, minutes: Int) {
        Settings(context).sessionMinutes = minutes
        idleMs = minutes * 60_000L
    }

    /** Wake word on/off alone: listening on open, after questions, Talk and the widget are untouched. */
    fun setWakeWord(context: Context, on: Boolean) {
        val app = context.applicationContext
        val settings = Settings(app)
        settings.wakeWordEnabled = on
        wakeEnabled.value = on
        if (!on) WakeWordService.stop(app)
        else if (!settings.listeningPaused) runCatching { WakeWordService.start(app) }
    }

    /**
     * The one listening on/off, used by the screen, the Quick Settings tile and the wake word notification.
     * Pausing stops the wake word service and any recording in progress; resuming starts the wake word service
     * again if it is switched on in Settings. Android only lets a microphone service start while the app is in
     * the foreground, so callers outside the open app (the tile) open [MainActivity] to resume it.
     */
    fun setPaused(context: Context, pause: Boolean) {
        val app = context.applicationContext
        val settings = Settings(app)
        settings.listeningPaused = pause
        paused.value = pause
        if (pause) {
            if (phase.value == Phase.Listening) cancel()
            WakeWordService.stop(app)
        } else if (settings.wakeWordEnabled && !wakeRunning.value) {
            runCatching { WakeWordService.start(app) }
        }
        runCatching { TileService.requestListeningState(app, ComponentName(app, ListeningTileService::class.java)) }
    }

    private fun stale(): Boolean = System.currentTimeMillis() - lastTurnAt >= idleMs

    fun currentConversation(): String? = conversationId?.takeIf { !stale() }

    fun newConversation() { conversationId = null; lastTurnAt = 0L; thread.value = emptyList(); error.value = "" }

    /** An idle conversation is over: clear it so the screen doesn't show it as if it were still going. */
    fun dropExpiredThread() { if (phase.value == Phase.Idle && thread.value.isNotEmpty() && stale()) newConversation() }

    private fun say(fromUser: Boolean, text: String) {
        if (text.isNotBlank()) thread.value = thread.value + ChatMessage(fromUser, text.trim())
    }

    fun stopRecording() { recorder?.requestStop() }

    fun cancel() {
        recorder?.requestStop()
        job?.cancel()
        job = null
        player?.release()
        player = null
        phase.value = Phase.Idle
    }

    fun listen(context: Context, chime: Boolean = false) {
        val app = context.applicationContext
        val settings = Settings(app)
        if (!settings.configured) { error.value = "Set the server and token in Settings"; return }
        cancel()
        error.value = ""
        dropExpiredThread()
        phase.value = Phase.Listening // the wake word loop sees this and releases the mic
        job = scope.launch {
            val rec = Recorder(app).also { recorder = it }
            val audio = try {
                mic.withLock {
                    if (chime) beep()
                    rec.record(onLevel = { level.value = it })
                }
            } catch (e: Exception) {
                error.value = "Recording failed: ${e.message}"; phase.value = Phase.Idle; return@launch
            } finally {
                level.value = 0
                recorder = null
            }
            if (audio == null) { phase.value = Phase.Idle; return@launch }
            phase.value = Phase.Thinking
            val client = settings.client()
            handle(app, settings, client, runCatching { withContext(Dispatchers.IO) { client.audioTurn(audio, currentConversation()) } })
        }
    }

    fun sendText(context: Context, text: String) {
        val app = context.applicationContext
        val settings = Settings(app)
        if (!settings.configured) { error.value = "Set the server and token in Settings"; return }
        cancel()
        error.value = ""
        dropExpiredThread()
        say(fromUser = true, text = text)
        phase.value = Phase.Thinking
        job = scope.launch {
            val client = settings.client()
            handle(app, settings, client, runCatching { withContext(Dispatchers.IO) { client.textTurn(text, currentConversation()) } }, typed = true)
        }
    }

    private suspend fun handle(app: Context, settings: Settings, client: VoiceClient, result: Result<TurnResult>, typed: Boolean = false) {
        val r = result.getOrElse { e ->
            error.value = describe(e)
            phase.value = Phase.Idle
            return
        }
        if (client.usedUrl.isNotEmpty()) settings.rememberGoodUrl(client.usedUrl)
        lastTurnAt = System.currentTimeMillis()
        if (!typed) say(fromUser = true, text = r.transcript)
        say(fromUser = false, text = r.reply + (r.held?.let { "\n\nWaiting for a yes: $it" } ?: ""))
        if (r.speaker.isNotEmpty()) {
            if (settings.clipSpeaker.isEmpty()) settings.clipSpeaker = r.speaker
            if (settings.speakerName.isEmpty()) { settings.speakerName = r.speaker; speaker.value = settings.speakerName }
        }
        if (r.conversationId.isNotEmpty()) conversationId = r.conversationId
        r.wav?.let { phase.value = Phase.Speaking; play(app, it) }
        phase.value = Phase.Idle
        val asks = r.reply.trimEnd().endsWith("?") || r.held != null
        if (asks && settings.listenAfterQuestion && !settings.listeningPaused) listen(app)
    }

    /** Plain-language errors: the likely fix, not the exception. */
    fun describe(e: Throwable): String = when (e) {
        is Unreachable -> "Can't reach the server. Away from home? Check that Tailscale is on."
        is VoiceError -> e.message.orEmpty()
        is java.net.SocketTimeoutException -> "The server took too long to answer. Try again."
        else -> "Something went wrong: ${e.message}"
    }

    private fun beep() {
        runCatching {
            val t = ToneGenerator(AudioManager.STREAM_MUSIC, 60)
            t.startTone(ToneGenerator.TONE_PROP_BEEP, 120)
            Thread.sleep(150)
            t.release()
        }
    }

    private suspend fun play(app: Context, wav: ByteArray) {
        val f = File(app.cacheDir, "reply.wav")
        withContext(Dispatchers.IO) { f.writeBytes(wav) }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        // Audio focus only while the reply plays (other audio ducks), released straight after; never held idle.
        val audio = app.getSystemService(AudioManager::class.java)
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(attrs).build()
        audio.requestAudioFocus(focus)
        try {
            suspendCancellableCoroutine { cont ->
                val p = MediaPlayer()
                player = p
                p.setAudioAttributes(attrs)
                p.setDataSource(f.absolutePath)
                p.setOnCompletionListener { it.release(); if (player === it) player = null; if (cont.isActive) cont.resume(Unit) }
                p.setOnErrorListener { mp, _, _ -> mp.release(); if (player === mp) player = null; if (cont.isActive) cont.resume(Unit); true }
                cont.invokeOnCancellation { runCatching { p.release() } }
                p.prepare()
                p.start()
            }
        } finally {
            audio.abandonAudioFocusRequest(focus)
        }
    }
}
