package com.sigmabridge.call.audio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log

private const val TAG = "SigmaCall"
private const val SAMPLE_RATE_HZ = 24000
private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_OUT_MONO
private const val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT
private const val LOG_EVERY_N_CHUNKS = 10

// 24kHz mono PCM16 = 48000 bytes/sec = 48 bytes/ms.
private const val BYTES_PER_MS = (SAMPLE_RATE_HZ * 2) / 1000.0

// Diagnostic-only threshold — logged as a warning if crossed, but NEVER
// used to drop audio. A real observed Gemini frame was 46080 bytes
// (~960ms) in one burst; network delivery is bursty by nature and the
// buffer is expected to rise and fall with it. This just flags "buffer is
// unusually deep" for visibility, e.g. if playback is falling behind for
// some other reason.
private const val BUFFER_MONITOR_THRESHOLD_MS = 5000.0

/**
 * PCM16/24kHz/mono playback via AudioTrack in MODE_STREAM.
 *
 * Chunks are handed in via enqueue() (called from CallViewModel, off the
 * WebSocket callback thread — see GeminiLiveClient's docs) and pushed onto
 * an unbounded-by-normal-operation queue; a single dedicated playback
 * thread ("the playback writer") drains it strictly in order and is the
 * ONLY thing that calls AudioTrack.write() — enqueue() never writes
 * directly and never blocks the caller.
 *
 * IMPORTANT: normal response audio is never dropped for capacity reasons.
 * Network delivery is bursty (a single real Gemini frame observed at
 * 46080 bytes ≈ 960ms arriving in one WebSocket message) — the buffer is
 * *expected* to rise well above any short fixed window and then drain as
 * AudioTrack consumes it in realtime. A previous version enforced a 400ms
 * hard cap with oldest-first eviction; that was the actual cause of
 * accelerated/missing-word playback (confirmed via device Logcat showing
 * CALL_AUDIO_PLAYBACK_DROP: reason=overflow firing hundreds of times per
 * response) and has been removed entirely. The only things that ever
 * discard queued/buffered audio now are: interrupt() (a real,
 * server-confirmed serverContent.interrupted=true), and stop() (call end
 * or connection loss) — never a capacity check.
 */
class AudioPlayback {

    interface Listener {
        fun onError(message: String)
    }

    private var audioTrack: AudioTrack? = null
    private var playbackThread: Thread? = null
    private var listener: Listener? = null

    // Guards queue + queuedBytes together — both the enqueue side (called
    // from the main thread) and the playback-writer side (its own thread)
    // touch these.
    private val queueLock = Any()
    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var acceptedChunkCount = 0

    @Volatile private var running = false
    @Volatile private var acceptedGenerationId = 0

