import com.android.build.api.variant.FilterConfiguration
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.compose.compiler)
}

// ---- Release signing ----
// `key.properties` is intentionally absent from version control. It must
// define: storeFile, storePassword, keyAlias, keyPassword.
val keystoreProps = Properties().apply {
    val file = rootProject.file("key.properties")
    if (file.exists()) {
        file.inputStream().use { load(it) }
    }
}

android {
    namespace = "com.photonp.ot"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    lint {
        // Lint's Kotlin analyzer throws while analysing the unit-test and androidTest
        // source sets (AGP 8.7.3 with Kotlin 2.0.21), a bug in lint rather than in the
        // code. Main sources are still linted.
        checkTestSources = false
    }

    defaultConfig {
        applicationId = "com.photonp.ot"
        // The lowest API any flavor targets. Each flavor sets its own minSdk below.
        minSdk = 22
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-alpha"

        testInstrumentationRunner = "com.photonp.ot.HiltTestRunner"
        vectorDrawables { useSupportLibrary = true }
    }

    signingConfigs {
        create("release") {
            if (keystoreProps.isNotEmpty()) {
                keyAlias = keystoreProps["keyAlias"] as String
                keyPassword = keystoreProps["keyPassword"] as String
                storeFile = file(keystoreProps["storeFile"] as String)
                storePassword = keystoreProps["storePassword"] as String
            }
            // Enable the modern signature schemes. v1 is retained for
            // API 29 compatibility; v2 and v3 cover API 30+.
            enableV1Signing = true
            enableV2Signing = true
            enableV3Signing = true
        }
    }

    // One APK per (SDK, ABI) pair. Each flavor is named for the Android SDK of the
    // devices it targets and sets that SDK as the minimum, so the APK installs on
    // that version and newer:
    //   api22   SDK 22   Android 5.1    Kindle Fire (KFSUWI)
    //   api24   SDK 24   Android 7.0    ASUS tablet (P00I)
    //   api30   SDK 30   Android 11     Nokia 7.2
    // Each APK file name carries its Android version. See the extension block below.
    // CameraX is 1.3.x so that the api22 flavor's minSdk (22) can merge.
    flavorDimensions += "generation"
    productFlavors {
        create("api22") {
            dimension = "generation"
            minSdk = 22
            versionCode = 3
        }
        create("api24") {
            dimension = "generation"
            minSdk = 24
            versionCode = 4
        }
        create("api30") {
            dimension = "generation"
            minSdk = 30
            versionCode = 5
        }
    }

    // One APK per CPU architecture, each carrying only its own native core.
    // The codec core is not built for x86 yet (NEON intrinsics), so there is no
    // emulator ABI.
    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
            isMinifyEnabled = false
            isDebuggable = true
            matchingFallbacks += listOf("release")
        }

        release {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            signingConfig = signingConfigs.getByName("release")

            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            freeCompilerArgs.addAll(
                "-opt-in=kotlin.RequiresOptIn",
                "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
                "-Xjvm-default=all"
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "/META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/*.kotlin_module",
                "kotlin/**",
            )
        }
        jniLibs {
            // useLegacyPackaging = true extracts the .so files at install
            // time. This is required for the Rust core because it uses
            // dlopen on a side-loaded helper library that expects to
            // find its sibling .so on the filesystem.
            useLegacyPackaging = true
        }
    }

    sourceSets["main"].jniLibs.srcDirs("src/main/jniLibs")
    sourceSets["main"].assets.srcDirs("src/main/assets")
}

ksp {
    arg("dagger.fastInit", "enabled")
    arg("dagger.formatGeneratedSource", "disabled")
}

// Android version names for APK file names, keyed by minimum API level.
val androidVersionNames = mapOf(22 to "5.1", 24 to "7.0", 30 to "11")

// Every output needs its own version code, or Play rejects the set. The code is
// the flavor's code times 10, plus 1 for armeabi-v7a or 2 for arm64-v8a.
androidComponents {
    onVariants { variant ->
        variant.outputs.forEach { output ->
            val abi = output.filters
                .firstOrNull { it.filterType == FilterConfiguration.FilterType.ABI }
                ?.identifier
            val abiDigit = when (abi) {
                "armeabi-v7a" -> 1
                "arm64-v8a" -> 2
                else -> 0
            }
            output.versionCode.set(output.versionCode.get() * 10 + abiDigit)
        }
    }
}

