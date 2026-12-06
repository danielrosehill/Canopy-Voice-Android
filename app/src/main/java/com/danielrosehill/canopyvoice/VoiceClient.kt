package com.danielrosehill.canopyvoice

import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Base64
import java.util.UUID

data class TurnResult(
    val transcript: String,
    val reply: String,
    val conversationId: String,
    val held: String?,
    val wav: ByteArray?,
    /** Speaker id the server resolved from the token (JSON turns only). */
    val speaker: String = "",
)

class VoiceError(message: String) : Exception(message)

/** None of the addresses could be connected to (no route, DNS, timeout): offline, or Tailscale off. */
class Unreachable(val urls: List<String>, cause: IOException?) :
    IOException("Can't reach ${urls.joinToString(" or ")}: ${cause?.message}", cause)

/** Outcome of [VoiceClient.probe]: which address answered and whether the token is accepted. */
data class ProbeResult(val url: String, val tokenOk: Boolean, val message: String)

/**
 * Client for canopy-voice (Canopy docs/voice.md): POST /v1/turn/audio and POST /v1/turn. Blocking; call off the
 * main thread. [baseUrls] are tried in order; the next one is tried only when a connection can't be made, so a
 * turn is never sent twice. [usedUrl] is the address that answered last.
 */
class VoiceClient(
    private val baseUrls: List<String>,
    private val token: String,
    private val cfClientId: String = "",
    private val cfClientSecret: String = "",
) {
    var usedUrl: String = ""
        private set

    private fun connection(base: String, path: String, method: String, contentType: String? = null): HttpURLConnection =
        (URL(base + path).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            doOutput = method == "POST"
            connectTimeout = 5000
            readTimeout = 60000
            setRequestProperty("Authorization", "Bearer $token")
            if (contentType != null) setRequestProperty("Content-Type", contentType)
            if (cfClientId.isNotEmpty() && cfClientSecret.isNotEmpty()) {
                setRequestProperty("CF-Access-Client-Id", cfClientId)
                setRequestProperty("CF-Access-Client-Secret", cfClientSecret)
            }
        }

    /** Connects to the first address that answers; only the connection is attempted, nothing is sent yet. */
    private fun open(path: String, method: String = "POST", contentType: String? = null): HttpURLConnection {
        if (baseUrls.isEmpty()) throw VoiceError("No server address set")
        var last: IOException? = null
        for (base in baseUrls) {
            val c = connection(base, path, method, contentType)
            try {
                c.connect()
                usedUrl = base
                return c
            } catch (e: IOException) {
                last = e
                c.disconnect()
            }
        }
        throw Unreachable(baseUrls, last)
    }

    private fun check(c: HttpURLConnection) {
        val code = c.responseCode
        if (code == 401) throw VoiceError("The server didn't accept this speaker token")
        if (code != 200) {
            val body = (c.errorStream ?: c.inputStream)?.bufferedReader()?.readText().orEmpty()
            throw VoiceError("Server error $code ${body.take(200)}")
        }
    }

    /**
     * Connection test without running a turn: GET /health on the first address that answers, then an empty text
     * turn, which the server refuses with 401 for an unknown token and 400 for a known one before doing any work.
     */
    fun probe(): ProbeResult {
        val h = open("/health", "GET")
        val healthCode = h.responseCode
        h.disconnect()
        if (healthCode != 200) return ProbeResult(usedUrl, false, "Server answered $healthCode on /health")
        val base = usedUrl
        val c = connection(base, "/v1/turn", "POST", "application/json")
        c.outputStream.use { it.write(JSONObject().put("text", "").toString().toByteArray()) }
        return when (val code = c.responseCode) {
            400 -> ProbeResult(base, true, "Connected")
            401 -> ProbeResult(base, false, "Server reached, but it doesn't know this speaker token")
            else -> ProbeResult(base, false, "Server reached, unexpected answer $code")
        }.also { c.disconnect() }
    }

    /**
     * Audio turn. The server returns the spoken reply as WAV with the text in headers; its JSON mode carries no
     * audio, so `held` is not available here (a held action is read back as a question anyway).
     */
    fun audioTurn(audio: File, conversationId: String?): TurnResult {
        val boundary = "----canopyvoice" + UUID.randomUUID().toString().replace("-", "")
        val c = open("/v1/turn/audio", contentType = "multipart/form-data; boundary=$boundary")
        c.outputStream.use { os ->
            fun field(name: String, value: String) {
                os.write("--$boundary\r\nContent-Disposition: form-data; name=\"$name\"\r\n\r\n$value\r\n".toByteArray())
            }
            if (conversationId != null) field("conversation_id", conversationId)
            field("reply", "wav")
            os.write(("--$boundary\r\nContent-Disposition: form-data; name=\"audio\"; filename=\"turn.m4a\"\r\n" +
                "Content-Type: audio/mp4\r\n\r\n").toByteArray())
            audio.inputStream().use { it.copyTo(os) }
            os.write("\r\n--$boundary--\r\n".toByteArray())
        }
        if (c.responseCode == 422) throw VoiceError("Didn't catch that")
        check(c)
        val ct = c.contentType.orEmpty()
        if (ct.startsWith("audio/")) {
            fun h(name: String) = c.getHeaderField(name)?.let { URLDecoder.decode(it, "UTF-8") }.orEmpty()
            val wav = c.inputStream.use { it.readBytes() }
            return TurnResult(h("X-Transcript"), h("X-Reply-Text"), h("X-Conversation-Id"), null, wav)
        }
        // JSON comes back when the reply is empty or the server has no TTS.
        return parse(c.inputStream.bufferedReader().readText())
    }

    fun textTurn(text: String, conversationId: String?): TurnResult {
        val c = open("/v1/turn", contentType = "application/json")
        val body = JSONObject().put("text", text).put("speak", true)
        if (conversationId != null) body.put("conversation_id", conversationId)
        c.outputStream.use { it.write(body.toString().toByteArray()) }
        check(c)
        return parse(c.inputStream.bufferedReader().readText(), text)
    }

    private fun parse(raw: String, said: String = ""): TurnResult {
        val j = JSONObject(raw)
        val audio = j.optString("audio_b64", "")
        val held = if (j.isNull("held")) null else j.optString("held").ifEmpty { null }
        return TurnResult(
            transcript = j.optString("transcript", said),
            reply = j.optString("reply", ""),
            conversationId = j.optString("conversation_id", ""),
            held = held,
            wav = if (audio.isNotEmpty()) Base64.getDecoder().decode(audio) else null,
            speaker = j.optString("speaker", ""),
        )
    }
}
