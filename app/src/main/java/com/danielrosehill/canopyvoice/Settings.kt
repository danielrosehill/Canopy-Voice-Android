package com.danielrosehill.canopyvoice

import android.content.Context

/** Everything personal (server, token) is entered on the phone; nothing is baked into the APK. */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("canopy_voice", Context.MODE_PRIVATE)

    var serverUrl: String
        get() = prefs.getString("server_url", "") ?: ""
        set(v) = prefs.edit().putString("server_url", v.trim().trimEnd('/')).apply()

    var token: String
        get() = prefs.getString("token", "") ?: ""
        set(v) {
            if (v.trim() != token) prefs.edit().remove("speaker_name").apply() // a new token may be someone else
            prefs.edit().putString("token", v.trim()).apply()
        }

    /** Optional Cloudflare Access service token, for a server published through a Cloudflare tunnel. */
    var cfClientId: String
        get() = prefs.getString("cf_client_id", "") ?: ""
        set(v) = prefs.edit().putString("cf_client_id", v.trim()).apply()

    var cfClientSecret: String
        get() = prefs.getString("cf_client_secret", "") ?: ""
        set(v) = prefs.edit().putString("cf_client_secret", v.trim()).apply()

    /**
     * Optional second address, tried when the first can't be reached (no route, timeout). Typical pair: the
     * Tailscale address first (works at home and away while Tailscale is on), the LAN address second.
     */
    var fallbackUrl: String
        get() = prefs.getString("fallback_url", "") ?: ""
        set(v) = prefs.edit().putString("fallback_url", v.trim().trimEnd('/')).apply()

    /** The addresses to try, the one that last worked first. */
    val serverUrls: List<String>
        get() {
            val all = listOf(serverUrl, fallbackUrl).filter { it.isNotEmpty() }.distinct()
            val last = prefs.getString("last_good_url", "") ?: ""
            return if (last in all) listOf(last) + (all - last) else all
        }

    fun rememberGoodUrl(url: String) = prefs.edit().putString("last_good_url", url).apply()

    fun client() = VoiceClient(serverUrls, token, cfClientId, cfClientSecret)

    /**
     * Minutes without a turn after which the next turn starts a fresh conversation and the old thread is cleared.
     * The server keeps conversations for its own session_ttl_s; set that at least this long (1800 s covers all).
     */
    var sessionMinutes: Int
        get() = prefs.getInt("session_minutes", 5)
        set(v) = prefs.edit().putInt("session_minutes", v).apply()

    /** Who the server says this token belongs to (its `speaker`), learned from a connection test or a typed turn. */
    var speakerName: String
        get() = prefs.getString("speaker_name", "") ?: ""
        set(v) = prefs.edit().putString("speaker_name", v.trim()).apply()

    /** Start listening as soon as the app (or the assistant gesture) opens it. */
    var listenOnOpen: Boolean
        get() = prefs.getBoolean("listen_on_open", true)
        set(v) = prefs.edit().putBoolean("listen_on_open", v).apply()

    /** Listen again after a reply that asks something (a question or a held action waiting for a yes). */
    var listenAfterQuestion: Boolean
        get() = prefs.getBoolean("listen_after_question", true)
        set(v) = prefs.edit().putBoolean("listen_after_question", v).apply()

    /**
     * Master off switch for hands-free listening: while true the app never starts the microphone by itself
     * (no listen-on-open, no listening again after a question, no wake word service). Tapping Talk, typing and
     * the assist gesture still work. The individual settings below are left as they are, so resuming restores them.
     */
    var listeningPaused: Boolean
        get() = prefs.getBoolean("listening_paused", false)
        set(v) = prefs.edit().putBoolean("listening_paused", v).apply()

    /** Listen for the wake word in a foreground service. */
    var wakeWordEnabled: Boolean
        get() = prefs.getBoolean("wake_word", false)
        set(v) = prefs.edit().putBoolean("wake_word", v).apply()

    /** Probability cutoff; 0 means use the model's own (0.97 for Hey Yossi). Higher is stricter. */
    var wakeCutoff: Float
        get() = prefs.getFloat("wake_cutoff", 0f)
        set(v) = prefs.edit().putFloat("wake_cutoff", v).apply()

    /** Optional folder holding a custom microWakeWord model (`*.json` + `.tflite`); needs all-files access. */
    var wakeModelFolder: String
        get() = prefs.getString("wake_folder", "") ?: ""
        set(v) = prefs.edit().putString("wake_folder", v.trim()).apply()

    /** Second-stage wake check (openWakeWord): [VERIFY_ENFORCE] drops failed wakes, [VERIFY_SHADOW] only logs. */
    var verifyMode: String
        get() = prefs.getString("verify_mode", VERIFY_ENFORCE) ?: VERIFY_ENFORCE
        set(v) = prefs.edit().putString("verify_mode", v).apply()

    /** Minimum second-stage score (0.05, as on the Jabra satellite; offline: false wakes 0.001-0.002). */
    var verifyThreshold: Float
        get() = prefs.getFloat("verify_threshold", 0.05f)
        set(v) = prefs.edit().putFloat("verify_threshold", v).apply()

    /** Save each checked wake as a WAV (see [WakeClips]) for retraining. */
    var saveWakeClips: Boolean
        get() = prefs.getBoolean("save_wake_clips", true)
        set(v) = prefs.edit().putBoolean("save_wake_clips", v).apply()

    /** Speaker label on saved wake clips; learned from the server's `speaker` on a typed turn if left empty. */
    var clipSpeaker: String
        get() = prefs.getString("clip_speaker", "") ?: ""
        set(v) = prefs.edit().putString("clip_speaker", v.trim()).apply()

    val clipSpeakerLabel: String get() = clipSpeaker.ifEmpty { "unknown" }

    val configured: Boolean get() = serverUrl.isNotEmpty() && token.isNotEmpty()

    companion object {
        const val VERIFY_ENFORCE = "enforce"
        const val VERIFY_SHADOW = "shadow"
        const val VERIFY_OFF = "off"
    }
}
