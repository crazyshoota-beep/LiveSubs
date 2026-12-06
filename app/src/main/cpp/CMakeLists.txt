cmake_minimum_required(VERSION 3.22.1)
project(livesubs C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

# Always optimise: an unoptimised whisper build is ~10x slower, even in "debug" APKs.
set(CMAKE_C_FLAGS_DEBUG "-O3 -DNDEBUG -g0")
set(CMAKE_CXX_FLAGS_DEBUG "-O3 -DNDEBUG -g0")

# --- whisper.cpp (vendored, CPU only) ---
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER OFF CACHE BOOL "" FORCE)
set(WHISPER_ALL_WARNINGS OFF CACHE BOOL "" FORCE)
set(GGML_NATIVE OFF CACHE BOOL "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
set(GGML_BACKEND_DL OFF CACHE BOOL "" FORCE)

if (ANDROID_ABI STREQUAL "arm64-v8a")
    # Snapdragon 8 Gen 3 / Exynos 2400 (Galaxy S24) and most phones since ~2019
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16" CACHE STRING "" FORCE)
endif()

add_subdirectory(whisper.cpp)

# --- our JNI bridge ---
add_library(livesubs SHARED livesubs_jni.c)

if (ANDROID)
    find_library(LOG_LIB log)
    target_link_libraries(livesubs whisper ${LOG_LIB})
else()
    # host build (for compile testing only)
    target_link_libraries(livesubs whisper)
endif()

if (NOT CMAKE_BUILD_TYPE STREQUAL "Debug")
    target_compile_options(livesubs PRIVATE -O3)
endif()
