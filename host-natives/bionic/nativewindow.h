/*
 * The ANativeWindow the bionic route's libandroid.so (nativewindow.c) makes from a Java Surface,
 * and what its libEGL.so (egl.c) asks of one and of the simulator's Java. Not one of Android's headers: both stand-ins are
 * built from this directory, and nothing else sees the struct.
 */
#ifndef ANDROID_SIMULATOR_NATIVEWINDOW_H
#define ANDROID_SIMULATOR_NATIVEWINDOW_H

#include <jni.h>
#include <stdint.h>

typedef struct ANativeWindow ANativeWindow;

/* WINDOW_FORMAT_* (android/native_window.h), the formats a window's buffers can have. */
#define SIM_WINDOW_FORMAT_RGBA_8888 1
#define SIM_WINDOW_FORMAT_RGBX_8888 2
#define SIM_WINDOW_FORMAT_RGB_565 4

int32_t ANativeWindow_getWidth(ANativeWindow* window);
int32_t ANativeWindow_getHeight(ANativeWindow* window);
int32_t ANativeWindow_getFormat(ANativeWindow* window);
void ANativeWindow_acquire(ANativeWindow* window);
void ANativeWindow_release(ANativeWindow* window);

/*
 * The JNIEnv of the calling thread (attaching it if need be), and a class of the simulator's
 * sandbox by its dotted [name], as a local ref: what egl.c finds HostGl with. Exported by
 * libandroid.so for libEGL.so; not NDK APIs.
 */
JNIEnv* android_simulator_env(void);
jclass android_simulator_class(JNIEnv* env, const char* name);

/*
 * An eglSwapBuffers of a window surface over [window]: the simulator paces it and, where the
 * window's [width] x [height] pbuffer is current for drawing on this thread ([current]), reads the
 * frame back from the current context and shows it in the window, as it does every OpenGL ES frame
 * (NativeWindows.swap). [alphaChannel] is whether the surface's config has one. Zero when shown.
 */
int android_simulator_window_swap(ANativeWindow* window, int32_t width, int32_t height,
                                  int alphaChannel, int current);

#endif
