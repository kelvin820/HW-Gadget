// W2N Demo: whisper -> voice on the phone. Input from the box (BLE LC3), the phone's mic or a headset's mic;
// output the raw whisper or the MeanVC2 (c3) conversion, on the earbuds. Separate from HW-Gadget on purpose.
// The model runs on the phone with ONNX Runtime (models from w2n/meanvc2/export/export_onnx.py, pushed with
// tools/push-models.ps1). The LC3/SBC decoders are ../../xplat's C through the NDK (jni/), as in HW-Gadget.
plugins {
    id("com.android.application") version "8.13.2"
    id("org.jetbrains.kotlin.android") version "2.4.10"
    id("org.jetbrains.kotlin.plugin.compose") version "2.4.10"
}

android {
    namespace = "com.w2n.demo"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.w2n.demo"
        minSdk = 31
        targetSdk = 35
        versionCode = 1
        versionName = "0.1"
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
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")
}
