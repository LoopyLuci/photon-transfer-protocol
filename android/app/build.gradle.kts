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
    namespace = "com.protonp.ot"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.protonp.ot"
        // API 28 covers Android 9 devices such as the Kindle Fire tested here.
        minSdk = 28
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0-alpha"

        testInstrumentationRunner = "com.protonp.ot.HiltTestRunner"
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

    // One APK per (generation, ABI) pair. A generation flavor sets the minimum
    // API level, so each APK installs only on the devices it was built for:
    //   legacy  API 28+  Android 9 to 11, including the Kindle Fire (API 28)
    //   modern  API 31+  Android 12 and newer
    flavorDimensions += "generation"
    productFlavors {
        create("legacy") {
            dimension = "generation"
            minSdk = 28
            versionCode = 1
        }
        create("modern") {
            dimension = "generation"
            minSdk = 31
            versionCode = 2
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

tasks.withType<Test> {
    useJUnitPlatform()
    // The JNI tests load the host build of the Rust core. Build it first with
    // `cargo build --release` in core/. Without it, those tests are not registered.
    systemProperty(
        "java.library.path",
        rootProject.file("../core/target/release").absolutePath,
    )
}
