package com.sigmabridge.call

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.sigmabridge.call.storage.ApiKeyStore
import com.sigmabridge.call.ui.CallScreen
import com.sigmabridge.call.ui.SettingsScreen
import com.sigmabridge.call.viewmodel.CallViewModel

/** Which of the two Phase 1A/1B screens is showing. No nav library needed for two screens. */
private sealed class Screen {
    data object Main : Screen()
    data object Settings : Screen()
}

class MainActivity : ComponentActivity() {

    private val viewModel: CallViewModel by viewModels()
    private lateinit var apiKeyStore: ApiKeyStore

    private val micPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> viewModel.onMicPermissionResult(granted) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        apiKeyStore = ApiKeyStore(this)

        // Silently prime the flag if the OS already granted it in a past
        // session — no logging, no UI change, just avoids an unnecessary
        // re-prompt later.
        val alreadyGranted = ContextCompat.checkSelfPermission(
            this, Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (alreadyGranted) {
            viewModel.setInitialMicPermissionState(true)
        }

        setContent {
            var screen by remember { mutableStateOf<Screen>(Screen.Main) }

            when (screen) {
                Screen.Main -> CallScreen(
                    viewModel = viewModel,
                    onOpenSettings = { screen = Screen.Settings },
                    onRequestMicPermission = {
                        val granted = ContextCompat.checkSelfPermission(
                            this, Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED
                        if (granted) {
                            viewModel.onMicPermissionResult(true)
                        } else {
                            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
                        }
                    },
                )
                Screen.Settings -> SettingsScreen(
                    isKeyAlreadyConfigured = apiKeyStore.isConfigured(),
                    onSave = { key ->
                        val success = apiKeyStore.save(key)
                        if (success) {
                            viewModel.refreshKeyConfigured()
                            screen = Screen.Main
                        }
                        success
                    },
                    onBack = { screen = Screen.Main },
                )
            }
        }
    }
}
