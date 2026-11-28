plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.tarjeman.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.tarjeman.app"
        minSdk = 29          // Android 10: required for capturing other apps' audio
        targetSdk = 34
        versionCode = 3
        versionName = "2.0"
    }

    // One APK per CPU type keeps the download small
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    // Fixed signing key so new versions install over old ones without uninstalling
    signingConfigs {
        getByName("debug") {
            storeFile = file("tarjeman-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }

    // Models are read straight from the APK; keep them uncompressed
    androidResources {
        noCompress += listOf("onnx", "txt", "vocab")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.fragment:fragment-ktx:1.8.2")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("com.google.android.material:material:1.12.0")

    // sherpa-onnx (k2-fsa, GitHub): streaming English ASR, spoken language ID, punctuation.
    // The AAR is downloaded by the CI workflow into app/libs.
    implementation(files("libs/sherpa-onnx.aar"))

    // Offline English -> Arabic translation
    implementation("com.google.mlkit:translate:17.0.3")
    // Offline on-screen text recognition (Latin script, model bundled in the APK)
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
