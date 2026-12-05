// HW-Gadget Debug: the phone side of the board's BLE debug image (esp32/main/boot_mode.h).
// Kotlin on framework APIs only; the SBC and LC3 decoders are ../../xplat's C, through the NDK (jni/).
plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.1.21"
}

android {
    namespace = "com.hwgadget.debug"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.hwgadget.debug"
        minSdk = 33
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

    lint {
        checkReleaseBuilds = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
