// HW-Gadget Debug: the phone side of the board's BLE debug image (esp32/main/boot_mode.h).
// Kotlin, Jetpack Compose UI; the SBC and LC3 decoders are ../../xplat's C, through the NDK (jni/).
plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.4.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10"
}

android {
    namespace = "com.hwgadget.debug"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hwgadget.debug"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.2"
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    ndkVersion = "28.2.13676358"
    externalNativeBuild {
        cmake { path = file("jni/CMakeLists.txt") }
    }

    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.setSrcDirs(listOf("src"))
        res.setSrcDirs(listOf("res"))
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    buildFeatures { compose = true }

    lint {
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    val bom = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(bom)
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core:1.7.8")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    // WebSocket for the Gemini Live API (Live.kt)
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
