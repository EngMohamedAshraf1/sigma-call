package com.sigmabridge.call.viewmodel

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import com.sigmabridge.call.BuildConfig
import com.sigmabridge.call.audio.AudioPlayback
import com.sigmabridge.call.audio.MicCapture
import com.sigmabridge.call.audio.MicState
import com.sigmabridge.call.gemini.CallState
import com.sigmabridge.call.gemini.GeminiLiveClient
import com.sigmabridge.call.storage.ApiKeyReadResult
import com.sigmabridge.call.storage.ApiKeyStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

private const val TAG = "SigmaCall"

/**
 * Architecture audit pass (see project README): local, RMS-based speech
 * detection and locally-triggered barge-in were removed here. Gemini Live
 * runs its own server-side automatic activity detection by default and
 * sends serverContent.interrupted=true when it decides to stop generating
 * — that signal, alone, is what drives interruption now. This class no
 * longer tries to guess when the user started speaking; it just streams
 * the mic continuously and reacts to what the server says.
 */
class CallViewModel(application: Application) : AndroidViewModel(application) {

    private val apiKeyStore = ApiKeyStore(application)

    private val _state = MutableStateFlow<CallState>(CallState.Disconnected)
    val state: StateFlow<CallState> = _state.asStateFlow()

    private val _keyConfigured = MutableStateFlow(apiKeyStore.isConfigured())
    val keyConfigured: StateFlow<Boolean> = _keyConfigured.asStateFlow()

    private val _micState = MutableStateFlow<MicState>(MicState.Idle)
    val micState: StateFlow<MicState> = _micState.asStateFlow()

    @Volatile private var client: GeminiLiveClient? = null
    private var micCapture: MicCapture? = null
    private var audioPlayback: AudioPlayback? = null
    private var micPermissionGranted = false

    // Monotonically increasing generation id. Bumped ONLY in response to
    // Gemini's own serverContent.interrupted=true (see onServerInterrupted
    // below) — never locally. Written from the main thread (that's the
    // only place it's bumped now), read from the OkHttp callback thread
    // via currentGenerationId() — @Volatile for that cross-thread read.
    @Volatile private var generationId = 0

    /** Call when returning to the main screen (e.g. after visiting Settings). */
    fun refreshKeyConfigured() {
        _keyConfigured.value = apiKeyStore.isConfigured()
    }

    /**
     * Called once from MainActivity.onCreate with the current OS grant
     * state. Silent — no logging, no UI/error state change — this just
     * primes the flag so we don't unnecessarily re-prompt on every launch.
     */
    fun setInitialMicPermissionState(granted: Boolean) {
        micPermissionGranted = granted
    }

    /** Called from the runtime permission request result (an actual user prompt/response). */
    fun onMicPermissionResult(granted: Boolean) {
        micPermissionGranted = granted
        if (granted) {
            Log.i(TAG, "CALL_MIC_PERMISSION_GRANTED")
            // If we're already connected and were waiting on permission, start now.
            if (_state.value is CallState.Connected && micCapture == null) {
                startMicCapture()
            }
        } else {
            Log.i(TAG, "CALL_MIC_PERMISSION_DENIED")
            _micState.value = MicState.Error("Microphone permission is required.")
        }
    }

    fun start() {
        if (_state.value is CallState.Connecting || _state.value is CallState.Connected) return

        val apiKey = when (val result = apiKeyStore.readResult()) {
            is ApiKeyReadResult.Success -> result.apiKey
            is ApiKeyReadResult.NotConfigured -> {
                _state.value = CallState.Error("Please configure a Gemini API key in Settings.")
                return
            }
            is ApiKeyReadResult.Error -> {
                _state.value = CallState.Error(result.message)
                return
            }
        }

        _state.value = CallState.Connecting
        generationId = 0

        val newClient = GeminiLiveClient(
            apiKey = apiKey,
            model = BuildConfig.GEMINI_LIVE_MODEL,
        )
        client = newClient

        newClient.connect(object : GeminiLiveClient.Listener {
            override fun onSetupComplete() {
                // Phase 1A connection flow itself is unchanged. Microphone
                // capture is only ever attempted after this point — never
                // before setupComplete — per Phase 1B's lifecycle requirement.
                _state.value = CallState.Connected
                if (micPermissionGranted) {
                    startMicCapture()
                } else {
                    _micState.value = MicState.PermissionRequired
                }
                // Playback needs no permission — start it here too so we're
                // ready the moment Gemini's first audio chunk arrives.
                startAudioPlayback()
            }

            override fun onAudioChunk(pcm: ByteArray, generationId: Int) {
                // Hand decoded PCM straight to AudioPlayback's bounded
                // queue, in the order received. Runs on the main thread
                // (posted by GeminiLiveClient) but enqueue() is fast and
                // non-blocking. The generationId was stamped by
                // GeminiLiveClient at decode time (not now) — AudioPlayback
                // rejects it if it doesn't match what's currently accepted,
                // so a chunk decoded before a real server-confirmed
                // interruption can never play after it.
                audioPlayback?.enqueue(pcm, generationId)
            }

            override fun currentGenerationId(): Int = generationId

            override fun onServerInterrupted() {
                // Gemini's own authoritative signal — the ONLY thing that
                // invalidates a generation / clears playback. See the
                // architecture audit in the README for why this replaced
                // the earlier local RMS-based trigger.
                val oldId = generationId
                Log.i(TAG, "CALL_AUDIO_GENERATION_INVALIDATED: id=$oldId reason=server_interrupted")
                generationId++
                Log.i(TAG, "CALL_AUDIO_GENERATION_STARTED: id=$generationId")
                Log.i(TAG, "CALL_BARGE_IN")
                audioPlayback?.interrupt(generationId)
            }

            override fun onError(message: String) {
                // WebSocket failure/error must stop the mic — this is the
                // Phase 1B.1 fix. No reconnect, no protocol change: just
                // tear down capture so it can't keep running after the
                // connection it was meant to feed is gone. Phase 1D: also
                // tear down playback for the same reason.
                stopMicCaptureDueToConnectionLoss(message)
                _state.value = CallState.Error(message)
            }

            override fun onClosed(code: Int, reason: String) {
                // Also stop the mic (and playback) here for an unexpected
                // close that isn't routed through onError. If STOP already
                // stopped them, micCapture is already null and this is a
                // no-op — the normal STOP path's Idle mic state is left alone.
                if (micCapture != null) {
                    stopMicCaptureDueToConnectionLoss("Connection closed (code=$code)")
                }
                if (_state.value !is CallState.Error) {
                    _state.value = CallState.Disconnected
                }
            }
        })
    }

