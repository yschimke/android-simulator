# Tencent MMKV's C++ core as libmmkv, for the host: the library react-native-mmkv's prefab
# dependency (io.github.zhongwuzw:mmkv) ships for Android, from MMKV's own sources at the version
# its headers name (modules.py reads MMKV_VERSION from the prefab's MMKVPredef.h).
cmake_minimum_required(VERSION 3.13)
project(mmkvhost C CXX)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_subdirectory(${MMKV_DIR}/Core core)
add_library(mmkv SHARED ${CMAKE_CURRENT_SOURCE_DIR}/empty.cpp)
target_link_libraries(mmkv PRIVATE -Wl,--whole-archive core -Wl,--no-whole-archive pthread)
