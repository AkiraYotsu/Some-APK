plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.akira.gazetracker"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.akira.gazetracker"
        minSdk = 24
        targetSdk = 34
        versionCode = 8
        versionName = "8.0"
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
    androidResources {
        noCompress += "task"
        noCompress += "tflite"
    }
}

// Model deteksi objek diunduh otomatis saat build (file besar tidak disimpan di repo).
val objectDetectorModel = file("src/main/assets/object_detector.tflite")
val downloadObjectDetector by tasks.registering {
    val urls = listOf(
        "https://huggingface.co/litert-community/MediaPipe-ObjectDetector-EfficientDet-Lite2/resolve/50785e6df46b2549e3e3608fa9f0d238f345f482/efficientdet_lite2_float32.tflite",
        "https://storage.googleapis.com/mediapipe-models/object_detector/efficientdet_lite2/float32/latest/efficientdet_lite2.tflite"
    )
    outputs.file(objectDetectorModel)
    onlyIf { !objectDetectorModel.exists() }
    doLast {
        objectDetectorModel.parentFile.mkdirs()
        val part = File(objectDetectorModel.path + ".part")
        val ok = urls.any { url ->
            runCatching {
                uri(url).toURL().openStream().use { input -> part.outputStream().use { input.copyTo(it) } }
                part.length() > 1_000_000
            }.getOrDefault(false)
        }
        check(ok && part.renameTo(objectDetectorModel)) { "Gagal mengunduh model deteksi objek" }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(downloadObjectDetector) }

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    testImplementation("junit:junit:4.13.2")
}
