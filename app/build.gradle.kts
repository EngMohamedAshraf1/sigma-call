plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.sigmabridge.call"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.sigmabridge.call"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "0.2-phase1b"

        // Model used for the WebSocket setup message. Swap freely — this is
        // the only place the model name is referenced.
        buildConfigField("String", "GEMINI_LIVE_MODEL", "\"models/gemini-2.5-flash-native-audio-preview-12-2025\"")
        // NOTE: the Gemini API key is NOT here. It's entered in-app (Settings
        // screen) and stored locally via Android Keystore-backed encryption
        // (see storage/ApiKeyStore.kt) — never in BuildConfig, never in
        // local.properties, never in source control.
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.4")
    implementation("androidx.activity:activity-compose:1.9.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")

    val composeBom = platform("androidx.compose:compose-bom:2024.06.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    // Icons.Default.Settings / ArrowBack used by the gear icon + Settings screen.
    implementation("androidx.compose.material:material-icons-core")

    // WebSocket client for the raw Gemini Live BidiGenerateContent protocol.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // JSON for setup / server messages.
    implementation("org.json:json:20240303")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
