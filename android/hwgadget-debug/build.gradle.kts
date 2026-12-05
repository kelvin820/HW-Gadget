// HW-Gadget Debug: the phone side of the board's BLE debug image (esp32/main/boot_mode.h).
// Kotlin on framework APIs only; the LC3 decoder is ../lc3-kotlin, compiled in from source.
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
        versionName = "0.1"
    }

    sourceSets["main"].apply {
        manifest.srcFile("AndroidManifest.xml")
        java.setSrcDirs(listOf("src", "../lc3-kotlin/src/main/kotlin"))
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
