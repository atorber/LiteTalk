import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// ---------------------------------------------------------------- shared core
// The Rust protocol bridge is shared with the iOS app and lives at the
// repository root. Only the NDK toolchain and the target triple differ.
val rustRepoRoot: File = rootProject.projectDir.parentFile
val rustCrate = "xiaomei-protocol-bridge"
val rustLibName = "libxiaomei_protocol_bridge.a"
val androidApi = 26

val abiToRustTarget = linkedMapOf(
    "arm64-v8a" to "aarch64-linux-android",
    "x86_64" to "x86_64-linux-android",
    "armeabi-v7a" to "armv7-linux-androideabi",
)

// Default: the one ABI validated on hardware. Add more with
//   ./gradlew assembleDebug -Plitetalk.abis=arm64-v8a,x86_64
// after `rustup target add <triple> --toolchain 1.93.1`.
val androidAbis: List<String> =
    (findProperty("litetalk.abis") as String?)
        ?.split(',')
        ?.map(String::trim)
        ?.filter(String::isNotEmpty)
        ?: listOf("arm64-v8a")

androidAbis.forEach {
    require(abiToRustTarget.containsKey(it)) {
        "Unknown ABI '$it'. Expected one of ${abiToRustTarget.keys.joinToString()}."
    }
}

val ndkHostTag = when {
    System.getProperty("os.name").lowercase().contains("mac") -> "darwin-x86_64"
    System.getProperty("os.name").lowercase().contains("linux") -> "linux-x86_64"
    else -> error("Unsupported build host for the Android NDK")
}

fun cargoBinary(): String {
    val local = File(System.getProperty("user.home"), ".cargo/bin/cargo")
    return if (local.canExecute()) local.absolutePath else "cargo"
}

/** Per-ABI static libraries, keyed by Android ABI so CMake can pick one. */
val rustLibDir: File = layout.buildDirectory.dir("rust").get().asFile
val cargoTargetDir: File = layout.buildDirectory.dir("cargo-target").get().asFile

val cargoBuild by tasks.registering {
    group = "rust"
    description = "Builds the shared Rust protocol bridge for ${androidAbis.joinToString()}."

    val ndkRoot = File(android.sdkDirectory, "ndk/${android.ndkVersion}")
    val llvmBin = File(ndkRoot, "toolchains/llvm/prebuilt/$ndkHostTag/bin")
    val cargo = cargoBinary()

    doLast {
        rustLibDir.mkdirs()
        cargoTargetDir.mkdirs()
        for (abi in androidAbis) {
            val target = abiToRustTarget.getValue(abi)
            // NDK clang driver names: aarch64-linux-android<api>-clang, but
            // the armv7 Rust triple spells its CPU as armv7a in the driver.
            val clangPrefix = if (target.startsWith("armv7")) "armv7a-linux-androideabi" else target
            val cc = File(llvmBin, "$clangPrefix$androidApi-clang")
            check(cc.canExecute()) {
                "Android NDK ${android.ndkVersion} toolchain missing: expected $cc. " +
                    "Install it with sdkmanager --install 'ndk;${android.ndkVersion}'."
            }
            val envTarget = target.uppercase().replace('-', '_')
            val process = ProcessBuilder(
                cargo, "build", "--locked", "--release",
                "-p", rustCrate, "--target", target,
                "--target-dir", cargoTargetDir.absolutePath,
            )
                .directory(File(rustRepoRoot, "rust"))
                .redirectErrorStream(true)
                .also { builder ->
                    val env = builder.environment()
                    env["CC_${target.replace('-', '_')}"] = cc.absolutePath
                    env["AR_${target.replace('-', '_')}"] = File(llvmBin, "llvm-ar").absolutePath
                    env["CARGO_TARGET_${envTarget}_LINKER"] = cc.absolutePath
                    env["ANDROID_NDK_HOME"] = ndkRoot.absolutePath
                }
                .start()

            val output = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            check(code == 0) { "cargo build failed for $target (exit $code):\n$output" }

            val built = File(cargoTargetDir, "$target/release/$rustLibName")
            check(built.isFile) { "Cargo did not produce ${built.path}" }
            val destination = File(rustLibDir, "$abi/$rustLibName")
            destination.parentFile.mkdirs()
            built.copyTo(destination, overwrite = true)
            logger.lifecycle("Rust core → ${destination.relativeTo(projectDir)} (${built.length() / 1_048_576} MiB)")
        }
    }
}

android {
    namespace = "dev.agentwechat.litetalk"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "dev.agentwechat.litetalk"
        minSdk = androidApi
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk { abiFilters += androidAbis }

        externalNativeBuild {
            cmake {
                arguments += "-DRUST_LIB_DIR=${rustLibDir.absolutePath}"
                cFlags += "-std=c11"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    buildTypes {
        debug { isMinifyEnabled = false }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging { jniLibs { useLegacyPackaging = false } }

    // The instrumented tests feed the real protocol fixtures to the JNI hooks,
    // so they are read from the shared Fixtures/ directory instead of a copy.
    sourceSets.getByName("androidTest") {
        assets.srcDir(File(rustRepoRoot, "Fixtures"))
    }
}

kotlin { jvmToolchain(17) }

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.biometric:biometric:1.1.0")
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // PiliPlus playback kernel: replace android.widget.VideoView with AndroidX Media3 (ExoPlayer).
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-dash:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")

    // Instrumentation only: proves the host callbacks on hardware.
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    // PyPrimitives semantics tests (createComposeRule) run on device.
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.10.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}

// Cargo must finish before CMake configures the JNI target.
tasks.named("preBuild") { dependsOn(cargoBuild) }
