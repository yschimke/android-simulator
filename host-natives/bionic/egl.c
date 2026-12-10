/*
 * libEGL.so for an APK's own (bionic) libraries: Android's EGL over the host's own (Mesa's, on its
 * surfaceless platform, where llvmpipe draws without a GPU), so native OpenGL ES draws. That is how
 * a game engine renders: Unity's player, a NativeActivity, an emulator core's video driver.
 *
 * Android's EGL draws into windows: eglCreateWindowSurface takes the ANativeWindow a renderer made
 * of its SurfaceView's Surface (nativewindow.c). The host has no window to draw into, so here a
 * window surface is a pbuffer at the window's size, behind a handle of this library's own, and
 * eglSwapBuffers reads each frame back (glReadPixels) and posts it to the window's Surface, as the
 * simulator does for Java's OpenGL ES (SimulatorShadowEGLImpl), paced at 60 frames a second as a
 * display's vsync paces it. A window that changes size gets a new pbuffer at its next swap, as a
 * device's window surface takes the new buffer size.
 *
 * What Android has and the host does not is translated: a config asked for with EGL_WINDOW_BIT is
 * chosen as a pbuffer config and reports both; EGL_NATIVE_VISUAL_ID is the window format a device
 * gives (RGBA 8888, RGBX 8888 or RGB 565); Android's own attributes (EGL_RECORDABLE_ANDROID,
 * EGL_FRAMEBUFFER_TARGET_ANDROID) are dropped; eglPresentationTimeANDROID succeeds; and
 * eglTerminate leaves the host display initialized, which the simulator's Java OpenGL ES shares.
 *
 * Without a host EGL (no Mesa, another host), or with ANDROID_SIMULATOR_GL=off or none, it is the
 * EGL with no display it was before: a library that links EGL for an optional GPU path (WebRTC's
 * asks only eglGetCurrentContext) loads, and finds no display, context or surface.
 *
 * OpenGL ES itself is the host's: libGLESv2.so and libGLESv3.so (build.sh) are empty libraries that
 * need the host's libGLESv2.so.2, which dispatches to the context current here.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <strings.h>
#include <time.h>

#include "nativewindow.h"

typedef void* EGLDisplay;
typedef void* EGLContext;
typedef void* EGLSurface;
typedef void* EGLConfig;
typedef void* EGLClientBuffer;
typedef void* EGLImage;
typedef void* EGLSync;
typedef void* EGLNativeWindowType;
typedef void* EGLNativeDisplayType;
typedef void* EGLNativePixmapType;
typedef unsigned int EGLBoolean;
typedef int32_t EGLint;
typedef unsigned int EGLenum;
typedef intptr_t EGLAttrib;
typedef int64_t EGLnsecsANDROID;
typedef void (*EGLproc)(void);

#define EGL_FALSE 0
#define EGL_TRUE 1
#define EGL_SUCCESS 0x3000
#define EGL_NOT_INITIALIZED 0x3001
#define EGL_BAD_ATTRIBUTE 0x3004
#define EGL_BAD_NATIVE_WINDOW 0x300B
#define EGL_BAD_SURFACE 0x300D
#define EGL_ALPHA_SIZE 0x3021
#define EGL_BLUE_SIZE 0x3022
#define EGL_GREEN_SIZE 0x3023
#define EGL_RED_SIZE 0x3024
#define EGL_NATIVE_VISUAL_ID 0x302E
#define EGL_SURFACE_TYPE 0x3033
#define EGL_NONE 0x3038
#define EGL_HEIGHT 0x3056
#define EGL_WIDTH 0x3057
#define EGL_RENDER_BUFFER 0x3086
#define EGL_BACK_BUFFER 0x3084
#define EGL_EXTENSIONS 0x3055
#define EGL_DRAW 0x3059
#define EGL_READ 0x305A
#define EGL_CONTEXT_CLIENT_VERSION 0x3098
#define EGL_CONTEXT_MINOR_VERSION 0x30FB
#define EGL_OPENGL_ES_API 0x30A0
#define EGL_PBUFFER_BIT 0x0001
#define EGL_WINDOW_BIT 0x0004
#define EGL_RECORDABLE_ANDROID 0x3142
#define EGL_FRAMEBUFFER_TARGET_ANDROID 0x3147
#define EGL_FRONT_BUFFER_AUTO_REFRESH_ANDROID 0x314C
#define EGL_PLATFORM_SURFACELESS_MESA 0x31DD
#define EGL_GL_COLORSPACE 0x309D

#define GL_RGBA 0x1908
#define GL_UNSIGNED_BYTE 0x1401
#define GL_FRAMEBUFFER 0x8D40
#define GL_FRAMEBUFFER_BINDING 0x8CA6
#define GL_READ_FRAMEBUFFER 0x8CA8
#define GL_READ_FRAMEBUFFER_BINDING 0x8CAA
#define GL_PIXEL_PACK_BUFFER 0x88EB
#define GL_PIXEL_PACK_BUFFER_BINDING 0x88ED
#define GL_PACK_ALIGNMENT 0x0D05
#define GL_PACK_ROW_LENGTH 0x0D02
#define GL_PACK_SKIP_ROWS 0x0D03
#define GL_PACK_SKIP_PIXELS 0x0D04
#define GL_NO_ERROR 0
#define GL_VERSION 0x1F02

#define EXPORT __attribute__((visibility("default")))

/* The host's EGL entry points, by name, and the OpenGL ES ones a swap reads a frame back with. */
static struct {
  EGLint (*GetError)(void);
  EGLDisplay (*GetDisplay)(EGLNativeDisplayType);
  EGLDisplay (*GetPlatformDisplay)(EGLenum, void*, const EGLAttrib*);
  EGLDisplay (*GetPlatformDisplayEXT)(EGLenum, void*, const EGLint*);
  EGLBoolean (*Initialize)(EGLDisplay, EGLint*, EGLint*);
  const char* (*QueryString)(EGLDisplay, EGLint);
  EGLproc (*GetProcAddress)(const char*);
  EGLBoolean (*BindAPI)(EGLenum);
  EGLenum (*QueryAPI)(void);
  EGLBoolean (*ReleaseThread)(void);
  EGLBoolean (*GetConfigs)(EGLDisplay, EGLConfig*, EGLint, EGLint*);
  EGLBoolean (*ChooseConfig)(EGLDisplay, const EGLint*, EGLConfig*, EGLint, EGLint*);
  EGLBoolean (*GetConfigAttrib)(EGLDisplay, EGLConfig, EGLint, EGLint*);
  EGLContext (*CreateContext)(EGLDisplay, EGLConfig, EGLContext, const EGLint*);
  EGLBoolean (*DestroyContext)(EGLDisplay, EGLContext);
  EGLBoolean (*QueryContext)(EGLDisplay, EGLContext, EGLint, EGLint*);
  EGLSurface (*CreatePbufferSurface)(EGLDisplay, EGLConfig, const EGLint*);
  EGLSurface (*CreatePbufferFromClientBuffer)(EGLDisplay, EGLenum, EGLClientBuffer, EGLConfig,
                                              const EGLint*);
  EGLBoolean (*DestroySurface)(EGLDisplay, EGLSurface);
  EGLBoolean (*QuerySurface)(EGLDisplay, EGLSurface, EGLint, EGLint*);
  EGLBoolean (*SurfaceAttrib)(EGLDisplay, EGLSurface, EGLint, EGLint);
  EGLBoolean (*BindTexImage)(EGLDisplay, EGLSurface, EGLint);
  EGLBoolean (*ReleaseTexImage)(EGLDisplay, EGLSurface, EGLint);
  EGLBoolean (*MakeCurrent)(EGLDisplay, EGLSurface, EGLSurface, EGLContext);
  EGLContext (*GetCurrentContext)(void);
  EGLDisplay (*GetCurrentDisplay)(void);
  EGLSurface (*GetCurrentSurface)(EGLint);
  EGLBoolean (*SwapInterval)(EGLDisplay, EGLint);
  EGLBoolean (*SwapBuffers)(EGLDisplay, EGLSurface);
  EGLBoolean (*WaitGL)(void);
  EGLBoolean (*WaitNative)(EGLint);
  EGLBoolean (*WaitClient)(void);
  void (*glReadPixels)(int, int, int, int, unsigned, unsigned, void*);
  void (*glGetIntegerv)(unsigned, int*);
  void (*glBindFramebuffer)(unsigned, unsigned);
  void (*glBindBuffer)(unsigned, unsigned);
  void (*glPixelStorei)(unsigned, int);
  const unsigned char* (*glGetString)(unsigned);
  unsigned (*glGetError)(void);
} host;

