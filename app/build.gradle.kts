import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val tinyAsrNdkVersion = "28.2.13676358"
val tinyAsrTargetDir = layout.buildDirectory.dir("rust/tinyasr")

android {
    namespace = "com.diego.awedio"
    compileSdk = 37
    ndkVersion = tinyAsrNdkVersion

    defaultConfig {
        applicationId = "com.diego.awedio"
        minSdk = 26
        targetSdk = 36
        versionCode = (project.findProperty("versionCode") as? String)?.toIntOrNull() ?: 1
        versionName = (project.findProperty("versionName") as? String) ?: "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += listOf(
                    "-DANDROID_STL=c++_shared",
                    "-DTINYASR_TARGET_DIR=${tinyAsrTargetDir.get().asFile.absolutePath}"
                )
            }
        }
        ndk {
            abiFilters += setOf("armeabi-v7a", "arm64-v8a")
        }
    }

    signingConfigs {
        create("release") {
            val keystoreFile = file("release.keystore")
            if (keystoreFile.exists()) {
                storeFile = keystoreFile
                storePassword = System.getenv("KEYSTORE_PASSWORD") ?: (project.findProperty("KEYSTORE_PASSWORD") as? String) ?: ""
                keyAlias = System.getenv("KEY_ALIAS") ?: (project.findProperty("KEY_ALIAS") as? String) ?: ""
                keyPassword = System.getenv("KEY_PASSWORD") ?: (project.findProperty("KEY_PASSWORD") as? String) ?: ""
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            val keystoreFile = file("release.keystore")
            if (keystoreFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                signingConfig = signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

val tinyAsrSourceDir = File(rootProject.projectDir, "external/tinyasr")
val tinyAsrCargoTargetDir = tinyAsrTargetDir.get().asFile
val tinyAsrSdkDir = sequenceOf(
    System.getenv("ANDROID_HOME"),
    System.getenv("ANDROID_SDK_ROOT"),
    File(rootProject.projectDir, "local.properties").takeIf { it.exists() }?.let { props ->
        Properties().apply { props.inputStream().use { load(it) } }.getProperty("sdk.dir")
    }
).filterNotNull().map { File(it) }.firstOrNull { it.isDirectory }
val tinyAsrNdkDir = tinyAsrSdkDir?.let { File(it, "ndk/$tinyAsrNdkVersion") }
val tinyAsrToolchainBin = tinyAsrNdkDir?.let { ndk ->
    File(ndk, "toolchains/llvm/prebuilt").listFiles()
        ?.firstOrNull { File(it, "bin").isDirectory }
        ?.let { File(it, "bin") }
}
val tinyAsrCargoExecutable = System.getenv("CARGO")
    ?: sequenceOf(
        File(System.getProperty("user.home"), ".cargo/bin/cargo"),
        File("/usr/local/cargo/bin/cargo")
    ).firstOrNull { it.canExecute() }?.absolutePath
    ?: "cargo"

val tinyAsrTargets = listOf(
    Triple("aarch64-linux-android", "aarch64-linux-android26-clang", null),
    Triple("armv7-linux-androideabi", "armv7a-linux-androideabi26-clang", "-C target-feature=+neon,+vfp4")
)

val buildTinyAsrTasks = tinyAsrTargets.map { (triple, clangName, extraRustFlags) ->
    val clangPath = tinyAsrToolchainBin?.let { File(it, clangName).absolutePath }
        ?: "missing-ndk-$clangName"
    val llvmArPath = tinyAsrToolchainBin?.let { File(it, "llvm-ar").absolutePath } ?: "llvm-ar"
    val envKey = "CARGO_TARGET_" + triple.uppercase().replace('-', '_')
    val ccKey = triple.replace('-', '_')
    val outputLib = File(tinyAsrCargoTargetDir, "$triple/release/libtinyasr.a")
    tasks.register<Exec>("buildTinyAsrNative_${triple.replace('-', '_')}") {
        group = "build"
        description = "Cross-compiles tinyasr for $triple"
        workingDir = tinyAsrSourceDir
        inputs.dir(File(tinyAsrSourceDir, "src"))
        inputs.file(File(tinyAsrSourceDir, "Cargo.toml"))
        inputs.dir(File(tinyAsrSourceDir, "include"))
        outputs.file(outputLib)
        environment("CARGO_TARGET_DIR", tinyAsrCargoTargetDir.absolutePath)
        environment("${envKey}_LINKER", clangPath)
        environment("${envKey}_AR", llvmArPath)
        environment("CC_$ccKey", clangPath)
        environment("AR_$ccKey", llvmArPath)
        if (extraRustFlags != null) {
            val existingFlags = System.getenv("RUSTFLAGS")?.takeIf { it.isNotBlank() }
            environment("RUSTFLAGS", listOfNotNull(existingFlags, extraRustFlags).joinToString(" "))
        }
        commandLine(
            tinyAsrCargoExecutable,
            "build",
            "--release",
            "--features",
            "c-api",
            "--target",
            triple,
            "--manifest-path",
            File(tinyAsrSourceDir, "Cargo.toml").absolutePath
        )
    }
}

val buildTinyAsrNative = tasks.register("buildTinyAsrNative") {
    group = "build"
    description = "Cross-compiles tinyasr (Rust) for the Android ABIs"
    dependsOn(buildTinyAsrTasks)
}

tasks.named("preBuild") {
    dependsOn(buildTinyAsrNative)
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation("androidx.compose.material:material-icons-extended")
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)

    // Room Database
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    annotationProcessor(libs.androidx.room.compiler)

    testImplementation(libs.junit)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
