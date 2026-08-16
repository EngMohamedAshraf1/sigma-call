package com.sigmabridge.call.audio

/**
 * Phase 1B state machine for the microphone diagnostic path only. Nothing
 * here is sent to Gemini — this exists purely to prove capture works.
 */
sealed class MicState {
    data object Idle : MicState()
    data object PermissionRequired : MicState()
    data object Active : MicState()
    data class Error(val message: String) : MicState()
}