static pthread_once_t started = PTHREAD_ONCE_INIT;
static EGLDisplay hostDisplay;
static __thread int lastError = EGL_SUCCESS; /* per thread, as EGL's error is */

/* The system's libEGL, where Linux distributions keep it, after whatever "libEGL.so.1" finds. */
static const char* const LIBRARIES[] = {
    "libEGL.so.1",
    "/usr/lib/x86_64-linux-gnu/libEGL.so.1",
    "/usr/lib64/libEGL.so.1",
    "/usr/lib/libEGL.so.1",
};

static int off(void) {
  const char* mode = getenv("ANDROID_SIMULATOR_GL");
  return mode != NULL && (strcasecmp(mode, "off") == 0 || strcasecmp(mode, "none") == 0);
}

#define RESOLVE(lib, field, name) host.field = (__typeof__(host.field))dlsym(lib, name)

/* A headless display on [lib]: Mesa's surfaceless platform where there is one, else the default. */
static EGLDisplay headless(void* lib) {
  RESOLVE(lib, GetDisplay, "eglGetDisplay");
  RESOLVE(lib, Initialize, "eglInitialize");
  RESOLVE(lib, QueryString, "eglQueryString");
  RESOLVE(lib, GetPlatformDisplay, "eglGetPlatformDisplay");
  RESOLVE(lib, GetPlatformDisplayEXT, "eglGetPlatformDisplayEXT");
  if (!host.GetDisplay || !host.Initialize || !host.QueryString) return NULL;
  const char* extensions = host.QueryString(NULL, EGL_EXTENSIONS);
  EGLDisplay display = NULL;
  EGLint major, minor;
  if (extensions && strstr(extensions, "EGL_MESA_platform_surfaceless")) {
    if (host.GetPlatformDisplay) {
      display = host.GetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, NULL, NULL);
    } else if (host.GetPlatformDisplayEXT) {
      display = host.GetPlatformDisplayEXT(EGL_PLATFORM_SURFACELESS_MESA, NULL, NULL);
    }
    if (display && !host.Initialize(display, &major, &minor)) display = NULL;
  }
  if (display == NULL) {
    display = host.GetDisplay(NULL);
    if (display && !host.Initialize(display, &major, &minor)) display = NULL;
  }
  return display;
}

