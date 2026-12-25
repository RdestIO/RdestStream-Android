plugins {
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

kotlin {
    explicitApi()
    jvmToolchain(17)
}

// The release signing key is never committed. Each value is read from the Gradle property of the
// same name, else from the environment variable; README.md, "Release", describes how CI sets them.
// Without all four, a release APK or bundle is refused (checkReleaseSigning below); debug builds,
// unit tests and lint do not need them.
val releaseSigningNames = listOf("RELEASE_KEYSTORE", "RELEASE_KEYSTORE_PASSWORD", "RELEASE_KEY_ALIAS", "RELEASE_KEY_PASSWORD")
val releaseSigning: Map<String, String> = releaseSigningNames.associateWith { name ->
    providers.gradleProperty(name).orElse(providers.environmentVariable(name)).orNull.orEmpty()
}
val releaseKeystore: File? = releaseSigning.getValue("RELEASE_KEYSTORE").takeIf { it.isNotBlank() }?.let { file(it) }
val releaseSigningProblem: String? = when {
    releaseSigning.any { it.value.isBlank() } -> "not set: " + releaseSigning.filterValues { it.isBlank() }.keys.joinToString()
    releaseKeystore?.isFile != true -> "RELEASE_KEYSTORE is not a file: $releaseKeystore"
    else -> null
}

android {
    signingConfigs {
        // The debug build type keeps AGP's default: the developer's own ~/.android/debug.keystore.
        if (releaseSigningProblem == null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releaseSigning.getValue("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = releaseSigning.getValue("RELEASE_KEY_ALIAS")
                keyPassword = releaseSigning.getValue("RELEASE_KEY_PASSWORD")
            }
        }
    }

    namespace = "info.dvkr.screenstream"
    compileSdk = rootProject.extra["compileSdkVersion"] as Int
    compileSdkMinor = rootProject.extra["compileSdkMinorVersion"] as Int
    buildToolsVersion = rootProject.extra["buildToolsVersion"] as String
    ndkVersion = rootProject.extra["ndkVersion"] as String

    defaultConfig {
        applicationId = "pl.rdest.screenstream"
        minSdk = rootProject.extra["minSdkVersion"] as Int
        targetSdk = rootProject.extra["targetSdkVersion"] as Int
        versionCode = 48
        versionName = "1.15.0"

        // Restricted to the two ARM ABIs: the io.getstream:stream-webrtc-android native lib
        // (libjingle_peerconnection_so.so) is ~5 MB per ABI, so x86/x86_64 are dropped to bound APK size.
        ndk.abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a"))
    }

    androidResources {
        // English and Polish only, the dependencies' translations included; res/xml/locales_config.xml lists the same two.
        localeFilters += listOf("en", "pl")
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    buildTypes {
        // Installs next to a release build instead of over it: another package, another key.
        debug {
            applicationIdSuffix = ".dev"
        }
        release {
            isDebuggable = false
            // Null without the four values: AGP would then package an unsigned APK, which
            // checkReleaseSigning stops first.
            signingConfig = signingConfigs.findByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
    }

    testOptions {
        // JVM unit tests run against the android.jar STUBS, whose methods otherwise throw "not mocked".
        unitTests.isReturnDefaultValues = true
        // Ktor's slf4j-api finds no provider in tests and says so on stderr.
        unitTests.all { it.systemProperty("slf4j.internal.verbosity", "ERROR") }
    }

    // No packaging excludes of this app's own: none is needed to build. AGP's default excludes still drop
    // /META-INF/LICENSE(.txt), /META-INF/NOTICE(.txt), /LICENSE(.txt) and /NOTICE(.txt), which removes
    // META-INF/LICENSE.txt of org.slf4j:slf4j-api and /LICENSE of desugar_jdk_libs_configuration from the APK.
    // assets/notices.json carries both texts with those of every other component (scripts/third-party-notices.sh).

    lint {
        // Findings that predate the baseline pass; any new error fails lintDebug.
        baseline = file("lint-baseline.xml")
    }
}

val checkReleaseSigning = tasks.register("checkReleaseSigning") {
    group = "verification"
    description = "Fails unless the four RELEASE_* signing values are set."
    val problem = releaseSigningProblem
    doLast {
        if (problem != null) {
            throw GradleException(
                "Release signing is not configured ($problem). Set RELEASE_KEYSTORE, RELEASE_KEYSTORE_PASSWORD, " +
                    "RELEASE_KEY_ALIAS and RELEASE_KEY_PASSWORD as Gradle properties or environment variables; " +
                    "a release is never signed with a debug key."
            )
        }
    }
}

// thirdPartyNotices: THIRD-PARTY-NOTICES.md and assets/notices.json (scripts/third-party-notices.sh).
apply(from = rootProject.file("gradle/third-party-notices.gradle.kts"))

// The packaging tasks, not preReleaseBuild: testReleaseUnitTest and lint of the release variant run without a key.
tasks.matching { it.name in setOf("packageRelease", "packageReleaseBundle", "signReleaseBundle") }.configureEach {
    dependsOn(checkReleaseSigning)
}

dependencies {
    coreLibraryDesugaring(libs.android.tools.desugar)

    implementation(projects.common)

    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.compose.material3.adaptive.navigation.suite)
    implementation(libs.androidx.compose.material3.adaptive.layout)
    implementation(libs.androidx.compose.material3.adaptive.navigation)

    implementation(projects.rtsp)
    implementation(projects.webrtc)
    implementation(projects.usbgrabber)
    implementation(projects.recording)
    implementation(projects.whep)
    // Direct use: UVCUtils.init() in ScreenStreamApp.
    implementation(libs.uvcandroid)

    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.zxing.android.embedded)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.browser)

    testImplementation(kotlin("test-junit"))
}
