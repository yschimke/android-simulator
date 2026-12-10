/*
 * The ANativeWindow the bionic route's libandroid.so (nativewindow.c) makes from a Java Surface,
 * and what its libEGL.so (egl.c) asks of one. Not one of Android's headers: both stand-ins are
 * built from this directory, and nothing else sees the struct.
 */
#ifndef ANDROID_SIMULATOR_NATIVEWINDOW_H
#define ANDROID_SIMULATOR_NATIVEWINDOW_H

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
 * Posts a [width] x [height] RGBA frame to [window]'s Surface, as a GPU's swap posts its back
 * buffer: rows bottom-up (glReadPixels' order) when [bottomUp], else top-down. [opaque] ignores the
 * frame's alpha. Zero on success, negative when the frame could not be shown (no live surface).
 * Exported by libandroid.so for libEGL.so; not an NDK API.
 */
int32_t android_simulator_window_post(ANativeWindow* window, const uint8_t* rgba, int32_t width,
                                      int32_t height, int bottomUp, int opaque);

/* Whether [window]'s surface asked for a translucent format: if not, a frame's alpha is ignored. */
int android_simulator_window_translucent(ANativeWindow* window);

#endif