static void start(void) {
  if (off()) {
    fprintf(stderr, "android-simulator: native OpenGL ES with no GPU (ANDROID_SIMULATOR_GL)\n");
    return;
  }
  void* lib = NULL;
  for (size_t i = 0; i < sizeof LIBRARIES / sizeof *LIBRARIES && hostDisplay == NULL; i++) {
    lib = dlopen(LIBRARIES[i], RTLD_NOW | RTLD_LOCAL);
    if (lib != NULL) hostDisplay = headless(lib);
  }
  if (hostDisplay == NULL) {
    fprintf(stderr, "android-simulator: native OpenGL ES with no GPU: the host has no EGL display\n");
    return;
  }
  RESOLVE(lib, GetError, "eglGetError");
  RESOLVE(lib, GetProcAddress, "eglGetProcAddress");
  RESOLVE(lib, BindAPI, "eglBindAPI");
  RESOLVE(lib, QueryAPI, "eglQueryAPI");
  RESOLVE(lib, ReleaseThread, "eglReleaseThread");
  RESOLVE(lib, GetConfigs, "eglGetConfigs");
  RESOLVE(lib, ChooseConfig, "eglChooseConfig");
  RESOLVE(lib, GetConfigAttrib, "eglGetConfigAttrib");
  RESOLVE(lib, CreateContext, "eglCreateContext");
  RESOLVE(lib, DestroyContext, "eglDestroyContext");
  RESOLVE(lib, QueryContext, "eglQueryContext");
  RESOLVE(lib, CreatePbufferSurface, "eglCreatePbufferSurface");
  RESOLVE(lib, CreatePbufferFromClientBuffer, "eglCreatePbufferFromClientBuffer");
  RESOLVE(lib, DestroySurface, "eglDestroySurface");
  RESOLVE(lib, QuerySurface, "eglQuerySurface");
  RESOLVE(lib, SurfaceAttrib, "eglSurfaceAttrib");
  RESOLVE(lib, BindTexImage, "eglBindTexImage");
  RESOLVE(lib, ReleaseTexImage, "eglReleaseTexImage");
  RESOLVE(lib, MakeCurrent, "eglMakeCurrent");
  RESOLVE(lib, GetCurrentContext, "eglGetCurrentContext");
  RESOLVE(lib, GetCurrentDisplay, "eglGetCurrentDisplay");
  RESOLVE(lib, GetCurrentSurface, "eglGetCurrentSurface");
  RESOLVE(lib, SwapInterval, "eglSwapInterval");
  RESOLVE(lib, SwapBuffers, "eglSwapBuffers");
  RESOLVE(lib, WaitGL, "eglWaitGL");
  RESOLVE(lib, WaitNative, "eglWaitNative");
  RESOLVE(lib, WaitClient, "eglWaitClient");
  if (host.GetProcAddress) {
    host.glReadPixels = (__typeof__(host.glReadPixels))host.GetProcAddress("glReadPixels");
    host.glGetIntegerv = (__typeof__(host.glGetIntegerv))host.GetProcAddress("glGetIntegerv");
    host.glBindFramebuffer =
        (__typeof__(host.glBindFramebuffer))host.GetProcAddress("glBindFramebuffer");
    host.glBindBuffer = (__typeof__(host.glBindBuffer))host.GetProcAddress("glBindBuffer");
    host.glPixelStorei = (__typeof__(host.glPixelStorei))host.GetProcAddress("glPixelStorei");
    host.glGetString = (__typeof__(host.glGetString))host.GetProcAddress("glGetString");
    host.glGetError = (__typeof__(host.glGetError))host.GetProcAddress("glGetError");
  }
  if (!host.ChooseConfig || !host.CreateContext || !host.MakeCurrent || !host.glReadPixels) {
    fprintf(stderr, "android-simulator: native OpenGL ES with no GPU: the host's EGL is partial\n");
    hostDisplay = NULL;
    return;
  }
  const char* vendor = host.QueryString(hostDisplay, 0x3053 /* EGL_VENDOR */);
  fprintf(stderr, "android-simulator: native OpenGL ES on the host's EGL (%s)\n",
          vendor ? vendor : "?");
}

/* Whether the host's EGL serves this process; starts it on first use. */
static int live(void) {
  pthread_once(&started, start);
  return hostDisplay != NULL;
}

static EGLBoolean fail(EGLint error) {
  lastError = error;
  return EGL_FALSE;
}

/*
 * A window surface: the pbuffer that stands in for it, the window it shows on, and the size the
 * pbuffer was made at. Its address is the EGLSurface the app holds.
 */
typedef struct Window {
  struct Window* next;
  EGLDisplay display;
  EGLConfig config;
  EGLSurface pbuffer;
  ANativeWindow* window;
  EGLint width;
  EGLint height;
  int opaque;
  uint8_t* pixels;
  size_t capacity;
  struct timespec lastSwap;
} Window;

static pthread_mutex_t windowsLock = PTHREAD_MUTEX_INITIALIZER;
static Window* windows;

static Window* windowOf(EGLSurface surface) {
  if (surface == NULL) return NULL;
  pthread_mutex_lock(&windowsLock);
  Window* found = windows;
  while (found && found != (Window*)surface) found = found->next;
  pthread_mutex_unlock(&windowsLock);
  return found;
}

/* The host surface behind [surface]: a window's pbuffer, or the app's own pbuffer as it is. */
static EGLSurface hostSurface(EGLSurface surface) {
  Window* window = windowOf(surface);
  return window ? window->pbuffer : surface;
}

/* The surface the app knows for a host [surface]: the window whose pbuffer it is, or itself. */
static EGLSurface appSurface(EGLSurface surface) {
  if (surface == NULL) return NULL;
  pthread_mutex_lock(&windowsLock);
  Window* found = windows;
  while (found && found->pbuffer != surface) found = found->next;
  pthread_mutex_unlock(&windowsLock);
  return found ? (EGLSurface)found : surface;
}

