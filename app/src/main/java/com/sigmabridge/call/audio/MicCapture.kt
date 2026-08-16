package com.sigmabridge.call.audio

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.abs
import kotlin.math.sqrt

private const val TAG = "SigmaCall"
private const val SAMPLE_RATE_HZ = 16000
private const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
private const val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT
private const val TARGET_CHUNK_BYTES = 640 // 20ms at 16kHz mono PCM16 — see doc below for the math
private const val LOG_EVERY_N_CHUNKS = 10

/**
 * Phase 1B: microphone capture. Phase 1C: the captured PCM bytes are also
 * handed to the listener so CallViewModel can forward them to Gemini.
 *
 * Proves AudioRecord can open at 16kHz/mono/PCM16 and produce ~20ms chunks
 * (Phase 1 architecture audit: Google's Live API best-practices doc
 * specifies 20–40ms chunks for low latency; the original 3200-byte/100ms
 * chunk size was 5x too large — 640 bytes = 16000 samples/sec * 2 bytes *
 * 0.02s). Computes only non-content diagnostics (byte count, peak sample,
 * RMS) for logging — never logs raw PCM. The chunk handed to the listener
 * is the exact bytes AudioRecord produced, unmodified.
 */
class MicCapture(private val context: Context) {

    interface Listener {
        fun onChunk(index: Int, pcm: ByteArray, maxAbsSample: Int, rms: Double)
        fun onError(message: String)
    }

    private var audioRecord: AudioRecord? = null
    private var captureThread: Thread? = null

    @Volatile
    private var running = false

    /**
     * Starts capture. Returns true only if AudioRecord was constructed,
     * initialized, and startRecording() succeeded. Never throws — every
     * failure path calls listener.onError() with a safe message and
     * returns false instead.
     */
    fun start(listener: Listener): Boolean {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            listener.onError("Microphone permission is required.")
            return false
        }

        val minBufferSize = AudioRecord.getMinBufferSize(SAMPLE_RATE_HZ, CHANNEL_CONFIG, AUDIO_ENCODING)
        if (minBufferSize == AudioRecord.ERROR || minBufferSize == AudioRecord.ERROR_BAD_VALUE) {
            Log.e(TAG, "CALL_ERROR: unsupported AudioRecord configuration (16kHz/mono/PCM16)")
            listener.onError("Microphone configuration not supported on this device")
            return false
        }
        // Comfortably larger than one chunk so scheduling jitter doesn't
        // cause overruns — still a simple, single fixed buffer for this phase.
        val bufferSizeBytes = maxOf(minBufferSize, TARGET_CHUNK_BYTES * 2)

        val record = try {
            AudioRecord(
                MediaRecorder.AudioSource.MIC,
                SAMPLE_RATE_HZ,
                CHANNEL_CONFIG,
                AUDIO_ENCODING,
                bufferSizeBytes,
            )
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: AudioRecord construction failed: ${t.javaClass.simpleName}: ${t.message}")
            listener.onError("Could not initialize microphone")
            return false
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "CALL_ERROR: AudioRecord not initialized, state=${record.state}")
            record.release()
            listener.onError("Could not initialize microphone")
            return false
        }

        try {
            record.startRecording()
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: AudioRecord.startRecording() failed: ${t.javaClass.simpleName}: ${t.message}")
            record.release()
            listener.onError("Could not start microphone")
            return false
        }
        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            Log.e(TAG, "CALL_ERROR: AudioRecord did not enter recording state")
            record.release()
            listener.onError("Could not start microphone")
            return false
        }

        audioRecord = record
        running = true

        val thread = Thread({ captureLoop(record, listener) }, "SigmaCallMicCapture")
        thread.priority = Thread.MAX_PRIORITY
        captureThread = thread
        thread.start()

        return true
    }

    private fun captureLoop(record: AudioRecord, listener: Listener) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buffer = ByteArray(TARGET_CHUNK_BYTES)
        var index = 0

        try {
            while (running) {
                val read = record.read(buffer, 0, buffer.size)
                if (read <= 0) {
                    if (read < 0) {
                        // AudioRecord.ERROR / ERROR_BAD_VALUE / ERROR_INVALID_OPERATION / ERROR_DEAD_OBJECT
                        Log.e(TAG, "CALL_ERROR: AudioRecord.read() returned $read")
                    }
                    continue
                }

                // Diagnostics only — interpret pairs of bytes as little-endian
                // PCM16 samples (Android's native byte order for audio).
                // This never alters what gets sent below; it only reads it.
                var maxAbs = 0
                var sumSquares = 0.0
                var sampleCount = 0
                var i = 0
                while (i + 1 < read) {
                    val lo = buffer[i].toInt() and 0xFF
                    val hi = buffer[i + 1].toInt()
                    val sample = ((hi shl 8) or lo).toShort().toInt()
                    val magnitude = abs(sample)
                    if (magnitude > maxAbs) maxAbs = magnitude
                    sumSquares += sample.toDouble() * sample.toDouble()
                    sampleCount++
                    i += 2
                }
                val rms = if (sampleCount > 0) sqrt(sumSquares / sampleCount) else 0.0

                // Exact captured bytes, unmodified — copyOf(read) both trims
                // to the actual bytes read and gives the listener its own
                // array, safe from this buffer being reused next iteration.
                val chunk = buffer.copyOf(read)

                // Never log raw samples/PCM — only aggregate, non-content
                // diagnostics, and only every Nth chunk to avoid flooding Logcat.
                if (index % LOG_EVERY_N_CHUNKS == 0) {
                    Log.i(
                        TAG,
                        "CALL_AUDIO_CHUNK: index=$index bytes=$read max=$maxAbs rms=${"%.1f".format(rms)}",
                    )
                }
                listener.onChunk(index, chunk, maxAbs, rms)
                index++
            }
        } catch (t: Throwable) {
            Log.e(TAG, "CALL_ERROR: capture loop failed: ${t.javaClass.simpleName}: ${t.message}")
            listener.onError("Microphone capture stopped unexpectedly")
        }
    }

    /**
     * Stops capture and releases AudioRecord. Safe to call multiple times
     * (including when capture never successfully started). Never throws.
     */
    fun stop() {
        running = false
        captureThread?.let { thread ->
            try {
                thread.join(500)
            } catch (_: InterruptedException) {
                // Best-effort join — fall through to release regardless.
            }
        }
        captureThread = null

        audioRecord?.let { record ->
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    record.stop()
                }
            } catch (t: Throwable) {
                Log.e(TAG, "CALL_ERROR: AudioRecord.stop() failed: ${t.javaClass.simpleName}: ${t.message}")
            }
            try {
                record.release()
            } catch (t: Throwable) {
                Log.e(TAG, "CALL_ERROR: AudioRecord.release() failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        audioRecord = null
    }
}
