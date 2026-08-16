package com.sigmabridge.call.gemini

import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

private const val TAG = "SigmaCall"
private const val WS_HOST = "wss://generativelanguage.googleapis.com/ws/" +
    "google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
private const val SETUP_TIMEOUT_MS = 10_000L
private const val MAX_HEX_LOG_BYTES = 256 // avoid dumping hex for large (e.g. future audio) frames

/**
 * Thin wrapper around the raw Gemini Live "BidiGenerateContent" WebSocket
 * protocol (https://ai.google.dev/api/live).
 *
 * Phase 1A: open the socket, send BidiGenerateContentSetup, wait for
 * setupComplete. Phase 1C added sendAudioChunk() for outbound realtimeInput.
 * Phase 1D decodes inbound inlineData audio parts and forwards the raw PCM
 * via Listener.onAudioChunk() — actual playback lives in AudioPlayback,
 * driven from CallViewModel. Architecture audit pass: sendAudioChunk() now
 * uses realtimeInput.audio (the mediaChunks field is deprecated per
 * Google's current API reference), and the only signal treated as a
 * playback-invalidating interruption is serverContent.interrupted=true —
 * the server's own authoritative signal — not a local heuristic.
 */
class GeminiLiveClient(
    private val apiKey: String,
    private val model: String,
) {
    interface Listener {
        fun onSetupComplete()
        fun onServerMessage(raw: String) {}
        fun onAudioChunk(pcm: ByteArray, generationId: Int) {}
        /**
         * Queried synchronously, on whichever thread is decoding an audio
         * chunk, at the moment of decode — NOT after the cross-thread hop
         * to onAudioChunk(). This lets a late chunk (already in flight when
         * a real server-side interruption bumps the generation) get
         * correctly stamped with the OLD id, since the stamp is taken
         * before the bump can apply. Default 0 for callers that don't care
         * about generations.
         */
        fun currentGenerationId(): Int = 0
        /**
         * Fires only for serverContent.interrupted=true — Gemini's own
         * authoritative signal that it stopped generating because the user
         * started speaking (server-side automatic activity detection,
         * default ActivityHandling.START_OF_ACTIVITY_INTERRUPTS). This is
         * the ONLY thing that should ever invalidate/clear playback —
         * see the Phase 1 architecture audit for why a local heuristic
         * trigger was removed.
         */
        fun onServerInterrupted() {}
        fun onError(message: String)
        fun onClosed(code: Int, reason: String)
    }

    private val client = OkHttpClient.Builder()
        .readTimeout(0, TimeUnit.MILLISECONDS) // long-lived streaming socket
        .build()

    private val mainHandler = Handler(Looper.getMainLooper())

    // @Volatile: sendAudioChunk() is now called from the mic capture thread,
    // in addition to the existing OkHttp callback thread and the main
    // thread (connect()/disconnect()) — these need cross-thread visibility.
    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var setupAcknowledged = false
    @Volatile private var audioStreamingStarted = false
    @Volatile private var audioChunksReceivedCount = 0

    private var setupTimeoutRunnable: Runnable? = null
    private var listener: Listener? = null

    fun connect(listener: Listener) {
        this.listener = listener
        setupAcknowledged = false
        audioStreamingStarted = false
        audioChunksReceivedCount = 0

        Log.i(TAG, "CALL_START")

        val request = Request.Builder()
            .url(WS_HOST)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .build()

        webSocket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                // Literal first line: proves the callback itself fired,
                // before any of our own logic (which is wrapped below) runs.
                Log.i(TAG, "CALL_WS_CALLBACK_ON_OPEN")
                // Safety net: nothing below should throw uncaught, but an
                // exception escaping an OkHttp callback thread kills the
                // whole process ("keeps stopping") with no chance to
                // surface an error to the UI. Guarantee that can't happen.
                try {
                    Log.i(TAG, "CALL_WS_OPEN")
                    val sent = sendSetupMessage(webSocket)
                    if (sent) {
                        armSetupTimeout()
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "CALL_ERROR: unexpected failure in onOpen: ${t.javaClass.simpleName}: ${t.message}", t)
                    mainHandler.post {
                        listener.onError("Unexpected error after connecting: ${t.message ?: t.javaClass.simpleName}")
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                // Literal first line: proves OkHttp delivered an inbound
                // TEXT frame at all, before any parsing can fail or branch.
                Log.i(TAG, "CALL_WS_CALLBACK_ON_MESSAGE: length=${text.length}")
                handleServerMessage(text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                // OkHttp delivers binary frames through this separate
                // overload. This Gemini Live endpoint sends its JSON
                // protocol messages (setupComplete, error, etc.) as BINARY
                // frames, not TEXT — confirmed via hex dump. So: decode as
                // UTF-8 and route through the exact same handler the TEXT
                // path uses below. No separate binary parser, and binary
                // is NOT assumed to mean audio.
                Log.i(TAG, "CALL_WS_CALLBACK_ON_MESSAGE_BINARY: bytes=${bytes.size}")
                if (bytes.size <= MAX_HEX_LOG_BYTES) {
                    Log.i(TAG, "CALL_WS_BINARY_FRAME: bytes=${bytes.size} hex=${bytes.hex()}")
                } else {
                    // Deliberately not hex-dumping large frames (e.g. a
                    // future audio payload) — noisy and a data exposure risk.
                    Log.i(TAG, "CALL_WS_BINARY_FRAME: bytes=${bytes.size} (hex omitted, frame too large)")
                }
                handleServerMessage(bytes.utf8())
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // Literal first line.
                Log.e(TAG, "CALL_WS_CALLBACK_ON_FAILURE: exception=${t.javaClass.simpleName} message=${t.message}")
                Log.e(TAG, "CALL_WS_FAILURE: exception=${t.javaClass.simpleName} message=${t.message}")
                clearSetupTimeout()
                mainHandler.post { listener.onError(t.message ?: "Connection failed") }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                // Literal first line.
                Log.i(TAG, "CALL_WS_CALLBACK_ON_CLOSING: code=$code reason=$reason")
                Log.i(TAG, "CALL_WS_CLOSING: code=$code reason=$reason")
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                // Literal first line.
                Log.i(TAG, "CALL_WS_CALLBACK_ON_CLOSED: code=$code reason=$reason")
                Log.i(TAG, "CALL_WS_CLOSED: code=$code reason=$reason")
                clearSetupTimeout()
                mainHandler.post { listener.onClosed(code, reason) }
            }
        })
    }

    fun disconnect() {
        clearSetupTimeout()
        webSocket?.close(1000, "client_stop")
        webSocket = null
        Log.i(TAG, "CALL_STOP")
    }

    /**
     * Builds and sends the BidiGenerateContentSetup frame.
     * Returns true only if construction, serialization, and the send() call
     * all completed without throwing. Never throws — any failure is caught,
     * logged (safely — the setup JSON contains no API key), and surfaced to
     * the listener instead of propagating out of the OkHttp callback thread.
     */
    private fun sendSetupMessage(webSocket: WebSocket): Boolean {
        return try {
            // BidiGenerateContentSetup — must be the first message on the socket.
            // Phase 1A asks for a plain audio response with no system persona
            // beyond a minimal instruction; translation config comes later.
            // responseModalities is built as an explicit JSONArray rather than
            // relying on org.json to infer the right overload for a Kotlin List.
            val setup = JSONObject().apply {
                put("setup", JSONObject().apply {
                    put("model", model)
                    put("generationConfig", JSONObject().apply {
                        put("responseModalities", JSONArray().put("AUDIO"))
                    })
                })
            }
            val json = setup.toString()
            Log.i(TAG, "CALL_SETUP_JSON: $json")

            val enqueued = webSocket.send(json)
            Log.i(TAG, "CALL_SETUP_SENT: enqueued=$enqueued")

            if (!enqueued) {
                mainHandler.post { listener?.onError("Setup message could not be enqueued") }
            }
            enqueued
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: setup send failed: ${t.javaClass.simpleName}: ${t.message}", t)
            mainHandler.post {
                listener?.onError("Setup send failed: ${t.message ?: t.javaClass.simpleName}")
            }
            false
        }
    }

    /**
     * Sends one captured PCM16/16kHz/mono chunk as a realtimeInput frame.
     * Called from the mic capture thread — must not block it meaningfully;
     * this just builds a small JSON string and calls OkHttp's send(), which
     * enqueues the frame and returns without waiting on network I/O. No
     * additional queue is introduced here: exactly one chunk in, at most
     * one send() call out, nothing buffered on top of what OkHttp already
     * does internally.
     *
     * If the socket isn't ready yet (e.g. a chunk arriving right at a
     * start/stop boundary), the chunk is silently dropped — that is not a
     * connection failure and must not be reported as one. A real send
     * failure IS surfaced via the same listener.onError() the rest of this
     * class already uses, so Phase 1B.1's existing mic-stop-on-connection-
     * loss handling applies automatically — no new lifecycle logic needed
     * here.
     */
    fun sendAudioChunk(index: Int, pcm: ByteArray) {
        val ws = webSocket
        if (ws == null || !setupAcknowledged) {
            // Not connected / setup not complete yet — safe drop, not a failure.
            return
        }

        try {
            if (!audioStreamingStarted) {
                audioStreamingStarted = true
                Log.i(TAG, "CALL_AUDIO_STREAMING_STARTED")
            }

            val base64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
            // realtimeInput.audio, not the deprecated realtimeInput.mediaChunks[]
            // (Google's API reference: "DEPRECATED: Use one of audio, video,
            // or text instead." — confirmed via the current live docs during
            // the Phase 1 architecture audit).
            val message = JSONObject().apply {
                put("realtimeInput", JSONObject().apply {
                    put("audio", JSONObject().apply {
                        put("mimeType", "audio/pcm;rate=16000")
                        put("data", base64)
                    })
                })
            }

            val enqueued = ws.send(message.toString())

            // Never log raw PCM/base64/audio contents — index and byte
            // count only, throttled to match MicCapture's own cadence.
            if (index % 10 == 0) {
                Log.i(TAG, "CALL_AUDIO_CHUNK_SENT: index=$index bytes=${pcm.size} enqueued=$enqueued")
            }

            if (!enqueued) {
                // OkHttp returning false here means the socket is already
                // closing/closed — a real connection problem, not a normal
                // not-ready-yet race, so this does surface as an error.
                Log.e(TAG, "CALL_ERROR: audio send not enqueued (socket closing/closed)")
                mainHandler.post { listener?.onError("Audio send failed: connection unavailable") }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: audio send failed: ${t.javaClass.simpleName}: ${t.message}")
            mainHandler.post {
                listener?.onError("Audio send failed: ${t.message ?: t.javaClass.simpleName}")
            }
        }
    }

    /**
     * Diagnostic pass only: identifies what the server actually sends back,
     * without changing setup/timeout behavior. Never throws — any parse
     * failure is caught and logged instead of propagating out of the OkHttp
     * callback thread.
     */
    private fun handleServerMessage(text: String) {
        listener?.let { mainHandler.post { it.onServerMessage(text) } }

        val json: JSONObject
        val topLevelKeys: List<String>
        try {
            json = JSONObject(text)
            topLevelKeys = json.keys().asSequence().toList()
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_WS_MESSAGE_PARSE_ERROR: ${t.javaClass.simpleName}: ${t.message}")
            return
        }

        // Never log raw values — no audio, no user content, no key — only
        // the top-level key names.
        Log.i(TAG, "CALL_WS_MESSAGE_KEYS: ${topLevelKeys.joinToString(",")}")

        try {
            when {
                json.has("setupComplete") -> {
                    Log.i(TAG, "CALL_WS_SETUP_COMPLETE")
                    if (!setupAcknowledged) {
                        setupAcknowledged = true
                        clearSetupTimeout()
                        Log.i(TAG, "CALL_CONNECTED")
                        mainHandler.post { listener?.onSetupComplete() }
                    }
                }
                json.has("error") -> {
                    val error = json.optJSONObject("error")
                    val code = error?.opt("code")
                    val status = error?.optString("status")
                    val message = error?.optString("message")
                    Log.e(TAG, "CALL_WS_SERVER_ERROR: code=$code status=$status message=$message")
                }
                json.has("serverContent") -> {
                    Log.i(TAG, "CALL_WS_SERVER_CONTENT")
                    logServerContentDiagnostics(json.optJSONObject("serverContent"))
                }
                json.has("goAway") -> {
                    Log.i(TAG, "CALL_WS_GO_AWAY")
                }
                json.has("toolCall") -> {
                    Log.i(TAG, "CALL_WS_TOOL_CALL")
                }
                json.has("toolCallCancellation") -> {
                    Log.i(TAG, "CALL_WS_TOOL_CALL_CANCELLATION")
                }
                json.has("usageMetadata") -> {
                    Log.i(TAG, "CALL_WS_USAGE_METADATA")
                }
                else -> {
                    Log.i(TAG, "CALL_WS_UNKNOWN_MESSAGE: keys=${topLevelKeys.joinToString(",")}")
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_WS_MESSAGE_PARSE_ERROR: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Inspects serverContent.modelTurn.parts for diagnostic purposes only —
     * logs each part's type and a safe size figure (text length, or an
     * approximate byte count for inline base64 data), never the actual
     * content. This is Phase 1C: we want to see that Gemini responds to
     * audio input, not to play or transcribe it yet.
     */
    private fun logServerContentDiagnostics(serverContent: JSONObject?) {
        if (serverContent == null) return
        try {
            val parts = serverContent.optJSONObject("modelTurn")?.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    when {
                        part.has("text") -> {
                            Log.i(TAG, "CALL_WS_MODEL_TURN_PART: type=text length=${part.optString("text").length}")
                        }
                        part.has("inlineData") -> {
                            val inline = part.optJSONObject("inlineData")
                            val mimeType = inline?.optString("mimeType")
                            val base64Data = inline?.optString("data")
                            // Base64 char count, not raw bytes — approximate only, never the data itself.
                            val approxBytes = ((base64Data?.length ?: 0) * 3) / 4
                            Log.i(TAG, "CALL_WS_MODEL_TURN_PART: type=inlineData mimeType=$mimeType approxBytes=$approxBytes")

                            if (mimeType != null && mimeType.startsWith("audio/") && !base64Data.isNullOrEmpty()) {
                                decodeAndForwardAudioChunk(mimeType, base64Data)
                            }
                        }
                        else -> {
                            val partKeys = part.keys().asSequence().toList()
                            Log.i(TAG, "CALL_WS_MODEL_TURN_PART: type=unknown keys=${partKeys.joinToString(",")}")
                        }
                    }
                }
            }
            if (serverContent.optBoolean("interrupted", false)) {
                // This is Gemini's own authoritative interruption signal —
                // per the architecture audit, the ONLY thing that should
                // ever invalidate/clear playback. See onServerInterrupted() doc.
                Log.i(TAG, "CALL_WS_SERVER_INTERRUPTED")
                mainHandler.post { listener?.onServerInterrupted() }
            }
            // Informational only, per Google's own best-practices doc
            // ("Handle generationComplete signals... so your application
            // can update its UI"). Deliberately does NOT invalidate a
            // generation or clear playback — a normal (non-interrupted)
            // turnComplete/generationComplete has no stale audio to guard
            // against, and an interrupted turn is already handled above via
            // the `interrupted` field, which always precedes it per the API
            // reference ("interrupted > turn_complete").
            val turnComplete = serverContent.optBoolean("turnComplete", false)
            val generationComplete = serverContent.optBoolean("generationComplete", false)
            if (turnComplete || generationComplete) {
                Log.i(TAG, "CALL_WS_TURN_COMPLETE")
            }
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_WS_MESSAGE_PARSE_ERROR: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * Decodes one inline audio chunk (base64 -> raw PCM bytes) and forwards
     * it to the listener, in the order it arrived — never reordered, never
     * buffered here. Only the decode happens; no resampling, no format
     * conversion. Sample rate is parsed from the mimeType (e.g.
     * "audio/pcm;rate=24000") for the log line only — the raw bytes
     * themselves are passed through unchanged regardless.
     *
     * The generation id is stamped HERE, synchronously, on this thread —
     * not inside the mainHandler.post below. See Listener.currentGenerationId()
     * doc for why that ordering matters for correctly discarding late audio
     * after a barge-in.
     */
    private fun decodeAndForwardAudioChunk(mimeType: String, base64Data: String) {
        try {
            val pcm = Base64.decode(base64Data, Base64.NO_WRAP)
            val sampleRate = Regex("rate=(\\d+)").find(mimeType)?.groupValues?.get(1) ?: "24000"

            audioChunksReceivedCount++
            if (audioChunksReceivedCount % 10 == 0) {
                Log.i(TAG, "CALL_AUDIO_CHUNK_RECEIVED: bytes=${pcm.size} sampleRate=$sampleRate")
            }

            val generationId = listener?.currentGenerationId() ?: 0
            mainHandler.post { listener?.onAudioChunk(pcm, generationId) }
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: audio chunk decode failed: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun armSetupTimeout() {
        val runnable = Runnable {
            if (!setupAcknowledged) {
                Log.e(TAG, "CALL_ERROR: setup timed out")
                listener?.onError("Timed out waiting for Gemini setup to complete")
                disconnect()
            }
        }
        setupTimeoutRunnable = runnable
        mainHandler.postDelayed(runnable, SETUP_TIMEOUT_MS)
    }

    private fun clearSetupTimeout() {
        setupTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        setupTimeoutRunnable = null
    }
}