/* [attributes] without Android's own, and with a window asked for as a pbuffer. */
static EGLint* hostConfigAttributes(const EGLint* attributes) {
  size_t n = 0;
  while (attributes && attributes[n] != EGL_NONE) n += 2;
  EGLint* out = calloc(n + 1, sizeof *out);
  size_t o = 0;
  for (size_t i = 0; i < n; i += 2) {
    EGLint name = attributes[i], value = attributes[i + 1];
    if (name == EGL_RECORDABLE_ANDROID || name == EGL_FRAMEBUFFER_TARGET_ANDROID ||
        name == EGL_NATIVE_VISUAL_ID) {
      continue;
    }
    if (name == EGL_SURFACE_TYPE && (value & EGL_WINDOW_BIT)) {
      value = (value & ~EGL_WINDOW_BIT) | EGL_PBUFFER_BIT;
    }
    out[o++] = name;
    out[o++] = value;
  }
  out[o] = EGL_NONE;
  return out;
}

/* The window format a device's EGL gives [config]: RGB 565, RGBX 8888 or RGBA 8888. */
static EGLint nativeVisual(EGLDisplay display, EGLConfig config) {
  EGLint red = 8, green = 8, blue = 8, alpha = 0;
  host.GetConfigAttrib(display, config, EGL_RED_SIZE, &red);
  host.GetConfigAttrib(display, config, EGL_GREEN_SIZE, &green);
  host.GetConfigAttrib(display, config, EGL_BLUE_SIZE, &blue);
  host.GetConfigAttrib(display, config, EGL_ALPHA_SIZE, &alpha);
  if (red == 5 && green == 6 && blue == 5) return SIM_WINDOW_FORMAT_RGB_565;
  return alpha > 0 ? SIM_WINDOW_FORMAT_RGBA_8888 : SIM_WINDOW_FORMAT_RGBX_8888;
}

EXPORT EGLint eglGetError(void) {
  if (!live()) return EGL_NOT_INITIALIZED;
  EGLint mine = lastError;
  lastError = EGL_SUCCESS;
  EGLint theirs = host.GetError ? host.GetError() : EGL_SUCCESS;
  return mine != EGL_SUCCESS ? mine : theirs;
}

/* Every display an app asks for is the host's one headless display. */
EXPORT EGLDisplay eglGetDisplay(EGLNativeDisplayType display) {
  (void)display;
  return live() ? hostDisplay : NULL;
}

EXPORT EGLDisplay eglGetPlatformDisplay(EGLenum platform, void* display, const EGLAttrib* attrs) {
  (void)platform;
  (void)display;
  (void)attrs;
  return live() ? hostDisplay : NULL;
}

EXPORT EGLBoolean eglInitialize(EGLDisplay display, EGLint* major, EGLint* minor) {
  if (!live() || display != hostDisplay) return fail(EGL_NOT_INITIALIZED);
  /* Android's EGL is 1.4 (1.5 from Android 10): what an app checks for. */
  if (major) *major = 1;
  if (minor) *minor = 4;
  return EGL_TRUE;
}

/* The display stays initialized: the simulator's Java OpenGL ES may share it. */
EXPORT EGLBoolean eglTerminate(EGLDisplay display) {
  return live() && display == hostDisplay ? EGL_TRUE : fail(EGL_NOT_INITIALIZED);
}

EXPORT const char* eglQueryString(EGLDisplay display, EGLint name) {
  if (!live()) return NULL;
  return host.QueryString(display, name);
}

EXPORT EGLBoolean eglBindAPI(EGLenum api) { return live() ? host.BindAPI(api) : EGL_FALSE; }
EXPORT EGLenum eglQueryAPI(void) { return live() ? host.QueryAPI() : EGL_OPENGL_ES_API; }

EXPORT EGLBoolean eglReleaseThread(void) {
  return live() && host.ReleaseThread ? host.ReleaseThread() : EGL_TRUE;
}

EXPORT EGLBoolean eglGetConfigs(EGLDisplay display, EGLConfig* configs, EGLint size,
                                EGLint* count) {
  if (!live()) {
    if (count) *count = 0;
    return fail(EGL_NOT_INITIALIZED);
  }
  return host.GetConfigs(display, configs, size, count);
}

EXPORT EGLBoolean eglChooseConfig(EGLDisplay display, const EGLint* attrs, EGLConfig* configs,
                                  EGLint size, EGLint* count) {
  if (!live()) {
    if (count) *count = 0;
    return fail(EGL_NOT_INITIALIZED);
  }
  EGLint* asked = hostConfigAttributes(attrs);
  EGLBoolean ok = host.ChooseConfig(display, asked, configs, size, count);
  free(asked);
  return ok;
}

EXPORT EGLBoolean eglGetConfigAttrib(EGLDisplay display, EGLConfig config, EGLint attr,
                                     EGLint* value) {
  if (!live()) return fail(EGL_NOT_INITIALIZED);
  if (attr == EGL_NATIVE_VISUAL_ID) {
    if (value) *value = nativeVisual(display, config);
    return EGL_TRUE;
  }
  if (attr == EGL_RECORDABLE_ANDROID || attr == EGL_FRAMEBUFFER_TARGET_ANDROID) {
    if (value) *value = EGL_TRUE;
    return EGL_TRUE;
  }
  EGLBoolean ok = host.GetConfigAttrib(display, config, attr, value);
  /* A pbuffer config draws a window here. */
  if (ok && attr == EGL_SURFACE_TYPE && value && (*value & EGL_PBUFFER_BIT)) *value |= EGL_WINDOW_BIT;
  return ok;
}