    /**
     * Starts the playback writer thread and AudioTrack. Returns true only
     * if AudioTrack was constructed, initialized, and play() succeeded.
     * Never throws — every failure path calls listener.onError() and
     * returns false instead.
     */
    fun start(listener: Listener): Boolean {
        val minBufferSize = AudioTrack.getMinBufferSize(SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_ENCODING)
        if (minBufferSize == AudioTrack.ERROR || minBufferSize == AudioTrack.ERROR_BAD_VALUE) {
            Log.e(TAG, "CALL_ERROR: unsupported AudioTrack configuration (24kHz/mono/PCM16)")
            listener.onError("Audio playback configuration not supported on this device")
            return false
        }
        // AudioTrack's own internal hardware buffer — separate from our
        // app-level queue below. Comfortably larger than a few of the
        // observed ~1920-byte chunks.
        val bufferSizeBytes = maxOf(minBufferSize, 1920 * 4)

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE_HZ)
                        .setChannelMask(CHANNEL_CONFIG)
                        .setEncoding(AUDIO_ENCODING)
                        .build(),
                )
                .setBufferSizeInBytes(bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: AudioTrack construction failed: ${t.javaClass.simpleName}: ${t.message}")
            listener.onError("Could not initialize audio playback")
            return false
        }

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            Log.e(TAG, "CALL_ERROR: AudioTrack not initialized, state=${track.state}")
            track.release()
            listener.onError("Could not initialize audio playback")
            return false
        }

        try {
            track.play()
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: AudioTrack.play() failed: ${t.javaClass.simpleName}: ${t.message}")
            track.release()
            listener.onError("Could not start audio playback")
            return false
        }

        audioTrack = track
        this.listener = listener
        synchronized(queueLock) {
            queue.clear()
            queuedBytes = 0
            acceptedChunkCount = 0
        }
        acceptedGenerationId = 0
        running = true

        val thread = Thread({ playbackLoop(track, listener) }, "SigmaCallAudioPlayback")
        thread.priority = Thread.MAX_PRIORITY
        playbackThread = thread
        thread.start()

        return true
    }

    /**
     * Enqueues one decoded PCM chunk for playback, in the exact order
     * received — never reordered, never split. Rejected outright if
     * generationId doesn't match what's currently accepted — a chunk
     * decoded before a real (server-confirmed) interruption must never
     * play after it, however late it arrives. This is still the only
     * reason a normal chunk is ever dropped here. Never blocks the caller
     * and never evicts for capacity — see the class doc for why.
     */
    fun enqueue(pcm: ByteArray, generationId: Int) {
        if (!running) return

        if (generationId != acceptedGenerationId) {
            Log.i(TAG, "CALL_AUDIO_PLAYBACK_DROP: reason=stale_generation bytes=${pcm.size}")
            return
        }

        var shouldLogBufferDepth = false
        var loggedQueuedBytes = 0

        synchronized(queueLock) {
            queue.addLast(pcm)
            queuedBytes += pcm.size
            acceptedChunkCount++
            if (acceptedChunkCount % LOG_EVERY_N_CHUNKS == 0) {
                shouldLogBufferDepth = true
                loggedQueuedBytes = queuedBytes
            }
        }

        if (shouldLogBufferDepth) {
            val queuedMs = (loggedQueuedBytes / BYTES_PER_MS).toInt()
            Log.i(TAG, "CALL_AUDIO_PLAYBACK_BUFFER: queuedBytes=$loggedQueuedBytes queuedMs=$queuedMs")
            if (queuedMs > BUFFER_MONITOR_THRESHOLD_MS) {
                // Visibility only — NOT a trigger to drop anything. A
                // healthy burst-then-drain pattern can legitimately cross
                // this; it's here so a genuinely stuck/falling-behind
                // playback writer would be noticeable in Logcat.
                Log.i(TAG, "CALL_AUDIO_PLAYBACK_BUFFER: queuedMs=$queuedMs exceeds monitor threshold (informational only)")
            }
        }
    }

    private fun playbackLoop(track: AudioTrack, listener: Listener) {
        var index = 0
        try {
            while (running) {
                val chunk = synchronized(queueLock) {
                    val head = queue.removeFirstOrNull()
                    if (head != null) queuedBytes -= head.size
                    head
                }

                if (chunk == null) {
                    Thread.sleep(20)
                    continue
                }

                try {
                    // Explicit WRITE_BLOCKING: this is the sole writer
                    // thread, and blocking here — never on the caller of
                    // enqueue() — is exactly the intended backpressure
                    // point between "data arrived" and "hardware can
                    // accept more".
                    val written = track.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Log.e(TAG, "CALL_ERROR: AudioTrack.write() returned $written")
                        listener.onError("Audio playback write failed")
                        break
                    }
                    if (index % LOG_EVERY_N_CHUNKS == 0) {
                        Log.i(TAG, "CALL_AUDIO_CHUNK_PLAYED: bytes=${chunk.size}")
                    }
                    index++
                } catch (t: Throwable) {
                    Log.e(TAG, "CALL_ERROR: AudioTrack.write() failed: ${t.javaClass.simpleName}: ${t.message}")
                    listener.onError("Audio playback failed unexpectedly")
                    break
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: playback loop failed: ${t.javaClass.simpleName}: ${t.message}")
            listener.onError("Audio playback stopped unexpectedly")
        }
    }

    /**
     * Clears all queued/unplayed audio, stops whatever's currently
     * buffered in AudioTrack immediately, and adopts newGenerationId as
     * the only id accepted from now on — but keeps the AudioTrack itself
     * alive and usable for the next response. This is deliberately NOT
     * stop()/release(): that's the permanent teardown for call STOP; this
     * is a pause-flush-resume so the same session can keep playing
     * Gemini's next turn without reconstructing anything.
     *
     * Called ONLY in response to serverContent.interrupted=true (see
     * CallViewModel.onServerInterrupted()) — this and stop() are the only
     * two places normal audio is ever discarded.
     *
     * Thread-safe / callable from any thread. queue access is lock-guarded;
     * AudioTrack.pause()/flush()/play() from a different thread than the
     * writer is exactly Android's documented mechanism for interrupting a
     * MODE_STREAM AudioTrack — a write() blocked in the writer thread will
     * unblock rather than race.
     */
    fun interrupt(newGenerationId: Int) {
        synchronized(queueLock) {
            queue.clear()
            queuedBytes = 0
        }
        acceptedGenerationId = newGenerationId
        Log.i(TAG, "CALL_PLAYBACK_QUEUE_CLEARED")

        val track = audioTrack
        if (track != null) {
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.pause()
                }
                // flush() discards audio already written to AudioTrack's
                // internal buffer but not yet presented — this is what
                // stops the *currently playing* sound immediately, as
                // opposed to just preventing future chunks from queueing.
                track.flush()
                if (track.playState != AudioTrack.PLAYSTATE_PLAYING) {
                    track.play()
                }
                Log.i(TAG, "CALL_PLAYBACK_INTERRUPTED")
            } catch (t: Throwable) {
                Log.e(TAG, "CALL_ERROR: AudioTrack interrupt failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    /**
     * Stops playback and releases AudioTrack. Safe to call multiple times
     * (including when playback never successfully started). Never throws.
     * No further chunks are played after this returns — enqueue() becomes
     * a no-op once running is false.
     */
    fun stop() {
        running = false
        synchronized(queueLock) {
            queue.clear()
            queuedBytes = 0
        }
        playbackThread?.let { thread ->
            try {
                thread.join(500)
            } catch (_: InterruptedException) {
                // Best-effort join — fall through to release regardless.
            }
        }
        playbackThread = null

        audioTrack?.let { track ->
            try {
                if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                    track.stop()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "CALL_ERROR: AudioTrack.stop() failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            try {
                track.release()
            } catch (t: Throwable) {
                Log.e(TAG, "CALL_ERROR: AudioTrack.release() failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        audioTrack = null
        listener = null
    }
}
