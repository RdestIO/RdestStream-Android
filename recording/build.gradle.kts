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

    namespace = "info.dvkr.screenstream.recording"
    compileSdk = rootProject.extra["compileSdkVersion"] as Int
    compileSdkMinor = rootProject.extra["compileSdkMinorVersion"] as Int
    buildToolsVersion = rootProject.extra["buildToolsVersion"] as String

    defaultConfig {
        minSdk = rootProject.extra["minSdkVersion"] as Int
    }

    testOptions {
        // JVM unit tests run against the android.jar STUBS, whose methods otherwise throw "not mocked".
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(projects.common)

    testImplementation(kotlin("test-junit"))
}
