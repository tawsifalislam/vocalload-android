import java.security.MessageDigest
import java.net.URL

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val sherpaAar = layout.buildDirectory.file("third_party/sherpa-onnx-2.0.4.aar")
val downloadSherpaAar = tasks.register("downloadSherpaAar") {
    outputs.file(sherpaAar)
    doLast {
        val target = sherpaAar.get().asFile
        if (target.isFile && target.length() > 0) {
            val existingHash = MessageDigest.getInstance("SHA-256")
                .digest(target.readBytes())
                .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
            if (existingHash == SHERPA_SHA256) return@doLast
            check(target.delete()) { "Could not remove the invalid sherpa-onnx AAR." }
        }
        target.parentFile.mkdirs()
        val temporary = File(target.parentFile, "${target.name}.part")
        val source = URL(
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/v2.0.4/sherpa-onnx-2.0.4.aar",
        )
        source.openStream().use { input ->
            temporary.outputStream().use { output -> input.copyTo(output) }
        }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(temporary.readBytes())
            .joinToString("") { byte -> "%02x".format(byte.toInt() and 0xff) }
        check(digest == SHERPA_SHA256) {
            "The downloaded sherpa-onnx AAR failed its SHA-256 check."
        }
        check(temporary.renameTo(target)) { "Could not install the sherpa-onnx AAR." }
    }
}

val SHERPA_SHA256 = "1a0408dd0b315e20c2f7a340476c56e5581e923f44e0dc38e9f7750640905efc"

tasks.named("preBuild").configure {
    dependsOn(downloadSherpaAar)
}

android {
    namespace = "com.vocalload.app"
    compileSdk = 36
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.vocalload.app"
        minSdk = 26
        targetSdk = 34
        versionCode = 14
        versionName = "2.5"
        ndk {
            abiFilters += setOf("armeabi-v7a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17")
            }
        }
    }

    buildFeatures {
        compose = true
    }

    buildTypes {
        debug {
            // v2.4 size: R8 minify + resource shrink, same debug signing
            // cert so it installs over v2.3. Keep rules below in proguard.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs.useLegacyPackaging = true
        // v2.4: sherpa C/JNI/CXX libs are dead weight (only
        // libonnxruntime.so from the AAR is dlopened). Drop ~10.6 MB.
        jniLibs.excludes += setOf(
            "**/libsherpa-onnx-jni.so",
            "**/libsherpa-onnx-c-api.so",
            "**/libsherpa-onnx-cxx-api.so",
        )
        resources.excludes += setOf(
            "META-INF/AL2.0",
            "META-INF/LGPL2.1",
        )
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.03.01")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    // Restored from v1.4: yt-dlp needs this FFmpeg to merge separate
    // DASH video+audio (Facebook/YouTube). Not used for vocal saves.
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    implementation(files(sherpaAar))

    debugImplementation("androidx.compose.ui:ui-tooling")
}
