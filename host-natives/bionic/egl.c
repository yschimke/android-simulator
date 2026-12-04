/*
 * libEGL.so for an APK's own (bionic) libraries: an EGL with no display. A library that links EGL
 * for an optional GPU path (WebRTC's libjingle_peerconnection_so.so asks only
 * eglGetCurrentContext) loads, and finds no display, context or surface; the host's own libEGL
 * cannot draw to an Android window, and a host without one (a CI runner) failed the whole load.
 */
#include <stddef.h>
#include <stdint.h>

typedef void* EGLDisplay;
typedef void* EGLContext;
typedef void* EGLSurface;
typedef void* EGLConfig;
typedef void* EGLNativeWindowType;
typedef void* EGLNativeDisplayType;
typedef unsigned int EGLBoolean;
typedef int32_t EGLint;
typedef unsigned int EGLenum;

#define EGL_FALSE 0
#define EGL_NOT_INITIALIZED 0x3001
#define EXPORT __attribute__((visibility("default")))

EXPORT EGLint eglGetError(void) { return EGL_NOT_INITIALIZED; }
EXPORT EGLDisplay eglGetDisplay(EGLNativeDisplayType d) { (void)d; return NULL; }
EXPORT EGLBoolean eglInitialize(EGLDisplay d, EGLint* major, EGLint* minor) {
  (void)d; (void)major; (void)minor;
  return EGL_FALSE;
}
EXPORT EGLBoolean eglTerminate(EGLDisplay d) { (void)d; return EGL_FALSE; }
EXPORT const char* eglQueryString(EGLDisplay d, EGLint name) { (void)d; (void)name; return NULL; }
EXPORT void (*eglGetProcAddress(const char* name))(void) { (void)name; return NULL; }
EXPORT EGLBoolean eglBindAPI(EGLenum api) { (void)api; return EGL_FALSE; }
EXPORT EGLBoolean eglReleaseThread(void) { return 1; }
EXPORT EGLBoolean eglChooseConfig(EGLDisplay d, const EGLint* attrs, EGLConfig* configs, EGLint size,
                                  EGLint* count) {
  (void)d; (void)attrs; (void)configs; (void)size;
  if (count) *count = 0;
  return EGL_FALSE;
}
EXPORT EGLBoolean eglGetConfigAttrib(EGLDisplay d, EGLConfig c, EGLint attr, EGLint* value) {
  (void)d; (void)c; (void)attr; (void)value;
  return EGL_FALSE;
}
EXPORT EGLContext eglCreateContext(EGLDisplay d, EGLConfig c, EGLContext share, const EGLint* attrs) {
  (void)d; (void)c; (void)share; (void)attrs;
  return NULL;
}
EXPORT EGLBoolean eglDestroyContext(EGLDisplay d, EGLContext c) { (void)d; (void)c; return EGL_FALSE; }
EXPORT EGLSurface eglCreateWindowSurface(EGLDisplay d, EGLConfig c, EGLNativeWindowType w,
                                         const EGLint* attrs) {
  (void)d; (void)c; (void)w; (void)attrs;
  return NULL;
}
EXPORT EGLSurface eglCreatePbufferSurface(EGLDisplay d, EGLConfig c, const EGLint* attrs) {
  (void)d; (void)c; (void)attrs;
  return NULL;
}
EXPORT EGLBoolean eglDestroySurface(EGLDisplay d, EGLSurface s) { (void)d; (void)s; return EGL_FALSE; }
EXPORT EGLBoolean eglQuerySurface(EGLDisplay d, EGLSurface s, EGLint attr, EGLint* value) {
  (void)d; (void)s; (void)attr; (void)value;
  return EGL_FALSE;
}
EXPORT EGLBoolean eglMakeCurrent(EGLDisplay d, EGLSurface draw, EGLSurface read, EGLContext c) {
  (void)d; (void)draw; (void)read; (void)c;
  return EGL_FALSE;
}
EXPORT EGLBoolean eglSwapBuffers(EGLDisplay d, EGLSurface s) { (void)d; (void)s; return EGL_FALSE; }
EXPORT EGLBoolean eglSwapInterval(EGLDisplay d, EGLint interval) { (void)d; (void)interval; return EGL_FALSE; }
EXPORT EGLContext eglGetCurrentContext(void) { return NULL; }
EXPORT EGLDisplay eglGetCurrentDisplay(void) { return NULL; }
EXPORT EGLSurface eglGetCurrentSurface(EGLint which) { (void)which; return NULL; }
