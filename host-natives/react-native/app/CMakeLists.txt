# The app's own React Native C++ (libappmodules and its autolinked codegen libraries) for the host,
# from React Native's default-app-setup against the host builds' prefab packages (APP_PREFAB).
cmake_minimum_required(VERSION 3.13)
project(appmodules C CXX)
include(${CMAKE_CURRENT_SOURCE_DIR}/../shim/host.cmake)
list(APPEND CMAKE_PREFIX_PATH ${APP_PREFAB})
set(PROJECT_BUILD_DIR ${APP_ANDROID_DIR}/app/build)
set(PROJECT_ROOT_DIR ${APP_ANDROID_DIR})
set(REACT_ANDROID_DIR ${RN_DIR}/ReactAndroid)
add_subdirectory(${REACT_ANDROID_DIR}/cmake-utils/default-app-setup app)
