plugins {
    id("com.android.application")
    kotlin("android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val offlineVoice = providers.gradleProperty("offlineVoice").isPresent
val speechCache = rootProject.file(".gradle/speech-cache")
val previewSmoke = providers.gradleProperty("previewSmoke").isPresent

android {
    namespace = "dev.androidfly"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "dev.androidfly"
        minSdk = 28
        targetSdk = 36
        versionCode = 35
        versionName = "0.3.23"
        testInstrumentationRunner = if (previewSmoke) "dev.androidfly.PreviewNativeTest"
            else "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets.getByName("main").apply {
        if (offlineVoice) {
            check(listOf("sherpa.aar", "assets/sensevoice/model.int8.onnx", "assets/sensevoice/tokens.txt")
                .all { speechCache.resolve(it).isFile }) {
                "Run python3 tools/prepare_voice.py before building with -PofflineVoice."
            }
            java.srcDir("src/bundled/java")
            assets.srcDirs("src/bundled/assets", speechCache.resolve("assets"))
        } else {
            java.srcDir("src/system/java")
        }
    }
    if (providers.gradleProperty("voiceSamples").isPresent) {
        sourceSets.getByName("androidTest").assets.srcDir(speechCache.resolve("samples"))
    }
    if (previewSmoke) {
        testBuildType = "preview"
        sourceSets.getByName("androidTest").java.setSrcDirs(listOf("src/previewTest/java"))
    }
    buildTypes {
        if (offlineVoice) {
            all { proguardFile("src/bundled/proguard-rules.pro") }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        create("preview") {
            initWith(getByName("release"))
            matchingFallbacks += "release"
            signingConfig = signingConfigs.getByName("debug")
            // This preview targets the ARM64 phone and emulator. Debug and release include x86_64.
            //noinspection ChromeOsAbiSupport
            ndk { abiFilters += "arm64-v8a" }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
}

kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}

dependencies {
    implementation(project(":engine"))
    if (offlineVoice) implementation(files(speechCache.resolve("sherpa.aar")))
    implementation(platform("androidx.compose:compose-bom:2025.10.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended:1.7.8")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("io.github.webrtc-sdk:android:150.7871.10")
    testImplementation("junit:junit:4.13.2")
    if (!previewSmoke) {
        androidTestImplementation(platform("androidx.compose:compose-bom:2025.10.01"))
        androidTestImplementation("androidx.compose.ui:ui-test-junit4")
        androidTestImplementation("androidx.test.ext:junit:1.3.0")
        androidTestImplementation("androidx.test:runner:1.7.0")
        androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
        androidTestImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
        androidTestImplementation("com.squareup.okhttp3:okhttp-tls:4.12.0")
    }
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