EXPORT EGLContext eglCreateContext(EGLDisplay display, EGLConfig config, EGLContext share,
                                   const EGLint* attrs) {
  if (!live()) {
    lastError = EGL_NOT_INITIALIZED;
    return NULL;
  }
  EGLContext context = host.CreateContext(display, config, share, attrs);
  if (context != NULL || attrs == NULL) return context;
  /* An attribute the host does not know (a priority, Android's own): only the version, then. */
  EGLint version[5];
  size_t o = 0;
  for (size_t i = 0; attrs[i] != EGL_NONE && o < 4; i += 2) {
    if (attrs[i] == EGL_CONTEXT_CLIENT_VERSION || attrs[i] == EGL_CONTEXT_MINOR_VERSION) {
      version[o++] = attrs[i];
      version[o++] = attrs[i + 1];
    }
  }
  version[o] = EGL_NONE;
  return host.CreateContext(display, config, share, version);
}

EXPORT EGLBoolean eglDestroyContext(EGLDisplay display, EGLContext context) {
  return live() ? host.DestroyContext(display, context) : fail(EGL_NOT_INITIALIZED);
}

EXPORT EGLBoolean eglQueryContext(EGLDisplay display, EGLContext context, EGLint attr,
                                  EGLint* value) {
  return live() ? host.QueryContext(display, context, attr, value) : fail(EGL_NOT_INITIALIZED);
}

/* A pbuffer at the window's size for [window], or NULL. */
static EGLSurface pbufferFor(Window* window) {
  EGLint width = ANativeWindow_getWidth(window->window);
  EGLint height = ANativeWindow_getHeight(window->window);
  if (width <= 0 || height <= 0) {
    width = 1;
    height = 1;
  }
  EGLint attrs[] = {EGL_WIDTH, width, EGL_HEIGHT, height, EGL_NONE};
  EGLSurface pbuffer = host.CreatePbufferSurface(window->display, window->config, attrs);
  if (pbuffer != NULL) {
    window->width = width;
    window->height = height;
  }
  return pbuffer;
}

EXPORT EGLSurface eglCreateWindowSurface(EGLDisplay display, EGLConfig config,
                                         EGLNativeWindowType native, const EGLint* attrs) {
  (void)attrs; /* EGL_RENDER_BUFFER, a colorspace: a pbuffer takes none of them. */
  if (!live()) {
    lastError = EGL_NOT_INITIALIZED;
    return NULL;
  }
  if (native == NULL) {
    lastError = EGL_BAD_NATIVE_WINDOW;
    return NULL;
  }
  Window* window = calloc(1, sizeof *window);
  if (window == NULL) return NULL;
  window->display = display;
  window->config = config;
  window->window = (ANativeWindow*)native;
  window->pbuffer = pbufferFor(window);
  if (window->pbuffer == NULL) {
    free(window);
    return NULL;
  }
  ANativeWindow_acquire(window->window);
  EGLint alpha = 0;
  host.GetConfigAttrib(display, config, EGL_ALPHA_SIZE, &alpha);
  window->opaque = alpha == 0 || !android_simulator_window_translucent(window->window);
  pthread_mutex_lock(&windowsLock);
  window->next = windows;
  windows = window;
  pthread_mutex_unlock(&windowsLock);
  return (EGLSurface)window;
}

EXPORT EGLSurface eglCreatePlatformWindowSurface(EGLDisplay display, EGLConfig config,
                                                 void* native, const EGLAttrib* attrs) {
  (void)attrs;
  return eglCreateWindowSurface(display, config, native, NULL);
}

EXPORT EGLSurface eglCreatePbufferSurface(EGLDisplay display, EGLConfig config,
                                          const EGLint* attrs) {
  if (!live()) {
    lastError = EGL_NOT_INITIALIZED;
    return NULL;
  }
  return host.CreatePbufferSurface(display, config, attrs);
}

EXPORT EGLSurface eglCreatePbufferFromClientBuffer(EGLDisplay display, EGLenum type,
                                                   EGLClientBuffer buffer, EGLConfig config,
                                                   const EGLint* attrs) {
  if (!live() || !host.CreatePbufferFromClientBuffer) return NULL;
  return host.CreatePbufferFromClientBuffer(display, type, buffer, config, attrs);
}

/* Pixmaps are X11's: Android has none either. */
EXPORT EGLSurface eglCreatePixmapSurface(EGLDisplay display, EGLConfig config,
                                         EGLNativePixmapType pixmap, const EGLint* attrs) {
  (void)display;
  (void)config;
  (void)pixmap;
  (void)attrs;
  lastError = 0x300A; /* EGL_BAD_NATIVE_PIXMAP */
  return NULL;
}

EXPORT EGLBoolean eglDestroySurface(EGLDisplay display, EGLSurface surface) {
  if (!live()) return fail(EGL_NOT_INITIALIZED);
  pthread_mutex_lock(&windowsLock);
  Window** link = &windows;
  while (*link && *link != (Window*)surface) link = &(*link)->next;
  Window* window = *link;
  if (window) *link = window->next;
  pthread_mutex_unlock(&windowsLock);
  if (window == NULL) return host.DestroySurface(display, surface);
  /* The host defers destroying a pbuffer that is still current until it is not. */
  host.DestroySurface(display, window->pbuffer);
  ANativeWindow_release(window->window);
  free(window->pixels);
  free(window);
  return EGL_TRUE;
}

EXPORT EGLBoolean eglQuerySurface(EGLDisplay display, EGLSurface surface, EGLint attr,
                                  EGLint* value) {
  if (!live()) return fail(EGL_NOT_INITIALIZED);
  Window* window = windowOf(surface);
  if (window && attr == EGL_RENDER_BUFFER) {
    if (value) *value = EGL_BACK_BUFFER;
    return EGL_TRUE;
  }
  return host.QuerySurface(display, hostSurface(surface), attr, value);
}

