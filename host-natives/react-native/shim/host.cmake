# What the NDK toolchain gives React Native's CMake, on the host: the Android sources selected
# (ANDROID, and the ANDROID macro the NDK defines), JNI headers, liblog / libandroid /
# libjnigraphics shims, and libatomic, which the NDK links implicitly.
include_guard(GLOBAL)
set(ANDROID TRUE)
set(ANDROID_ABI x86_64)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_INTERPROCEDURAL_OPTIMIZATION OFF)
find_package(JNI REQUIRED)
include_directories(BEFORE SYSTEM ${CMAKE_CURRENT_LIST_DIR}/include ${JNI_INCLUDE_DIRS})
add_compile_definitions(RN_SERIALIZABLE_STATE ANDROID)
link_libraries(atomic)
add_library(android STATIC ${CMAKE_CURRENT_LIST_DIR}/androidshim.cpp ${CMAKE_CURRENT_LIST_DIR}/bitmapshim.cpp)
add_library(log INTERFACE)
target_link_libraries(log INTERFACE android)
add_library(jnigraphics INTERFACE)
target_link_libraries(jnigraphics INTERFACE android)
