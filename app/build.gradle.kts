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
        versionCode = 2
        versionName = "1.1"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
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
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    // Keep the speech model files uncompressed inside the APK (faster first copy)
    androidResources {
        noCompress += listOf("mdl", "fst", "int", "conf", "mat", "raw", "txt")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-ktx:1.9.1")

    // Offline English speech recognition
    implementation("com.alphacephei:vosk-android:0.3.47@aar")
    implementation("net.java.dev.jna:jna:5.13.0@aar")

    // Offline English -> Arabic translation
    implementation("com.google.mlkit:translate:17.0.3")
}
