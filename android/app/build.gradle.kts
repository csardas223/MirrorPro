plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI passes the run number so every release has a higher versionCode (lets Android update in place).
val buildNumber: Int = (System.getenv("GITHUB_RUN_NUMBER") ?: "0").toIntOrNull() ?: 0

android {
    namespace = "com.mirrorpro.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.mirrorpro.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 1 + buildNumber
        versionName = "1.0.$buildNumber"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    // The keystore is committed on purpose (free hobby app): local and CI builds share one
    // signature, so a newer APK installs over an older one. Do not reuse this key for anything else.
    signingConfigs {
        create("fm") {
            storeFile = file("mirrorpro.keystore")
            storePassword = "mirrorpro"
            keyAlias = "mirrorpro"
            keyPassword = "mirrorpro"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("fm")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    packaging { jniLibs { useLegacyPackaging = false } }
    lint { abortOnError = false; checkReleaseBuilds = false }
}

dependencies {
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // QR pairing: only the QR encoder is used (a few hundred KB).
    implementation("com.google.zxing:core:3.5.3")
    testImplementation("junit:junit:4.13.2")
}
