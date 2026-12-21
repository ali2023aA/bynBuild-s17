import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.streamdelay"
    compileSdk = 34

    defaultConfig {
        applicationId = "app.streamdelay"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.4.1")
    implementation("org.tensorflow:tensorflow-lite:2.14.0")
}

// Downloads the YAMNet sound-classification model and its label list into the app assets
// at build time. If a download fails the build still succeeds and the app falls back to
// frequency analysis only.
val downloadSoundModel by tasks.registering {
    doLast {
        val dir = File(projectDir, "src/main/assets")
        dir.mkdirs()
        fun fetch(urls: List<String>, name: String, minBytes: Long) {
            val out = File(dir, name)
            if (out.exists() && out.length() >= minBytes) return
            for (u in urls) {
                try {
                    val tmp = File(dir, "$name.part")
                    val conn = URL(u).openConnection()
                    conn.connectTimeout = 20000
                    conn.readTimeout = 60000
                    conn.getInputStream().use { input -> tmp.outputStream().use { o -> input.copyTo(o) } }
                    if (tmp.length() >= minBytes) {
                        tmp.renameTo(out)
                        return
                    }
                    tmp.delete()
                } catch (e: Exception) {
                    println("Sound model download failed: $u (${e.message})")
                }
            }
        }
        fetch(
            listOf(
                "https://storage.googleapis.com/download.tensorflow.org/models/tflite/task_library/audio_classification/android/lite-model_yamnet_classification_tflite_1.tflite",
                "https://tfhub.dev/google/lite-model/yamnet/classification/tflite/1?lite-format=tflite"
            ),
            "yamnet.tflite", 1_000_000L
        )
        fetch(
            listOf("https://raw.githubusercontent.com/tensorflow/models/master/research/audioset/yamnet/yamnet_class_map.csv"),
            "yamnet_class_map.csv", 5_000L
        )
    }
}

tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(downloadSoundModel) }
