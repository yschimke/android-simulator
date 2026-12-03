# What the NDK toolchain gives React Native's CMake, on the host: the Android sources selected
# (ANDROID, and the ANDROID macro the NDK defines), JNI headers, liblog / libandroid /
# libjnigraphics shims, and libatomic, which the NDK links implicitly. jni/jni.h is the NDK's own
# (Apache 2.0, from the AOSP): the same JNI function table as the JDK's, with the Android signatures
# (AttachCurrentThread takes a JNIEnv**) that Android-only C++ is written against.
include_guard(GLOBAL)
set(ANDROID TRUE)
set(ANDROID_ABI x86_64)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_INTERPROCEDURAL_OPTIMIZATION OFF)
# FindJNI's include paths are the NDK's jni.h, never the JDK's, for every find_package(JNI) here
# (spike.sh passes the same to fbjni's build): JNIEnv and JavaVM appear in C++ signatures across
# the libraries, and the two headers name their structs differently (_JavaVM, JavaVM_).
foreach(path JAVA_INCLUDE_PATH JAVA_INCLUDE_PATH2 JAVA_AWT_INCLUDE_PATH)
  set(${path} ${CMAKE_CURRENT_LIST_DIR}/jni CACHE PATH "The NDK's jni.h" FORCE)
endforeach()
find_package(JNI REQUIRED)
include_directories(BEFORE SYSTEM ${CMAKE_CURRENT_LIST_DIR}/include ${JNI_INCLUDE_DIRS})
add_compile_definitions(RN_SERIALIZABLE_STATE ANDROID)
link_libraries(atomic)
add_library(android STATIC ${CMAKE_CURRENT_LIST_DIR}/androidshim.cpp ${CMAKE_CURRENT_LIST_DIR}/bitmapshim.cpp)
add_library(log INTERFACE)
target_link_libraries(log INTERFACE android)
add_library(jnigraphics INTERFACE)
target_link_libraries(jnigraphics INTERFACE android)
