import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// CI passes the run number so every release has a higher versionCode (lets Android update in place).
val buildNumber: Int = (System.getenv("GITHUB_RUN_NUMBER") ?: "0").toIntOrNull() ?: 0

// Release signing comes from GitHub Actions secrets (environment variables in CI) or from a
// local, git-ignored android/key.properties. No keystore or password is stored in this repo.
val keyProps = Properties()
val keyPropsFile = rootProject.file("key.properties")
if (keyPropsFile.exists()) keyPropsFile.inputStream().use { keyProps.load(it) }
fun signingValue(env: String, prop: String): String? =
    (System.getenv(env) ?: keyProps.getProperty(prop))?.takeIf { it.isNotBlank() }
val releaseStorePath = signingValue("MIRRORPRO_KEYSTORE_FILE", "storeFile")
val releaseStorePassword = signingValue("MIRRORPRO_KEYSTORE_PASSWORD", "storePassword")
val releaseKeyAlias = signingValue("MIRRORPRO_KEY_ALIAS", "keyAlias")
val releaseKeyPassword = signingValue("MIRRORPRO_KEY_PASSWORD", "keyPassword")
val releaseKeystore = releaseStorePath?.let { file(it) }
val hasReleaseKey = releaseKeystore != null && releaseKeystore.exists() &&
    !releaseStorePassword.isNullOrEmpty() && !releaseKeyAlias.isNullOrEmpty() && !releaseKeyPassword.isNullOrEmpty()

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

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = releaseKeystore!!
                storePassword = releaseStorePassword!!
                keyAlias = releaseKeyAlias!!
                keyPassword = releaseKeyPassword!!
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseKey) signingConfig = signingConfigs.getByName("release")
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
