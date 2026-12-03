import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest
import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

val sherpaAarVersion = "1.13.8"
val sherpaAarFile = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaAarVersion.aar").asFile
val sherpaAarUrl =
    "https://github.com/k2-fsa/sherpa-onnx/releases/download/v$sherpaAarVersion/sherpa-onnx-$sherpaAarVersion.aar"
val sherpaAarSha256 = "633c24321e06b1fe79feafa03ea16cbc0f8a286641e2da3559bac91bdb13bd96"

// Release builds get the version from the v* tag (APP_VERSION_NAME is set by CI); local builds use the fallback.
val appVersionName = System.getenv("APP_VERSION_NAME")?.takeIf { it.isNotBlank() } ?: "1.3.0"
val appVersionCode = run {
    val parts = Regex("""^(\d+)\.(\d+)(?:\.(\d+))?$""").matchEntire(appVersionName)
        ?: error("APP_VERSION_NAME '$appVersionName' must be MAJOR.MINOR or MAJOR.MINOR.PATCH")
    val (major, minor, patch) = parts.destructured.toList().map { it.ifEmpty { "0" }.toInt() }
    require(minor < 100 && patch < 100) { "minor and patch must be < 100 to keep versionCode monotonic" }
    major * 10_000 + minor * 100 + patch
}

fun sha256Hex(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buf = ByteArray(8192)
        while (true) {
            val read = input.read(buf)
            if (read <= 0) break
            digest.update(buf, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

val downloadSherpaOnnxAar by tasks.registering {
    description = "Downloads sherpa-onnx-$sherpaAarVersion.aar into app/libs if missing and verifies SHA-256."
    group = "build setup"
    outputs.file(sherpaAarFile)

    doLast {
        if (!sherpaAarFile.exists()) {
            sherpaAarFile.parentFile.mkdirs()
            val tmpFile = File(sherpaAarFile.parentFile, "${sherpaAarFile.name}.tmp")
            try {
                logger.lifecycle("Downloading $sherpaAarUrl ...")
                val conn = (URI(sherpaAarUrl).toURL().openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 30_000
                    readTimeout = 120_000
                    setRequestProperty("User-Agent", "ReadwiseCar-Gradle")
                }
                try {
                    if (conn.responseCode !in 200..299) {
                        throw GradleException("Failed to download $sherpaAarUrl: HTTP ${conn.responseCode}")
                    }
                    conn.inputStream.use { input ->
                        tmpFile.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                } finally {
                    conn.disconnect()
                }
                val actual = sha256Hex(tmpFile)
                if (!actual.equals(sherpaAarSha256, ignoreCase = true)) {
                    tmpFile.delete()
                    throw GradleException(
                        "SHA-256 mismatch for ${sherpaAarFile.name}: expected $sherpaAarSha256, got $actual"
                    )
                }
                if (!tmpFile.renameTo(sherpaAarFile)) {
                    tmpFile.copyTo(sherpaAarFile, overwrite = true)
                    tmpFile.delete()
                }
            } catch (t: Throwable) {
                tmpFile.delete()
                throw t
            }
        } else {
            val actual = sha256Hex(sherpaAarFile)
            if (!actual.equals(sherpaAarSha256, ignoreCase = true)) {
                throw GradleException(
                    "Existing ${sherpaAarFile.name} failed SHA-256 check: expected $sherpaAarSha256, got $actual. Delete it to re-download."
                )
            }
        }
    }
}

android {
    namespace = "io.github.mhaw.readwisecar"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.mhaw.readwisecar"
        minSdk = 26
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_FILE")
            val keystoreBase64 = System.getenv("KEYSTORE_BASE64")
            val ksFile = when {
                !keystorePath.isNullOrBlank() -> file(keystorePath)
                !keystoreBase64.isNullOrBlank() -> {
                    val decoded = layout.buildDirectory.file("signing/release.keystore").get().asFile
                    decoded.parentFile.mkdirs()
                    decoded.writeBytes(Base64.getMimeDecoder().decode(keystoreBase64))
                    decoded
                }
                else -> null
            }
            if (ksFile != null && ksFile.exists()) {
                storeFile = ksFile
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        debug {
            // x86_64 so the managed-device tests can run on CI's x86 emulator; release stays ARM-only
            ndk { abiFilters += "x86_64" }
        }
        release {
            isMinifyEnabled = false
            val releaseSigning = signingConfigs.getByName("release")
            if (releaseSigning.storeFile != null) {
                signingConfig = releaseSigning
            }
        }
    }

    // Headless emulator for the Android Auto browse/playback tests:
    //   ./gradlew pixel6Api35DebugAndroidTest
    testOptions {
        managedDevices {
            localDevices {
                create("pixel6Api35") {
                    device = "Pixel 6"
                    apiLevel = 35
                    // Full Google APIs image (not ATD) so a system TTS engine is available
                    systemImageSource = "google"
                }
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt"
            )
        }
    }
}

tasks.named("preBuild") {
    dependsOn(downloadSherpaOnnxAar)
}

dependencies {
    val media3Version = "1.11.1"
    val roomVersion = "2.7.1"

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")

    // Jetpack Media3 + ExoPlayer for Android Auto
    implementation("androidx.media3:media3-exoplayer:$media3Version")
    implementation("androidx.media3:media3-session:$media3Version")
    implementation("com.google.guava:guava:33.3.1-android")

    // Room SQLite Cache
    implementation("androidx.room:room-runtime:$roomVersion")
    implementation("androidx.room:room-ktx:$roomVersion")
    ksp("androidx.room:room-compiler:$roomVersion")

    // Readwise Reader API + HTML Parsing
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-gson:2.11.0")
    implementation("org.jsoup:jsoup:1.18.3")

    // Local Open-Weight Neural TTS (Kokoro-82M via Sherpa-ONNX v1.13.8) + .tar.bz2 Extraction
    implementation(files(sherpaAarFile) {
        builtBy(downloadSherpaOnnxAar)
    })
    implementation("org.apache.commons:commons-compress:1.27.1")

    // Background Wi-Fi Auto-Sync before driving
    implementation("androidx.work:work-runtime-ktx:2.10.0")

    testImplementation("junit:junit:4.13.2")

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
