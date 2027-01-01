import java.util.Properties

plugins {
    id("com.android.application") version "9.4.1"
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.10"
}

// The release keystore stays outside the repository, as in the Capacitor app. Without it,
// release builds are produced unsigned.
val signing = Properties().apply {
    val file = File(System.getProperty("user.home"), ".interpoll-signing/keystore.properties")
    if (file.exists()) file.inputStream().use(::load)
}

android {
    namespace = "social.endless.echo.mobile"
    compileSdk = 37

    defaultConfig {
        applicationId = "social.endless.echo.mobile"
        minSdk = 24
        targetSdk = 37
        versionCode = 8
        versionName = "1.1.3"
        // 32-bit x86 phones no longer exist. x86_64 stays for emulators and Chromebooks.
        ndk.abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64")
        // Tests can point a debug build at relays on the developer's computer. See README.md.
        val api = providers.gradleProperty("echoApi").getOrElse("https://interpoll.endless.social")
        val graph = providers.gradleProperty("echoGraph").getOrElse("https://interpoll2.endless.social")
        buildConfigField("String", "API_RELAY", "\"$api\"")
        buildConfigField("String", "GRAPH_RELAY", "\"$graph\"")
    }

    androidResources {
        localeFilters += "en"
    }

    signingConfigs {
        if (signing.containsKey("storeFile")) create("release") {
            storeFile = file(signing.getProperty("storeFile"))
            storePassword = signing.getProperty("storePassword")
            keyAlias = signing.getProperty("keyAlias")
            keyPassword = signing.getProperty("keyPassword")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        // The release build as it is, but allowed to talk to test relays. Never for publishing.
        create("staging") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }

    // Android 7 lacks java.time, java.nio.file and java.util.Base64.
    compileOptions.isCoreLibraryDesugaringEnabled = true

    packaging {
        // The calling library is large. Compressed, the download is less than half the size.
        jniLibs.useLegacyPackaging = true
        resources.excludes += listOf(
            "META-INF/*.version", "META-INF/**/LICENSE*", "META-INF/*.kotlin_module",
            "kotlin/**", "DebugProbesKt.bin", "okhttp3/internal/publicsuffix/NOTICE",
        )
    }

    dependenciesInfo {
        includeInApk = false
    }

    // Test classes share nothing, so they can run side by side.
    testOptions.unitTests.all { it.maxParallelForks = 4 }

    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.5")
    implementation("androidx.browser:browser:1.10.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    // Used on Android 7 only, see EchoApplication.
    implementation("org.conscrypt:conscrypt-android:2.10.0")
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("fr.acinq.secp256k1:secp256k1-kmp-jni-android:0.26.0")
    implementation("io.coil-kt.coil3:coil-compose:3.3.0")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    implementation("androidx.media3:media3-exoplayer:1.9.2")
    implementation("androidx.media3:media3-ui:1.9.2")
    implementation(platform("androidx.compose:compose-bom:2026.02.00"))
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.10.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("fr.acinq.secp256k1:secp256k1-kmp-jni-jvm:0.26.0")
    // Android's own org.json is a stub in local tests.
    testImplementation("org.json:json:20250517")
}