// Each APK is named for the Android version and ABI it targets, for example
// photonp-android7.0-api24-arm64-v8a-debug.apk. The variant API in AGP 8.7 has no
// output file name, so the legacy variant API sets it.
extensions.configure<com.android.build.gradle.AppExtension> {
    applicationVariants.all {
        val minApi = mergedFlavor.minSdkVersion?.apiLevel ?: 0
        val androidName = androidVersionNames[minApi] ?: "api$minApi"
        outputs.all {
            val apkOutput = this as com.android.build.gradle.api.ApkVariantOutput
            val abi = apkOutput.getFilter(com.android.build.VariantOutput.FilterType.ABI) ?: "all"
            apkOutput.outputFileName = "photonp-android$androidName-api$minApi-$abi-${buildType.name}.apk"
        }
    }
}

dependencies {
    // ---- Core ----
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.splashscreen)

    // ---- Compose ----
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)
    implementation(libs.androidx.navigation.compose)

    // ---- CameraX ----
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)
    implementation(libs.androidx.camera.extensions)

    // ---- Hilt ----
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.hilt.navigation.compose)

    // ---- Coroutines / serialization / I/O ----
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.datetime)
    implementation(libs.okio)
    implementation(libs.androidx.datastore.preferences)

    // ---- ML runtime (LiteRT / TFLite) ----
    implementation(libs.tensorflow.lite)
    implementation(libs.tensorflow.lite.gpu)
    implementation(libs.tensorflow.lite.gpu.api)

    // ---- Permissions ----
    implementation(libs.accompanist.permissions)

    // ---- Lifecycle service ----
    implementation(libs.androidx.lifecycle.service)

    // ---- Debug tooling ----
    debugImplementation(libs.androidx.compose.ui.tooling)

    // ---- Test ----
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.turbine)
    testImplementation(libs.kotest.runner.junit5)
    testImplementation(libs.kotest.assertions.core)
    testImplementation(libs.kotest.property)

    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.hilt.android.testing)
    kspAndroidTest(libs.hilt.compiler)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// ---- Native core ----
// libphotonp_core.so for each ABI is built with cargo-ndk into src/main/jniLibs
// before the JNI libraries are merged. The step is skipped when both files exist.
// Pass -PrebuildNative to rebuild them. A fresh clone needs:
//   cargo install cargo-ndk
//   rustup target add aarch64-linux-android armv7-linux-androideabi
// plus the NDK named by ndkVersion above.
val nativeTargets = linkedMapOf(
    "arm64-v8a" to "aarch64-linux-android",
    "armeabi-v7a" to "armv7-linux-androideabi",
)
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")
val rebuildNative = providers.gradleProperty("rebuildNative").isPresent

val buildNativeCore = tasks.register<Exec>("buildNativeCore") {
    group = "build"
    description = "Builds libphotonp_core.so for arm64-v8a and armeabi-v7a into src/main/jniLibs."
    workingDir = rootProject.file("../core")
    commandLine(
        "cargo", "ndk",
        *nativeTargets.keys.flatMap { listOf("-t", it) }.toTypedArray(),
        "-o", jniLibsDir.asFile.absolutePath,
        "build", "--release", "--lib",
    )
    // Captured as plain values. The configuration cache cannot store a reference to
    // the script, and a lambda that reads a script property would hold one.
    val rebuild = rebuildNative
    val libsDir = jniLibsDir.asFile
    val abis = nativeTargets.keys.toList()
    onlyIf {
        rebuild || abis.any { libsDir.resolve("$it/libphotonp_core.so").exists() == false }
    }
    doFirst {
        val cargoNdkWorks = runCatching {
            ProcessBuilder("cargo", "ndk", "--version").redirectErrorStream(true).start().waitFor() == 0
        }.getOrDefault(false)
        if (!cargoNdkWorks) {
            throw GradleException(
                "The Rust core is missing from src/main/jniLibs and cargo-ndk is not installed. " +
                    "Run: cargo install cargo-ndk, then rustup target add aarch64-linux-android armv7-linux-androideabi",
            )
        }
    }
}

// The JNI libraries are merged into every variant's APK, so the native build runs first.
tasks.matching { it.name.matches(Regex("merge.*JniLibFolders")) }.configureEach {
    dependsOn(buildNativeCore)
}

tasks.withType<Test> {
    useJUnitPlatform()
    // The JNI tests load the host build of the Rust core. Build it first with
    // `cargo build --release` in core/. Without it, those tests are not registered.
    systemProperty(
        "java.library.path",
        rootProject.file("../core/target/release").absolutePath,
    )
}
