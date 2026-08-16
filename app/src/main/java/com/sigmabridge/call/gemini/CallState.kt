package com.sigmabridge.call.gemini

/**
 * Phase 1A state machine. Only covers the WebSocket + setup handshake —
 * no microphone or audio states yet, those arrive in later phases.
 */
sealed class CallState {
    data object Disconnected : CallState()
    data object Connecting : CallState()
    data object Connected : CallState()
    data class Error(val message: String) : CallState()
}
