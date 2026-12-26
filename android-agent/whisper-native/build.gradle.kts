plugins {
    id("com.android.library")
}

val emulatorSmoke = providers.gradleProperty("silentexecEmulatorSmoke").orNull == "true"
// The app also enforces this; keep the independent module fail-closed if
// someone invokes its tasks directly with the emulator property.
if (emulatorSmoke) {
    require(gradle.startParameter.taskNames in listOf(
        listOf(":app:assembleDebug"),
        listOf(":app:assembleDebug", ":app:assembleDebugAndroidTest")
    )) { "The Whisper x86 ABI is restricted to explicit debug emulator assembly" }
}

android {
    namespace = "com.silentexec.android.whispernative"
    compileSdk = 35
    ndkVersion = "27.3.13750724"

    defaultConfig {
        minSdk = 26
        ndk {
            abiFilters += if (emulatorSmoke) "x86_64" else "arm64-v8a"
        }
        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17"
                arguments += "-DANDROID_STL=c++_static"
                arguments += "-DSILENTEXEC_WHISPER_EMULATOR_SMOKE=${if (emulatorSmoke) "ON" else "OFF"}"
                targets += "silentexec_whisper_small_native"
            }
        }
    }
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }
}
