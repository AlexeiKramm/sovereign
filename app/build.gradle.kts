import java.util.Properties

plugins {
  alias(libs.plugins.android.application)
  alias(libs.plugins.compose.compiler)
  alias(libs.plugins.kotlin.serialization)
}

/**
 * Release signing. The key material never lives in the repository:
 * `keystore.properties` (gitignored) is read when present, otherwise the same
 * four values are taken from the environment so a CI runner can sign without a
 * file. With neither, the release build still succeeds and produces an
 * *unsigned* APK, so a fresh clone always builds.
 *
 * Generate the key once, outside the repository, and keep a backup:
 *   keytool -genkeypair -v -keystore sovereign-release.jks \
 *     -alias sovereign -keyalg RSA -keysize 4096 -validity 10000
 * then create keystore.properties (see RELEASE-CHECKLIST.md) with
 * storeFile / storePassword / keyAlias / keyPassword.
 */
val keystoreProperties = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}

fun signingValue(key: String, env: String): String? =
    keystoreProperties.getProperty(key) ?: System.getenv(env)

val releaseStoreFile = signingValue("storeFile", "SOVEREIGN_STORE_FILE")
val hasReleaseKey = releaseStoreFile != null && rootProject.file(releaseStoreFile).exists()

android {
    namespace = "io.github.alexeikramm.sovereign"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.alexeikramm.sovereign"
        minSdk = 30
        targetSdk = 36
        versionCode = 2
        versionName = "0.1.1"

        // The local tier's runtime AAR carries four ABIs (arm64-v8a, armeabi-v7a, x86, x86_64)
        // at ~48 MB. The target device is arm64 (D-009) and there is no usable emulator on the
        // build host (/dev/kvm is root-only), so the other three are dead weight
        // in the APK. Re-add x86_64 here if a software-emulated AVD ever becomes useful.
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasReleaseKey) {
            create("release") {
                storeFile = rootProject.file(releaseStoreFile!!)
                storePassword = signingValue("storePassword", "SOVEREIGN_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "SOVEREIGN_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "SOVEREIGN_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (hasReleaseKey) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                logger.lifecycle(
                    "No keystore.properties and no SOVEREIGN_STORE_FILE: " +
                        "building an UNSIGNED release APK."
                )
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
      compose = true
      aidl = false
      buildConfig = false
      shaders = false
    }

    packaging {
      jniLibs {
        // Qualcomm QNN / LiteRT NPU dispatch libraries (libLiteRtDispatch_Qualcomm.so,
        // libQnnHtp*.so) must be extracted to nativeLibraryDir so Backend.NPU can load them.
        useLegacyPackaging = true
      }
      resources {
        excludes += "/META-INF/{AL2.0,LGPL2.1}"
        // BouncyCastle ships the same LICENSE/NOTICE text in all three jars; the app already
        // excludes other bundled licence texts and does not rely on them at runtime.
        excludes += "/META-INF/LICENSE.md"
        excludes += "/META-INF/NOTICE.md"
      }
    }

    sourceSets {
        getByName("main") {
            assets.directories.add("${rootDir}/fixtures")
        }
    }

    lint {
      disable += "PropertyEscape"
    }
}

kotlin {
    jvmToolchain(17)
}

/**
 * A missing AAR is the one failure mode a fresh clone hits, and Gradle's own "file not found"
 * message does not say what to do about it. Fetch it with tools/fetch_sherpa_aar.sh.
 *
 * Declared before `dependencies` on purpose: Kotlin script properties initialise in source order,
 * and the dependency block below runs immediately, so a declaration further down would be null.
 */
val sherpaOnnxVersion = libs.versions.sherpaOnnx.get()
val sherpaOnnxAar = layout.projectDirectory.file("libs/sherpa-onnx-$sherpaOnnxVersion.aar")
require(sherpaOnnxAar.asFile.exists()) {
    "Missing ${sherpaOnnxAar.asFile}. Run tools/fetch_sherpa_aar.sh (downloads sherpa-onnx " +
        "$sherpaOnnxVersion, ~48 MB, sha256-verified)."
}

dependencies {
  val composeBom = platform(libs.androidx.compose.bom)
  implementation(composeBom)
  androidTestImplementation(composeBom)

  // Core Android dependencies
  implementation(libs.androidx.core.ktx)
  implementation(libs.androidx.lifecycle.runtime.ktx)
  implementation(libs.androidx.activity.compose)

  // Arch Components
  implementation(libs.androidx.lifecycle.runtime.compose)
  implementation(libs.androidx.lifecycle.viewmodel.compose)

  // Durable background model downloads (foreground worker + notification + retry).
  implementation(libs.androidx.work.runtime.ktx)

  // Compose
  implementation(libs.androidx.compose.ui)
  implementation(libs.androidx.compose.ui.tooling.preview)
  implementation(libs.androidx.compose.material3)
  implementation("androidx.compose.material:material-icons-core")
  implementation("androidx.compose.material:material-icons-extended")
  // M3 Dynamic Color generation from arbitrary seed colors (D-063)
  implementation("com.materialkolor:material-kolor:2.0.2")
  // Tooling
  debugImplementation(libs.androidx.compose.ui.tooling)
  // Instrumented tests
  androidTestImplementation(libs.androidx.compose.ui.test.junit4)
  debugImplementation(libs.androidx.compose.ui.test.manifest)

  // Local tests: jUnit, coroutines, Android runner
  testImplementation(libs.junit)
  testImplementation(libs.kotlinx.coroutines.test)

  // Instrumented tests: jUnit rules and runners
  androidTestImplementation(libs.androidx.test.core)
  androidTestImplementation(libs.androidx.test.ext.junit)
  androidTestImplementation(libs.androidx.test.runner)
  androidTestImplementation(libs.androidx.test.espresso.core)

  // Navigation
  implementation(libs.androidx.navigation3.ui)
  implementation(libs.androidx.navigation3.runtime)
  implementation(libs.androidx.lifecycle.viewmodel.navigation3)

  // v1: talking to local-voice-stack (PLAN §14).
  // HTTP itself is java.net.HttpURLConnection on purpose: okhttp-android 5.5.0 requires
  // compileSdk 37, and this project stays on the template's AGP 9.0.1 / compileSdk 36 so that a
  // normal Android Studio can open it. The multipart body is ours (net/MultipartForm.kt), which
  // also makes the wire format unit-testable.
  implementation(libs.kotlinx.serialization.json)

  // Phone-as-desktop-server transport (Chunk 1b, D-111): Java-WebSocket hosts the pinned wss://
  // endpoint and bcpkix signs the persisted self-signed server certificate.
  implementation(libs.java.websocket)
  implementation(libs.bouncycastle.prov)
  implementation(libs.bouncycastle.pkix)

  // v2 local tier: the on-device streaming ASR runtime (D-020, D-026). Not a Maven coordinate —
  // see tools/fetch_sherpa_aar.sh, which pins the same version as the catalog entry above.
  implementation(files(sherpaOnnxAar))

  // On-device LLM cleanup runtime: Google LiteRT-LM (GPU/CPU + Qualcomm Hexagon NPU on npu-sm8850)
  implementation("com.google.ai.edge.litertlm:litertlm-android:0.20.0")
  implementation("com.google.ai.edge.litert:litert-npu-runtime-qualcomm:2.4.1")
  implementation("com.qualcomm.qti:qnn-runtime:2.52.0")
}
