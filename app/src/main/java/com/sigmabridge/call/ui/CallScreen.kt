package com.sigmabridge.call.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.sigmabridge.call.audio.MicState
import com.sigmabridge.call.gemini.CallState
import com.sigmabridge.call.viewmodel.CallViewModel

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CallScreen(
    viewModel: CallViewModel,
    onOpenSettings: () -> Unit,
    onRequestMicPermission: () -> Unit,
) {
    val state by viewModel.state.collectAsState()
    val keyConfigured by viewModel.keyConfigured.collectAsState()
    val micState by viewModel.micState.collectAsState()

    // Re-check key status every time this screen comes back into view
    // (e.g. returning from Settings after Save).
    LaunchedEffect(Unit) { viewModel.refreshKeyConfigured() }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Sigma Call") },
                actions = {
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                },
            )
        },
    ) { padding ->
        Column(
            modifier = Modifier.fillMaxSize().padding(padding).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Text(
                text = "Status: ${state.label()}",
                style = MaterialTheme.typography.bodyLarge,
                modifier = Modifier.padding(bottom = 8.dp),
            )

            if (keyConfigured) {
                Text(
                    text = "API key configured",
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(bottom = 24.dp),
                )
            }

            when (state) {
                is CallState.Connected -> {
                    Button(
                        onClick = { viewModel.stop() },
                        modifier = Modifier.width(160.dp).height(56.dp),
                    ) { Text("STOP") }
                }
                is CallState.Connecting -> {
                    Button(
                        onClick = { },
                        enabled = false,
                        modifier = Modifier.width(160.dp).height(56.dp),
                    ) { Text("CONNECTING…") }
                }
                else -> {
                    Button(
                        onClick = {
                            // Requesting mic permission alongside Start does not
                            // change the Phase 1A connection flow itself — the
                            // WebSocket connects exactly as before regardless of
                            // the outcome. Capture only ever starts later, after
                            // setupComplete.
                            onRequestMicPermission()
                            viewModel.start()
                        },
                        modifier = Modifier.width(160.dp).height(56.dp),
                    ) { Text("START") }
                }
            }

            if (state is CallState.Error) {
                Text(
                    text = (state as CallState.Error).message,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 24.dp),
                )
            }

            micStateLabel(micState)?.let { label ->
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 16.dp),
                )
            }
        }
    }
}

private fun CallState.label(): String = when (this) {
    is CallState.Disconnected -> "Disconnected"
    is CallState.Connecting -> "Connecting"
    is CallState.Connected -> "Connected"
    is CallState.Error -> "Error"
}

private fun micStateLabel(state: MicState): String? = when (state) {
    is MicState.Idle -> null
    is MicState.PermissionRequired -> "Microphone: permission required"
    is MicState.Active -> "Microphone: Active"
    is MicState.Error -> "Microphone: ${state.message}"
}
