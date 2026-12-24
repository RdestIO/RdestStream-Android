plugins {
    alias(libs.plugins.androidLibrary)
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

    namespace = "info.dvkr.screenstream.usbgrabber"
    compileSdk = rootProject.extra["compileSdkVersion"] as Int
    compileSdkMinor = rootProject.extra["compileSdkMinorVersion"] as Int
    buildToolsVersion = rootProject.extra["buildToolsVersion"] as String
    ndkVersion = rootProject.extra["ndkVersion"] as String

    defaultConfig {
        minSdk = rootProject.extra["minSdkVersion"] as Int
        consumerProguardFiles("consumer-rules.pro")
    }

    // com.herohan:UVCAndroid ships prebuilt .so files (libUVCCamera, libuvc, libusb1.0, libjpeg-turbo212,
    // libyuv). Same setting as :webrtc: package them as shipped instead of running the NDK strip step.
    packaging {
        jniLibs {
            @Suppress("UnstableApiUsage")
            keepDebugSymbols += "**/*.so"
        }
    }

    testOptions {
        // JVM unit tests run against the android.jar STUBS, whose methods otherwise throw "not mocked".
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(projects.common)

    implementation(libs.uvcandroid)

    testImplementation(kotlin("test-junit"))
}
