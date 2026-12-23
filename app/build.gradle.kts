plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.devtools.ksp")
}

val repoSlug = (project.findProperty("repoSlug") as String?) ?: "owner/zapp-tv"
val vCode = (project.findProperty("versionCode") as String?)?.toIntOrNull() ?: 1
val vName = (project.findProperty("versionName") as String?) ?: "1.0.0"
val ksFile: String? = System.getenv("KEYSTORE_FILE")

android {
    namespace = "com.zapptv"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.zapptv"
        minSdk = 21
        // TV boxes are ARM: the FFmpeg sound decoder is packed for these only (keeps the app small)
        ndk { abiFilters += listOf("armeabi-v7a", "arm64-v8a") }
        targetSdk = 35
        versionCode = vCode
        versionName = vName
        buildConfigField("String", "REPO_SLUG", "\"$repoSlug\"")
        val feed = (project.findProperty("guideFeed") as String?) ?: "https://raw.githubusercontent.com/abelaterence18/zapp-tv/guide-feed/"
        buildConfigField("String", "GUIDE_FEED", "\"$feed\"")
        // number codes for the Cloud Guide: one small locked file per code
        val codes = (project.findProperty("guideCodes") as String?) ?: "https://raw.githubusercontent.com/abelaterence18/zapp-tv/main/codes/"
        buildConfigField("String", "GUIDE_CODES", "\"$codes\"")
    }

    signingConfigs {
        create("release") {
            if (ksFile != null) {
                storeFile = file(ksFile)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS") ?: "zapp"
                keyPassword = System.getenv("KEY_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = if (ksFile != null) signingConfigs.getByName("release") else signingConfigs.getByName("debug")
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
        buildConfig = true
    }
    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // installs the ahead-of-time compile profile (app + libraries) at install time: fast from the first launch on slow boxes
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")

    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    implementation("androidx.room:room-paging:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.paging:paging-runtime-ktx:3.3.5")
    implementation("androidx.work:work-runtime-ktx:2.9.1")

    implementation("androidx.media3:media3-exoplayer:1.8.0")
    implementation("androidx.media3:media3-exoplayer-hls:1.8.0")
    implementation("androidx.media3:media3-exoplayer-dash:1.8.0")
    implementation("androidx.media3:media3-ui:1.8.0")
    implementation("androidx.media3:media3-datasource-okhttp:1.8.0")
    // sound safety net: FFmpeg decodes the audio a box cannot (Dolby AC3 / E-AC3, DTS, MP2 …); used only then
    implementation("org.jellyfin.media3:media3-ffmpeg-decoder:1.8.0+1")

    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // QR code for "Set up with phone" (encoder only, pure Java)
    implementation("com.google.zxing:core:3.5.3")
    implementation("io.coil-kt:coil:2.7.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
}
