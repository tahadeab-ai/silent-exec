plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

val emulatorSmoke = providers.gradleProperty("silentexecEmulatorSmoke").orNull == "true"
if (emulatorSmoke) {
    require(gradle.startParameter.taskNames in listOf(
        listOf(":app:assembleDebug"),
        listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest")
    )) {
        "The emulator ABI is restricted to explicit debug app and test assembly"
    }
}

// Only a disposable x86_64 API31 debug qualification build may contain
// an active strict-click fixture. Normal debug/release are hard-disabled.
val strictClickFixture = providers.gradleProperty("silentexecStrictClickFixture").orNull == "true"
val strictClickInferenceDiagnostic = providers.gradleProperty("silentexecStrictClickInferenceDiagnostic").orNull == "true"
require(!strictClickInferenceDiagnostic || strictClickFixture) { "Inference diagnostic requires the strict synthetic fixture profile" }
val strictClickCorrelationDiagnostic = providers.gradleProperty("silentexecStrictClickCorrelationDiagnostic").orNull == "true"
require(!strictClickCorrelationDiagnostic || (strictClickFixture && !strictClickInferenceDiagnostic)) {
    "Correlation diagnostic requires its own strict synthetic fixture build"
}
val strictClickSigner = providers.gradleProperty("silentexecStrictClickSigner").orNull.orEmpty()
if (strictClickFixture) {
    require(emulatorSmoke && gradle.startParameter.taskNames ==
        listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest")) {
        "Strict click fixture requires exact debug app + instrumentation assembly"
    }
    require(strictClickSigner.matches(Regex("[0-9a-f]{64}"))) {
        "Strict click fixture requires the exact disposable target certificate SHA-256"
    }
} else require(strictClickSigner.isEmpty()) { "Unexpected strict click signer outside fixture build" }

val unsignedReleaseInventory = providers.gradleProperty("silentexecUnsignedInventory").orNull == "true"
check(!unsignedReleaseInventory || System.getenv("ANDROID_KEYSTORE_PATH").isNullOrBlank()) {
    "Release verification inventory must not use a signing keystore"
}

android {
    namespace = "com.silentexec.android"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    defaultConfig {
        applicationId = "com.silentexec.android"
        minSdk = 26
        targetSdk = 35
        versionCode = 39
        versionName = "6.8.5"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "CACTUS_TELEMETRY", "\"0\"")
        buildConfigField("boolean", "STRICT_CLICK_FIXTURE", strictClickFixture.toString())
        buildConfigField("boolean", "STRICT_CLICK_INFERENCE_DIAGNOSTIC", strictClickInferenceDiagnostic.toString())
        buildConfigField("boolean", "STRICT_CLICK_CORRELATION_DIAGNOSTIC", strictClickCorrelationDiagnostic.toString())
        buildConfigField("String", "STRICT_CLICK_FIXTURE_SIGNER", "\"$strictClickSigner\"")

        ndk {
            abiFilters += if (emulatorSmoke) "x86_64" else "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
            }
        }
    }

    signingConfigs {
        create("release") {
            val ksPath = System.getenv("ANDROID_KEYSTORE_PATH")
            if (!ksPath.isNullOrEmpty() && file(ksPath).exists()) {
                storeFile = file(ksPath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            signingConfig = if (unsignedReleaseInventory) null else signingConfigs.getByName("release")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        viewBinding = true
        buildConfig = true
        aidl = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.18.0")
    implementation("com.google.mlkit:text-recognition:16.0.1")

    debugImplementation("androidx.compose.ui:ui-tooling")

    androidTestImplementation(composeBom)
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
