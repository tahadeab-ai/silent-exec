cmake_minimum_required(VERSION 3.22.1)
project(silentexec_whisper_abi_probe LANGUAGES C CXX)

if(NOT ANDROID)
    message(FATAL_ERROR "Android cross-compile fixture only")
endif()
if(NOT DEFINED WHISPER_SOURCE_DIR)
    message(FATAL_ERROR "Pinned whisper.cpp source required")
endif()

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_CUDA OFF CACHE BOOL "" FORCE)
set(GGML_VULKAN OFF CACHE BOOL "" FORCE)
set(GGML_CPU_ALL_VARIANTS OFF CACHE BOOL "" FORCE)
add_subdirectory("${WHISPER_SOURCE_DIR}" whisper)

add_library(silentexec_whisper_small_bridge SHARED whisper_bridge.cpp)
target_link_libraries(silentexec_whisper_small_bridge PRIVATE whisper log)
# Two separate ggml revisions may exist in a future Android app. Keep this
# statically linked whisper/ggml private; JNI is the only exported boundary.
target_link_options(silentexec_whisper_small_bridge PRIVATE
    "-Wl,--exclude-libs,ALL"
    "-Wl,--version-script=${CMAKE_CURRENT_SOURCE_DIR}/exports.map"
    "-Wl,--no-undefined"
)
set_property(TARGET silentexec_whisper_small_bridge APPEND PROPERTY LINK_DEPENDS "${CMAKE_CURRENT_SOURCE_DIR}/exports.map")
