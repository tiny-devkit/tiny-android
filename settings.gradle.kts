pluginManagement {
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.PREFER_SETTINGS)
    val flutterRepo = listOf(
        File(rootDir, "vendor/flutter-repo/host/outputs/repo"),
        File(rootDir, "vendor/flutter-repo/outputs/repo"),
    ).firstOrNull { it.exists() }
    val storageUrl = System.getenv("FLUTTER_STORAGE_BASE_URL") ?: "https://storage.flutter-io.cn"
    repositories {
        maven { url = uri("https://maven.aliyun.com/repository/google") }
        maven { url = uri("https://maven.aliyun.com/repository/public") }
        google()
        mavenCentral()
        if (flutterRepo != null) {
            maven {
                url = flutterRepo.toURI()
            }
        }
        maven {
            url = uri("$storageUrl/download.flutter.io")
        }
    }
}

rootProject.name = "TinyAndroid"
include(":tinykit")
include(":app")