EXPORT EGLBoolean eglSurfaceAttrib(EGLDisplay display, EGLSurface surface, EGLint attr,
                                   EGLint value) {
  if (!live()) return fail(EGL_NOT_INITIALIZED);
  if (attr == EGL_FRONT_BUFFER_AUTO_REFRESH_ANDROID) return EGL_TRUE;
  EGLBoolean ok = host.SurfaceAttrib(display, hostSurface(surface), attr, value);
  /* A window's swap behaviour or multisample resolve, which a pbuffer may not take: as asked. */
  if (!ok && windowOf(surface)) {
    if (host.GetError) host.GetError();
    return EGL_TRUE;
  }
  return ok;
}

EXPORT EGLBoolean eglBindTexImage(EGLDisplay display, EGLSurface surface, EGLint buffer) {
  return live() ? host.BindTexImage(display, hostSurface(surface), buffer) : EGL_FALSE;
}

EXPORT EGLBoolean eglReleaseTexImage(EGLDisplay display, EGLSurface surface, EGLint buffer) {
  return live() ? host.ReleaseTexImage(display, hostSurface(surface), buffer) : EGL_FALSE;
}

EXPORT EGLBoolean eglMakeCurrent(EGLDisplay display, EGLSurface draw, EGLSurface read,
                                 EGLContext context) {
  if (!live()) return fail(EGL_NOT_INITIALIZED);
  return host.MakeCurrent(display, hostSurface(draw), hostSurface(read), context);
}

EXPORT EGLContext eglGetCurrentContext(void) {
  return live() ? host.GetCurrentContext() : NULL;
}

EXPORT EGLDisplay eglGetCurrentDisplay(void) {
  return live() ? host.GetCurrentDisplay() : NULL;
}

EXPORT EGLSurface eglGetCurrentSurface(EGLint which) {
  return live() ? appSurface(host.GetCurrentSurface(which)) : NULL;
}

EXPORT EGLBoolean eglSwapInterval(EGLDisplay display, EGLint interval) {
  (void)display;
  (void)interval;
  return live() ? EGL_TRUE : fail(EGL_NOT_INITIALIZED);
}

EXPORT EGLBoolean eglWaitGL(void) { return live() && host.WaitGL ? host.WaitGL() : EGL_TRUE; }
EXPORT EGLBoolean eglWaitClient(void) {
  return live() && host.WaitClient ? host.WaitClient() : EGL_TRUE;
}
EXPORT EGLBoolean eglWaitNative(EGLint engine) {
  return live() && host.WaitNative ? host.WaitNative(engine) : EGL_TRUE;
}

EXPORT EGLBoolean eglCopyBuffers(EGLDisplay display, EGLSurface surface,
                                 EGLNativePixmapType target) {
  (void)display;
  (void)surface;
  (void)target;
  return fail(0x300A); /* EGL_BAD_NATIVE_PIXMAP */
}

static int64_t nanos(const struct timespec* t) {
  return (int64_t)t->tv_sec * 1000000000LL + t->tv_nsec;
}

/* Waits until a frame's time has passed since [window]'s last swap, as vsync paces a display. */
static void pace(Window* window) {
  const int64_t frame = 1000000000LL / 60;
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  int64_t wait = nanos(&window->lastSwap) + frame - nanos(&now);
  if (wait > 0 && wait <= frame) {
    struct timespec pause = {0, (long)wait};
    nanosleep(&pause, NULL);
  }
  clock_gettime(CLOCK_MONOTONIC, &window->lastSwap);
}

/*
 * Reads [window]'s frame from its pbuffer, current on this thread, tightly packed whatever the app
 * left bound or set (its own framebuffer, on ES 3 a read framebuffer, a pixel pack buffer, pack
 * row length and skips), all restored. Returns 0 when it read.
 */
static int readFrame(Window* window) {
  size_t bytes = (size_t)window->width * window->height * 4;
  if (window->capacity < bytes) {
    free(window->pixels);
    window->pixels = malloc(bytes);
    window->capacity = window->pixels ? bytes : 0;
    if (window->pixels == NULL) return -1;
  }
  static __thread int es3 = -1;
  if (es3 < 0) {
    const char* version = host.glGetString ? (const char*)host.glGetString(GL_VERSION) : NULL;
    es3 = version && strstr(version, "OpenGL ES 3") ? 1 : 0;
  }
  int drawFramebuffer = 0, readFramebuffer = 0, packBuffer = 0, alignment = 4, rowLength = 0,
      skipRows = 0, skipPixels = 0;
  while (host.glGetError && host.glGetError() != GL_NO_ERROR) {
  }
  host.glGetIntegerv(GL_FRAMEBUFFER_BINDING, &drawFramebuffer);
  host.glGetIntegerv(GL_PACK_ALIGNMENT, &alignment);
  if (es3) {
    host.glGetIntegerv(GL_READ_FRAMEBUFFER_BINDING, &readFramebuffer);
    host.glGetIntegerv(GL_PIXEL_PACK_BUFFER_BINDING, &packBuffer);
    host.glGetIntegerv(GL_PACK_ROW_LENGTH, &rowLength);
    host.glGetIntegerv(GL_PACK_SKIP_ROWS, &skipRows);
    host.glGetIntegerv(GL_PACK_SKIP_PIXELS, &skipPixels);
    if (readFramebuffer != 0) host.glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    if (packBuffer != 0) host.glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    if (rowLength != 0) host.glPixelStorei(GL_PACK_ROW_LENGTH, 0);
    if (skipRows != 0) host.glPixelStorei(GL_PACK_SKIP_ROWS, 0);
    if (skipPixels != 0) host.glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
  } else if (drawFramebuffer != 0) {
    host.glBindFramebuffer(GL_FRAMEBUFFER, 0);
  }
  if (alignment != 4) host.glPixelStorei(GL_PACK_ALIGNMENT, 4);
  host.glReadPixels(0, 0, window->width, window->height, GL_RGBA, GL_UNSIGNED_BYTE,
                    window->pixels);
  if (alignment != 4) host.glPixelStorei(GL_PACK_ALIGNMENT, alignment);
  if (es3) {
    if (skipPixels != 0) host.glPixelStorei(GL_PACK_SKIP_PIXELS, skipPixels);
    if (skipRows != 0) host.glPixelStorei(GL_PACK_SKIP_ROWS, skipRows);
    if (rowLength != 0) host.glPixelStorei(GL_PACK_ROW_LENGTH, rowLength);
    if (packBuffer != 0) host.glBindBuffer(GL_PIXEL_PACK_BUFFER, packBuffer);
    if (readFramebuffer != 0) host.glBindFramebuffer(GL_READ_FRAMEBUFFER, readFramebuffer);
  } else if (drawFramebuffer != 0) {
    host.glBindFramebuffer(GL_FRAMEBUFFER, drawFramebuffer);
  }
  return 0;
}

