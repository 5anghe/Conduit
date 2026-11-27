import java.nio.ByteBuffer
import java.nio.ByteOrder

plugins {
    id("com.android.application")
    id("dev.flutter.flutter-gradle-plugin")
}

val supportedAbis = mapOf(
    "arm64-v8a" to 183,
    "x86_64" to 62,
)
val selectedAbis = providers.gradleProperty("concordAbis")
    .map { value -> value.split(',').map(String::trim).toSet() }
    .getOrElse(supportedAbis.keys)
require(selectedAbis.isNotEmpty() && selectedAbis.all { it in supportedAbis }) {
    "Set -PconcordAbis to a comma-separated selection of ${supportedAbis.keys.joinToString()}"
}
val localSigning = providers.gradleProperty("concordLocalSigning").map(String::toBooleanStrict).getOrElse(false)
val pubspec = providers.fileContents(rootProject.layout.projectDirectory.file("flutter/pubspec.yaml")).asText.get()
val releaseVersion = Regex("""(?m)^version: (\d+\.\d+\.\d+)\+(\d+)\s*$""").find(pubspec)
    ?: error("Expected version: major.minor.patch+build in flutter/pubspec.yaml")

android {
    namespace = "org.concord.android"
    compileSdk = 36
    buildToolsVersion = "36.0.0"
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.wanghe.conduit"
        minSdk = 26
        targetSdk = 36
        versionCode = releaseVersion.groupValues[2].toInt()
        versionName = releaseVersion.groupValues[1]

        externalNativeBuild {
            cmake {
                abiFilters.addAll(selectedAbis)
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include(*selectedAbis.toTypedArray())
            isUniversalApk = false
        }
    }

    buildTypes {
        release {
            if (localSigning) {
                signingConfig = signingConfigs.getByName("debug")
            }
        }
    }

    sourceSets["main"].assets.directories.add("../third-party")

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }
}

flutter {
    source = "../flutter"
}

dependencies {
    constraints {
        implementation("androidx.annotation:annotation-experimental:1.6.0") {
            because("Older AndroidX opt-in lint checks crash with AGP 9.2.1")
        }
    }
    implementation("com.android.tools.smali:smali-dexlib2:3.0.10") {
        exclude(group = "com.google.guava", module = "guava")
    }
    implementation("org.snakeyaml:snakeyaml-engine:2.10")
    testImplementation("junit:junit:4.13.2")
}

val coreLibraries = selectedAbis.associateWith { abi ->
    layout.projectDirectory.file("src/main/jniLibs/$abi/libconcord.so").asFile
}
val verifyConcordCore = tasks.register("verifyConcordCore") {
    inputs.files(coreLibraries.values)
    doLast {
        for ((abi, library) in coreLibraries) {
            check(library.isFile) {
                "Missing Concord core for $abi at $library. Build the Android core before packaging."
            }
            val header = library.inputStream().use { it.readNBytes(20) }
            val elf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            check(header.size == 20 && elf.getInt(0) == 0x464C457F &&
                header[4].toInt() == 2 && header[5].toInt() == 1 &&
                elf.getShort(16).toInt() == 3 && elf.getShort(18).toInt() == supportedAbis.getValue(abi)
            ) {
                "$library must be an ELF shared library for $abi."
            }
        }
    }
}

androidComponents.onVariants { variant ->
    val variantName = variant.name.replaceFirstChar(Char::uppercaseChar)
    // Kotlin compilation can run while Rust produces the core libraries.
    tasks.named { it == "merge${variantName}JniLibFolders" }.configureEach {
        dependsOn(verifyConcordCore)
    }
}
