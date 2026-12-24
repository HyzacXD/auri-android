import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.auri.camera"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.auri.camera"
        minSdk = 29
        targetSdk = 35
        versionCode = 20017
        versionName = "1.2.0-beta5"
        // An experiment that is installed next to the app and never takes its updates
        if (providers.gradleProperty("auri.preview").isPresent) {
            applicationId = "com.auri.preview"
            versionCode = 29901
            versionName = "1.2.0-preview1"
        }
        // Decides which file of a release is an update for this app
        buildConfigField("boolean", "SNAPDRAGON", providers.gradleProperty("auri.snapdragon").isPresent.toString())

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            // x86_64 is only for the emulator: -Pauri.phoneOnly leaves it out of a release
            abiFilters += if (providers.gradleProperty("auri.phoneOnly").isPresent) listOf("arm64-v8a") else listOf("arm64-v8a", "x86_64")
        }
    }

    if (providers.gradleProperty("auri.preview").isPresent) sourceSets.getByName("release").res.srcDir("src/preview/res")

    signingConfigs {
        val storeFilePath = providers.gradleProperty("auri.releaseStoreFile").orNull
        val storePasswordProp = providers.gradleProperty("auri.releaseStorePassword").orNull
        val keyAliasProp = providers.gradleProperty("auri.releaseKeyAlias").orNull
        val keyPasswordProp = providers.gradleProperty("auri.releaseKeyPassword").orNull

        if (!storeFilePath.isNullOrBlank() &&
            !storePasswordProp.isNullOrBlank() &&
            !keyAliasProp.isNullOrBlank() &&
            !keyPasswordProp.isNullOrBlank()
        ) {
            create("release") {
                storeFile = File(storeFilePath)
                storePassword = storePasswordProp
                keyAlias = keyAliasProp
                keyPassword = keyPasswordProp
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("release")
                ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    androidResources {
        // Copied to storage by length and opened with openFd
        noCompress += listOf("onnx", "onnx_data")
    }

    packaging {
        jniLibs {
            // LiteRT looks for the NPU libraries by file name in the app's library folder, so they must be unpacked
            useLegacyPackaging = true
            // Backends and DSP generations that LiteRT does not use here
            excludes += listOf("**/libQnnGpu.so", "**/libQnnDsp*.so", "**/libQnnHtpV85*.so")
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    // AndroidX core / activity / lifecycle / exifinterface
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.exifinterface:exifinterface:1.3.7")

    // Jetpack Compose
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    // Kotlinx coroutines & serialization
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")

    // On-device inference (ONNX Runtime & bundled ML Kit — no runtime network required)
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    // Neural processors: LiteRT with the plugins that compile a model on the phone itself
    implementation("com.google.ai.edge.litert:litert:2.5.0")
    implementation("com.google.ai.edge.litert:litert-gpu:2.5.0")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-mediatek:2.5.0")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.5.0")
    // Qualcomm's own runtime makes the app some 65 MB larger: only for the Snapdragon release
    if (providers.gradleProperty("auri.snapdragon").isPresent) implementation("com.qualcomm.qti:qnn-runtime:2.53.0")
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")

    // Unit tests (JVM)
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    // Instrumented tests (Android / OpenGL ES 3.1)
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
}
