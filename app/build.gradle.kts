plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.ultracam"
    compileSdk = 37
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.ultracam"
        minSdk = 33
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1"
        ndk { abiFilters += "arm64-v8a" }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures { compose = true }

    // The neural processor loads its part from a file. Out stays what is for other phones and what translates networks, see tools/heads.
    packaging {
        jniLibs {
            useLegacyPackaging = true
            excludes += listOf("**/libQnnDsp*", "**/libQnnGpu*", "**/libQnnHtpPrepare*", "**/libQnnHtpV6*", "**/libQnnHtpV7*", "**/libQnnHtpV85*", "**/libLiteRtCompilerPlugin*")
        }
    }

    // Compose needs five times as long for a frame in a debuggable app, and this build is the one that is used. True again for the debugger.
    buildTypes { debug { isDebuggable = false } }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.media3:media3-exoplayer:1.11.2")
    // Finds heads. What it would need to download more from Google Play stays out.
    implementation("com.google.ai.edge.litert:litert:2.4.1") { exclude("com.google.android.play") }
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1") { exclude("com.google.android.play") }
    implementation("com.qualcomm.qti:qnn-runtime:2.52.0")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
}
