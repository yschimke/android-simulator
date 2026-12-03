# React Native's own Android native libraries (libreactnative, libjsi, libhermestooling) for the
# host, from ReactAndroid/src/main/jni as Gradle would build them.
cmake_minimum_required(VERSION 3.13)
project(rnhost C CXX ASM)
include(${CMAKE_CURRENT_SOURCE_DIR}/../shim/host.cmake)
list(APPEND CMAKE_PREFIX_PATH ${CMAKE_CURRENT_SOURCE_DIR}/../cmake)
set(REACT_COMMON_DIR ${RN_DIR}/ReactCommon)
set(REACT_ANDROID_DIR ${RN_DIR}/ReactAndroid)
# REACT_BUILD_DIR (third-party-ndk/ and generated/source/codegen/) comes from spike.sh.
add_subdirectory(${RN_DIR}/ReactAndroid/src/main/jni rn)
