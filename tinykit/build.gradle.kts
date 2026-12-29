import java.util.Properties

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

fun resolveInstalledNdkVersion(): String? {
    (project.findProperty("tinyNdkVersion") as? String)?.takeIf { it.isNotBlank() }?.let { return it }
    val localProps = File(rootDir, "local.properties").takeIf { it.exists() }?.let { file ->
        Properties().apply { file.inputStream().use(::load) }
    }
    val sdkDir = localProps?.getProperty("sdk.dir")
        ?: System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: return null
    val ndkRoot = File(sdkDir, "ndk")
    return ndkRoot.listFiles()
        ?.filter { it.isDirectory && File(it, "source.properties").exists() }
        ?.map { it.name }
        ?.sorted()
        ?.lastOrNull()
}

val flutterRepoDir = listOf(
    File(rootDir, "vendor/flutter-repo/host/outputs/repo"),
    File(rootDir, "vendor/flutter-repo/outputs/repo"),
).firstOrNull { it.exists() } ?: File(rootDir, "vendor/flutter-repo/host/outputs/repo")
val hasFlutterReleaseAar = File(
    flutterRepoDir,
    "com/tiny/skyline_flutter/flutter_release/1.0/flutter_release-1.0.aar",
).exists()
val targetAbis = (project.findProperty("tinyAbis") as? String)
    ?.split(",")
    ?.map { it.trim() }
    ?.filter { it.isNotEmpty() }
    ?: listOf("arm64-v8a")

android {
    namespace = "com.tinydevkit.tinykit"
    compileSdk = 36
    resolveInstalledNdkVersion()?.let { ndkVersion = it }

    defaultConfig {
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        ndk {
            abiFilters += targetAbis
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

    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/java", "src/main/kotlin")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.webkit:webkit:1.12.1")

    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // UniFFI Kotlin bindings + direct Skyline C ABI JNA bindings
    implementation("net.java.dev.jna:jna:5.14.0@aar")

    // QuickJS service thread engine (Android + JVM)
    implementation("io.github.dokar3:quickjs-kt:1.0.0-alpha13")

    // Flutter Skyline Release AOT AAR (matches iOS physical-device AOT packaging)
    if (hasFlutterReleaseAar) {
        api("com.tiny.skyline_flutter:flutter_release:1.0")
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    testImplementation("net.java.dev.jna:jna:5.14.0")
    testImplementation("io.github.dokar3:quickjs-kt-jvm:1.0.0-alpha13")
}

configurations.configureEach {
    if (name.contains("UnitTestRuntimeClasspath", ignoreCase = true)) {
        exclude(group = "io.github.dokar3", module = "quickjs-kt-android")
    }
}
