package com.sigmabridge.call.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp

/**
 * Phase 1A settings: exactly one field, one action. No key rotation, no
 * multiple keys, no validation states beyond blank/non-blank.
 *
 * The field is always blank on open — it never pre-fills with the saved
 * value, so the secret is never displayed. Configured status is shown
 * separately as plain text below the field.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    isKeyAlreadyConfigured: Boolean,
    onSave: (String) -> Boolean,
    onBack: () -> Unit,
) {
    var apiKey by remember { mutableStateOf("") }
    var saveFailed by remember { mutableStateOf(false) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                    }
                },
            )
        },
    ) { padding ->
        Column(modifier = Modifier.padding(padding).padding(24.dp)) {
            Text("Gemini API Key", style = MaterialTheme.typography.titleMedium)

            Text(
                text = if (isKeyAlreadyConfigured) {
                    "Gemini API key: Configured"
                } else {
                    "Gemini API key: Not configured"
                },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(top = 4.dp, bottom = 16.dp),
            )

            OutlinedTextField(
                value = apiKey,
                onValueChange = {
                    apiKey = it
                    saveFailed = false
                },
                label = { Text("API key") },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth(),
            )

            if (saveFailed) {
                Text(
                    text = "Couldn't save the API key securely. Please try again.",
                    color = MaterialTheme.colorScheme.error,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }

            Button(
                onClick = {
                    if (apiKey.isNotBlank()) {
                        saveFailed = !onSave(apiKey)
                    }
                },
                enabled = apiKey.isNotBlank(),
                modifier = Modifier.padding(top = 16.dp),
            ) { Text("Save") }
        }
    }
}