/*
 * After a swap: a window resized since its pbuffer was made gets one at its new size, made current
 * in the old one's place where it was current on this thread.
 */
static void resize(Window* window) {
  EGLint width = ANativeWindow_getWidth(window->window);
  EGLint height = ANativeWindow_getHeight(window->window);
  if (width <= 0 || height <= 0 || (width == window->width && height == window->height)) return;
  EGLSurface old = window->pbuffer;
  EGLint oldWidth = window->width, oldHeight = window->height;
  EGLSurface replacement = pbufferFor(window);
  if (replacement == NULL) {
    window->width = oldWidth;
    window->height = oldHeight;
    return;
  }
  EGLSurface draw = host.GetCurrentSurface(EGL_DRAW);
  EGLSurface read = host.GetCurrentSurface(EGL_READ);
  window->pbuffer = replacement;
  if (draw == old || read == old) {
    host.MakeCurrent(window->display, draw == old ? replacement : draw,
                     read == old ? replacement : read, host.GetCurrentContext());
  }
  host.DestroySurface(window->display, old);
}

EXPORT EGLBoolean eglSwapBuffers(EGLDisplay display, EGLSurface surface) {
  if (!live()) return fail(EGL_NOT_INITIALIZED);
  Window* window = windowOf(surface);
  if (window == NULL) return host.SwapBuffers(display, surface);
  pace(window);
  /* Only the pbuffer current for drawing on this thread can be read here. */
  if (host.GetCurrentSurface(EGL_DRAW) == window->pbuffer && readFrame(window) == 0) {
    android_simulator_window_post(window->window, window->pixels, window->width, window->height,
                                  1, window->opaque);
  }
  (void)display;
  resize(window);
  return EGL_TRUE;
}

EXPORT EGLBoolean eglSwapBuffersWithDamageKHR(EGLDisplay display, EGLSurface surface,
                                              const EGLint* rects, EGLint n) {
  (void)rects;
  (void)n;
  return eglSwapBuffers(display, surface);
}

EXPORT EGLBoolean eglSetDamageRegionKHR(EGLDisplay display, EGLSurface surface, EGLint* rects,
                                        EGLint n) {
  (void)display;
  (void)surface;
  (void)rects;
  (void)n;
  return EGL_TRUE;
}

/* The display shows each frame as it is swapped: a presentation time asks nothing more. */
EXPORT EGLBoolean eglPresentationTimeANDROID(EGLDisplay display, EGLSurface surface,
                                             EGLnsecsANDROID time) {
  (void)display;
  (void)surface;
  (void)time;
  return EGL_TRUE;
}

/* No AHardwareBuffer is ever allocated here (androidshim.cpp), so none becomes a client buffer. */
EXPORT EGLClientBuffer eglGetNativeClientBufferANDROID(const void* buffer) {
  (void)buffer;
  return NULL;
}

/*
 * Fences and images, which Android's libEGL exports by name and the host's has as extensions (or
 * EGL 1.5): forwarded to the host's entry point, found when first called.
 */
