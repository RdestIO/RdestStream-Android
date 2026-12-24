plugins { alias(libs.plugins.androidLibrary) }
kotlin { explicitApi(); jvmToolchain(17) }
android {
    lint {
        // Findings that predate the baseline pass; any new error fails lintDebug.
        baseline = file("lint-baseline.xml")
    }

    namespace = "info.dvkr.screenstream.whep"
    compileSdk = rootProject.extra["compileSdkVersion"] as Int
    compileSdkMinor = rootProject.extra["compileSdkMinorVersion"] as Int
    buildToolsVersion = rootProject.extra["buildToolsVersion"] as String
    ndkVersion = rootProject.extra["ndkVersion"] as String
    defaultConfig { minSdk = rootProject.extra["minSdkVersion"] as Int }
    testOptions { unitTests.isReturnDefaultValues = true }
}
dependencies {
    implementation(projects.common)
    implementation(libs.stream.webrtc.android)
    testImplementation(kotlin("test-junit"))
}
