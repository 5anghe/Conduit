pluginManagement {
    val flutterSdk = System.getenv("FLUTTER_ROOT")?.takeIf(String::isNotBlank)
        ?: error("Set FLUTTER_ROOT to the Flutter 3.50.1 SDK directory.")
    val flutterGradle = file("$flutterSdk/packages/flutter_tools/gradle")
    require(flutterGradle.isDirectory) { "Flutter Gradle plugin not found at $flutterGradle" }
    includeBuild(flutterGradle)

    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

rootProject.name = "ConcordAndroid"
include(":app")
