cmake_minimum_required(VERSION 3.22)
project(nativegl C)

# The loader: what Unity's libmain.so is to libunity.so.
add_library(nativeglmain SHARED loader.c)
target_link_libraries(nativeglmain dl log)

# The engine: draws through ANativeWindow and EGL, plays (or tries to) through OpenSL ES.
add_library(nativegl SHARED engine.c)
target_link_libraries(nativegl android dl log EGL GLESv3 OpenSLES)