#define FORWARD(ret, name, fallback, params, args)                   \
  EXPORT ret name params {                                           \
    static ret(*to) params;                                          \
    if (!live()) return fallback;                                    \
    if (to == NULL) to = (ret(*) params)host.GetProcAddress(#name);  \
    return to ? to args : fallback;                                  \
  }

FORWARD(EGLSync, eglCreateSyncKHR, NULL, (EGLDisplay d, EGLenum t, const EGLint* a), (d, t, a))
FORWARD(EGLBoolean, eglDestroySyncKHR, EGL_FALSE, (EGLDisplay d, EGLSync s), (d, s))
FORWARD(EGLint, eglClientWaitSyncKHR, EGL_FALSE, (EGLDisplay d, EGLSync s, EGLint f, uint64_t t),
        (d, s, f, t))
FORWARD(EGLint, eglWaitSyncKHR, EGL_FALSE, (EGLDisplay d, EGLSync s, EGLint f), (d, s, f))
FORWARD(EGLBoolean, eglGetSyncAttribKHR, EGL_FALSE, (EGLDisplay d, EGLSync s, EGLint a, EGLint* v),
        (d, s, a, v))
FORWARD(EGLint, eglDupNativeFenceFDANDROID, -1, (EGLDisplay d, EGLSync s), (d, s))
FORWARD(EGLSync, eglCreateSync, NULL, (EGLDisplay d, EGLenum t, const EGLAttrib* a), (d, t, a))
FORWARD(EGLBoolean, eglDestroySync, EGL_FALSE, (EGLDisplay d, EGLSync s), (d, s))
FORWARD(EGLint, eglClientWaitSync, EGL_FALSE, (EGLDisplay d, EGLSync s, EGLint f, uint64_t t),
        (d, s, f, t))
FORWARD(EGLBoolean, eglWaitSync, EGL_FALSE, (EGLDisplay d, EGLSync s, EGLint f), (d, s, f))
FORWARD(EGLBoolean, eglGetSyncAttrib, EGL_FALSE,
        (EGLDisplay d, EGLSync s, EGLint a, EGLAttrib* v), (d, s, a, v))
FORWARD(EGLImage, eglCreateImageKHR, NULL,
        (EGLDisplay d, EGLContext c, EGLenum t, EGLClientBuffer b, const EGLint* a),
        (d, c, t, b, a))
FORWARD(EGLBoolean, eglDestroyImageKHR, EGL_FALSE, (EGLDisplay d, EGLImage i), (d, i))
FORWARD(EGLImage, eglCreateImage, NULL,
        (EGLDisplay d, EGLContext c, EGLenum t, EGLClientBuffer b, const EGLAttrib* a),
        (d, c, t, b, a))
FORWARD(EGLBoolean, eglDestroyImage, EGL_FALSE, (EGLDisplay d, EGLImage i), (d, i))

/* An entry point by name: this library's own where it wraps the host's, else the host's. */
EXPORT EGLproc eglGetProcAddress(const char* name) {
  static const struct {
    const char* name;
    EGLproc proc;
  } mine[] = {
    {"eglGetError", (EGLproc)eglGetError},
    {"eglGetDisplay", (EGLproc)eglGetDisplay},
    {"eglGetPlatformDisplay", (EGLproc)eglGetPlatformDisplay},
    {"eglInitialize", (EGLproc)eglInitialize},
    {"eglTerminate", (EGLproc)eglTerminate},
    {"eglQueryString", (EGLproc)eglQueryString},
    {"eglBindAPI", (EGLproc)eglBindAPI},
    {"eglQueryAPI", (EGLproc)eglQueryAPI},
    {"eglReleaseThread", (EGLproc)eglReleaseThread},
    {"eglGetConfigs", (EGLproc)eglGetConfigs},
    {"eglChooseConfig", (EGLproc)eglChooseConfig},
    {"eglGetConfigAttrib", (EGLproc)eglGetConfigAttrib},
    {"eglCreateContext", (EGLproc)eglCreateContext},
    {"eglDestroyContext", (EGLproc)eglDestroyContext},
    {"eglQueryContext", (EGLproc)eglQueryContext},
    {"eglCreateWindowSurface", (EGLproc)eglCreateWindowSurface},
    {"eglCreatePlatformWindowSurface", (EGLproc)eglCreatePlatformWindowSurface},
    {"eglCreatePbufferSurface", (EGLproc)eglCreatePbufferSurface},
    {"eglCreatePbufferFromClientBuffer", (EGLproc)eglCreatePbufferFromClientBuffer},
    {"eglCreatePixmapSurface", (EGLproc)eglCreatePixmapSurface},
    {"eglDestroySurface", (EGLproc)eglDestroySurface},
    {"eglQuerySurface", (EGLproc)eglQuerySurface},
    {"eglSurfaceAttrib", (EGLproc)eglSurfaceAttrib},
    {"eglBindTexImage", (EGLproc)eglBindTexImage},
    {"eglReleaseTexImage", (EGLproc)eglReleaseTexImage},
    {"eglMakeCurrent", (EGLproc)eglMakeCurrent},
    {"eglGetCurrentContext", (EGLproc)eglGetCurrentContext},
    {"eglGetCurrentDisplay", (EGLproc)eglGetCurrentDisplay},
    {"eglGetCurrentSurface", (EGLproc)eglGetCurrentSurface},
    {"eglSwapInterval", (EGLproc)eglSwapInterval},
    {"eglWaitGL", (EGLproc)eglWaitGL},
    {"eglWaitClient", (EGLproc)eglWaitClient},
    {"eglWaitNative", (EGLproc)eglWaitNative},
    {"eglCopyBuffers", (EGLproc)eglCopyBuffers},
    {"eglSwapBuffers", (EGLproc)eglSwapBuffers},
    {"eglSwapBuffersWithDamageKHR", (EGLproc)eglSwapBuffersWithDamageKHR},
    {"eglSetDamageRegionKHR", (EGLproc)eglSetDamageRegionKHR},
    {"eglPresentationTimeANDROID", (EGLproc)eglPresentationTimeANDROID},
    {"eglGetNativeClientBufferANDROID", (EGLproc)eglGetNativeClientBufferANDROID},
    {"eglSwapBuffersWithDamageEXT", (EGLproc)eglSwapBuffersWithDamageKHR},
    {"eglGetPlatformDisplayEXT", (EGLproc)eglGetPlatformDisplay},
    {"eglCreatePlatformWindowSurfaceEXT", (EGLproc)eglCreatePlatformWindowSurface},
  };
  if (name == NULL || !live()) return NULL;
  for (size_t i = 0; i < sizeof mine / sizeof *mine; i++) {
    if (strcmp(name, mine[i].name) == 0) return mine[i].proc;
  }
  return host.GetProcAddress(name);
}