    private fun startMicCapture() {
        if (micCapture != null) return
        Log.i(TAG, "CALL_AUDIO_CAPTURE_STARTING")

        val capture = MicCapture(getApplication())
        val started = capture.start(object : MicCapture.Listener {
            override fun onChunk(index: Int, pcm: ByteArray, maxAbsSample: Int, rms: Double) {
                // Diagnostic state only — actual per-chunk Logcat lines are
                // emitted inside MicCapture (throttled) and inside
                // GeminiLiveClient.sendAudioChunk() (also throttled). The
                // mic streams continuously regardless of Gemini's playback
                // state — Google's guidance: realtime input "can be sent
                // continuously without interruption to model generation."
                // No local speech-activity decision happens here anymore —
                // the server's own VAD (enabled by default) owns that.
                _micState.value = MicState.Active
                client?.sendAudioChunk(index, pcm)
            }

            override fun onError(message: String) {
                _micState.value = MicState.Error(message)
                micCapture?.stop()
                micCapture = null
            }
        })

        if (started) {
            micCapture = capture
            _micState.value = MicState.Active
            Log.i(TAG, "CALL_AUDIO_CAPTURE_STARTED")
        } else {
            // MicCapture.start() already reported the specific reason via onError.
            micCapture = null
        }
    }

    private fun startAudioPlayback() {
        if (audioPlayback != null) return
        Log.i(TAG, "CALL_AUDIO_PLAYBACK_STARTING")

        val playback = AudioPlayback()
        val started = playback.start(object : AudioPlayback.Listener {
            override fun onError(message: String) {
                Log.e(TAG, "CALL_ERROR: audio playback error: $message")
                audioPlayback?.stop()
                audioPlayback = null
            }
        })

        if (started) {
            audioPlayback = playback
            Log.i(TAG, "CALL_AUDIO_PLAYBACK_STARTED")
        } else {
            // AudioPlayback.start() already reported the specific reason via onError.
            audioPlayback = null
        }
    }

    /**
     * Stops and releases the mic and audio playback in response to a
     * WebSocket failure or unexpected close — distinct from the user
     * pressing STOP (which uses MicState.Idle instead of Error). Safe to
     * call when neither was ever started or both were already stopped.
     */
    private fun stopMicCaptureDueToConnectionLoss(reason: String) {
        if (micCapture != null) {
            Log.i(TAG, "CALL_AUDIO_CAPTURE_STOPPING: reason=connection_lost")
        }
        micCapture?.stop()
        micCapture = null
        _micState.value = MicState.Error(reason)

        if (audioPlayback != null) {
            Log.i(TAG, "CALL_AUDIO_PLAYBACK_STOPPING: reason=connection_lost")
        }
        audioPlayback?.stop()
        audioPlayback = null
        generationId = 0
    }

    fun stop() {
        // Stop mic, then stop/release AudioTrack, THEN close the Gemini WebSocket.
        micCapture?.stop()
        micCapture = null
        _micState.value = MicState.Idle

        audioPlayback?.stop()
        audioPlayback = null
        generationId = 0

        client?.disconnect()
        client = null
        _state.value = CallState.Disconnected
    }

    override fun onCleared() {
        super.onCleared()
        micCapture?.stop()
        micCapture = null
        audioPlayback?.stop()
        audioPlayback = null
        client?.disconnect()
    }
}
