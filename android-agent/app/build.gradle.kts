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

// Isolated instrumentation-only Compose fixture, never enabled for normal app or release builds.
val voiceCatalogComposeFixture = providers.gradleProperty("silentexecVoiceCatalogComposeFixture").orNull == "true"
if (voiceCatalogComposeFixture) {
    require(emulatorSmoke && gradle.startParameter.taskNames ==
        listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest")) {
        "Compose catalog fixture requires isolated emulator debug test assembly"
    }
}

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
        versionCode = 38
        versionName = "6.8.4"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "CACTUS_TELEMETRY", "\"0\"")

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

    if (voiceCatalogComposeFixture) {
        sourceSets.getByName("androidTest").java.srcDir("src/voiceCatalogComposeAndroidTest/java")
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

    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("junit:junit:4.13.2")
    if (voiceCatalogComposeFixture) {
        // Exact 1.7.5 matches the project\u0027s existing Compose BOM 2024.10.01.
        // Test APK only; the fixture launches the real existing MainActivity,
        // so no debug/production ui-test manifest dependency is needed.
        androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.7.5")
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
}
