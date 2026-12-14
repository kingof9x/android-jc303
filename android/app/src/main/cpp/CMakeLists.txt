# SPDX-License-Identifier: GPL-3.0-or-later
# Native part of the JC303 Android app: the shared JC303 DSP (src/dsp, src/sequencer) plus
# a JUCE-free engine wrapper, the GuitarML overdrive on RTNeural, and Oboe audio output.

cmake_minimum_required(VERSION 3.22.1)
project(jc303_android LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# the repository's shared sources
get_filename_component(JC303_SRC "${CMAKE_CURRENT_SOURCE_DIR}/../../../../../src" ABSOLUTE)

# Same dependency versions as src/dsp/guitarml-byod/CMakeLists.txt. Only their headers are used,
# so they are fetched, not built.
include(FetchContent)
FetchContent_Declare(rtneural
    GIT_REPOSITORY https://github.com/jatinchowdhury18/RTNeural.git
    GIT_TAG        04cb333bc4b174760958a77c7ce076eae38fe8e4
    GIT_SUBMODULES modules/xsimd
    GIT_CONFIG     advice.detachedHead=false)
FetchContent_Declare(math_approx
    GIT_REPOSITORY https://github.com/Chowdhury-DSP/math_approx.git
    GIT_TAG        0c68d4d17242d707ba07fa7f1901692b7ed72d58
    GIT_CONFIG     advice.detachedHead=false)
FetchContent_GetProperties(rtneural)
if(NOT rtneural_POPULATED)
    FetchContent_Populate(rtneural)
endif()
FetchContent_GetProperties(math_approx)
if(NOT math_approx_POPULATED)
    FetchContent_Populate(math_approx)
endif()

file(GLOB OPEN303_SOURCES "${JC303_SRC}/dsp/open303/*.cpp")

add_library(jc303 SHARED
    jni_bridge.cpp
    Engine.cpp
    Wasp.cpp
    NeuralOverdrive.cpp
    ${OPEN303_SOURCES}
    "${JC303_SRC}/dsp/open303/fft4g.c"
    "${JC303_SRC}/dsp/tuning/TuningFileLoader.cpp")

target_include_directories(jc303 PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}"
    "${CMAKE_CURRENT_SOURCE_DIR}/juce_shim"     # <JuceHeader.h> for the shared sequencer
    "${JC303_SRC}"
    "${JC303_SRC}/dsp/open303"
    "${rtneural_SOURCE_DIR}"
    "${rtneural_SOURCE_DIR}/modules/xsimd/include"
    "${math_approx_SOURCE_DIR}/include")

target_compile_definitions(jc303 PRIVATE
    RTNEURAL_USE_XSIMD=1
    RTNEURAL_DEFAULT_ALIGNMENT=16
    _USE_MATH_DEFINES=1)

# Optimise even in debug builds: an unoptimised DSP engine cannot keep up in real time.
target_compile_options(jc303 PRIVATE -O3 -fno-finite-math-only -Wno-everything)

find_package(oboe REQUIRED CONFIG)
target_link_libraries(jc303 PRIVATE oboe::oboe android log)
target_link_options(jc303 PRIVATE "-Wl,-z,max-page-size=16384")
