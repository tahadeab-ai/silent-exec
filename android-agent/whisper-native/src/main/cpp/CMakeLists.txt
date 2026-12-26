cmake_minimum_required(VERSION 3.22.1)
project(silentexec_whisper_native LANGUAGES C CXX)

if(NOT ANDROID)
    message(FATAL_ERROR "Whisper JNI is only built for Android")
endif()
if(ANDROID_ABI STREQUAL "x86_64")
    if(NOT SILENTEXEC_WHISPER_EMULATOR_SMOKE)
        message(FATAL_ERROR "x86_64 is for explicit isolated emulator builds only")
    endif()
    # Same verified guest instruction baseline as the prior native fixture.
    set(GGML_SSE42 ON CACHE BOOL "" FORCE)
    set(GGML_AVX ON CACHE BOOL "" FORCE)
    set(GGML_F16C ON CACHE BOOL "" FORCE)
    set(GGML_AVX2 OFF CACHE BOOL "" FORCE)
    set(GGML_FMA OFF CACHE BOOL "" FORCE)
    set(GGML_BMI2 OFF CACHE BOOL "" FORCE)
elseif(NOT ANDROID_ABI STREQUAL "arm64-v8a")
    message(FATAL_ERROR "Unsupported Whisper JNI ABI")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_USE_SYSTEM_GGML OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)

include(FetchContent)
# Exact engine from the already verified isolated Whisper JNI fixtures.
# Source archive hash was checked against codeload for this immutable commit.
FetchContent_Declare(
    whisper_src
    URL https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/2eeeba56e9edd762b4b38467bab96c2517163158
    DOWNLOAD_NAME whisper-src.tar.gz
    URL_HASH SHA256=089b898aa83b24a8321e0fd554eeb0967fb03dd687e27f6374c72d3363b5b429
)
FetchContent_MakeAvailable(whisper_src)
# This module has its own independent CMake cache. Refuse shared upstream
# targets: the app has another independently pinned llama/ggml revision.
foreach(dependency IN ITEMS whisper ggml ggml-base ggml-cpu)
    get_target_property(dependency_type ${dependency} TYPE)
    if(NOT dependency_type STREQUAL "STATIC_LIBRARY")
        message(FATAL_ERROR "Expected private static Whisper dependency: ${dependency}")
    endif()
endforeach()

add_library(silentexec_whisper_small_native SHARED whisper_native.cpp)
target_link_libraries(silentexec_whisper_small_native PRIVATE whisper log)
target_link_options(silentexec_whisper_small_native PRIVATE
    "-Wl,--exclude-libs,ALL"
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
    "-Wl,--no-undefined"
)
set_property(TARGET silentexec_whisper_small_native APPEND PROPERTY LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
