plugins {
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.kotlin.parcelize)
    alias(libs.plugins.kotlin.compose)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
}

android {
    lint {
        // Findings that predate the baseline pass; any new error fails lintDebug.
        baseline = file("lint-baseline.xml")
    }

    namespace = "info.dvkr.screenstream.webrtc"
    compileSdk = rootProject.extra["compileSdkVersion"] as Int
    compileSdkMinor = rootProject.extra["compileSdkMinorVersion"] as Int
    buildToolsVersion = rootProject.extra["buildToolsVersion"] as String
    ndkVersion = rootProject.extra["ndkVersion"] as String

    defaultConfig {
        minSdk = rootProject.extra["minSdkVersion"] as Int
    }

    buildFeatures {
        compose = true
    }

    // The io.getstream:stream-webrtc-android AAR ships large prebuilt libjingle_peerconnection_so.so
    // for arm64-v8a, armeabi-v7a, x86 and x86_64 (~5 MB each). Keep only the two ARM ABIs to bound
    // the APK size; on-device testing happens on ARM hardware.
    packaging {
        jniLibs {
            @Suppress("UnstableApiUsage")
            keepDebugSymbols += "**/*.so"
        }
    }
}

dependencies {
    implementation(projects.common)
    implementation(projects.usbgrabber)
    implementation(projects.recording)

    implementation(libs.stream.webrtc.android)

    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)

    testImplementation(kotlin("test-junit"))
}
