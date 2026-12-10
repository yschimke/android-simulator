/*
 * ANativeWindow for an APK's own (bionic) libraries, in the bionic route's libandroid.so: a window
 * over the Java Surface it was made from (ANativeWindow_fromSurface), whose frames reach the
 * screen through the simulator's surface views.
 *
 * On a device a native renderer (a game engine's: Unity's, a NativeActivity's) takes its
 * SurfaceView's Surface to native code, makes an ANativeWindow of it and either hands that to EGL
 * (eglCreateWindowSurface) or draws its pixels itself (ANativeWindow_lock / unlockAndPost). Here
 * both end in android_simulator_window_post: the frame is put in the order the simulator's bitmaps
 * keep (ee.schimke.composeai.simulator.gl.NativeWindows.bgra) and handed to NativeWindows.post,
 * which shows it as a SurfaceView's frame, or draws it on the surface's canvas. libEGL.so (egl.c)
 * reads each EGL frame back from the host's OpenGL ES and posts it the same way.
 *
 * The Java helper is found through the Surface's own class loader, the simulator's sandbox, which
 * is not the loader a native thread's FindClass would search.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdlib.h>
#include <string.h>

#include "nativewindow.h"

#define EXPORT __attribute__((visibility("default")))

/* android/rect.h and android/native_window.h, which the build does not otherwise need. */
typedef struct ARect {
  int32_t left, top, right, bottom;
} ARect;
typedef struct ANativeWindow_Buffer {
  int32_t width;
  int32_t height;
  int32_t stride;
  int32_t format;
  void* bits;
  uint32_t reserved[6];
} ANativeWindow_Buffer;

struct ANativeWindow {
  atomic_int refs;
  JavaVM* vm;
  jobject surface; /* global ref: android.view.Surface */
  pthread_mutex_t lock;
  /* ANativeWindow_setBuffersGeometry: 0 is the window's own size, or its default format. */
  int32_t bufferWidth;
  int32_t bufferHeight;
  int32_t format;
  /* ANativeWindow_lock's buffer, kept from lock to lock as a software surface keeps its last
   * frame (a partial redraw builds on it), and the frame the last post converted. */
  uint8_t* locked;
  int isLocked;
  int32_t lockedWidth;
  int32_t lockedHeight;
  int32_t lockedFormat;
  uint8_t* frame;
  size_t frameBytes;
  jobject frameBuffer; /* global ref: a direct ByteBuffer over [frame] */
};

/* NativeWindows' class and methods, from the first Surface a window is made of. */
static pthread_mutex_t javaLock = PTHREAD_MUTEX_INITIALIZER;
static jclass windowsClass;
static jmethodID sizeMethod, translucentMethod, bgraMethod, postMethod;
static int bgraOrder = -1;

static JNIEnv* envOf(JavaVM* vm) {
  JNIEnv* env = NULL;
  if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) == JNI_OK) return env;
  /* A renderer's own thread that has not attached (Unity's attaches; another engine might not). */
  if ((*vm)->AttachCurrentThreadAsDaemon(vm, &env, NULL) != JNI_OK) return NULL;
  return env;
}

static int cleared(JNIEnv* env) {
  if (!(*env)->ExceptionCheck(env)) return 1;
  (*env)->ExceptionDescribe(env);
  (*env)->ExceptionClear(env);
  return 0;
}

/* Finds NativeWindows through [surface]'s class loader, once. Zero on success. */
static int loadJava(JNIEnv* env, jobject surface) {
  pthread_mutex_lock(&javaLock);
  if (windowsClass == NULL) {
    jclass surfaceClass = (*env)->GetObjectClass(env, surface);
    jclass classClass = (*env)->FindClass(env, "java/lang/Class");
    jmethodID getLoader =
        (*env)->GetMethodID(env, classClass, "getClassLoader", "()Ljava/lang/ClassLoader;");
    jobject loader = (*env)->CallObjectMethod(env, surfaceClass, getLoader);
    jclass loaderClass = (*env)->FindClass(env, "java/lang/ClassLoader");
    jmethodID loadClass = (*env)->GetMethodID(env, loaderClass, "loadClass",
                                              "(Ljava/lang/String;)Ljava/lang/Class;");
    jstring name = (*env)->NewStringUTF(env, "ee.schimke.composeai.simulator.gl.NativeWindows");
    jclass found = loader ? (jclass)(*env)->CallObjectMethod(env, loader, loadClass, name) : NULL;
    if (cleared(env) && found != NULL) {
      sizeMethod = (*env)->GetStaticMethodID(env, found, "size", "(Landroid/view/Surface;)[I");
      translucentMethod =
          (*env)->GetStaticMethodID(env, found, "translucent", "(Landroid/view/Surface;)Z");
      bgraMethod = (*env)->GetStaticMethodID(env, found, "bgra", "()Z");
      postMethod = (*env)->GetStaticMethodID(env, found, "post",
                                             "(Landroid/view/Surface;Ljava/nio/ByteBuffer;II)Z");
      if (cleared(env) && sizeMethod && translucentMethod && bgraMethod && postMethod) {
        windowsClass = (jclass)(*env)->NewGlobalRef(env, found);
      }
    }
    if (found) (*env)->DeleteLocalRef(env, found);
    (*env)->DeleteLocalRef(env, name);
    if (loader) (*env)->DeleteLocalRef(env, loader);
    (*env)->DeleteLocalRef(env, loaderClass);
    (*env)->DeleteLocalRef(env, classClass);
    (*env)->DeleteLocalRef(env, surfaceClass);
  }
  int ok = windowsClass != NULL ? 0 : -1;
  pthread_mutex_unlock(&javaLock);
  return ok;
}

/* The surface's own size (its surface view's, or the display's), or 0 x 0. */
static void surfaceSize(ANativeWindow* window, int32_t* width, int32_t* height) {
  *width = 0;
  *height = 0;
  JNIEnv* env = envOf(window->vm);
  if (env == NULL || windowsClass == NULL) return;
  jintArray size =
      (jintArray)(*env)->CallStaticObjectMethod(env, windowsClass, sizeMethod, window->surface);
  if (!cleared(env) || size == NULL) return;
  jint values[2] = {0, 0};
  if ((*env)->GetArrayLength(env, size) >= 2) (*env)->GetIntArrayRegion(env, size, 0, 2, values);
  (*env)->DeleteLocalRef(env, size);
  *width = values[0];
  *height = values[1];
}

EXPORT ANativeWindow* ANativeWindow_fromSurface(JNIEnv* env, jobject surface) {
  if (env == NULL || surface == NULL || loadJava(env, surface) != 0) return NULL;
  ANativeWindow* window = calloc(1, sizeof *window);
  if (window == NULL) return NULL;
  atomic_init(&window->refs, 1);
  (*env)->GetJavaVM(env, &window->vm);
  window->surface = (*env)->NewGlobalRef(env, surface);
  pthread_mutex_init(&window->lock, NULL);
  window->format = SIM_WINDOW_FORMAT_RGBA_8888;
  return window;
}

EXPORT jobject ANativeWindow_toSurface(JNIEnv* env, ANativeWindow* window) {
  return window ? (*env)->NewLocalRef(env, window->surface) : NULL;
}

EXPORT void ANativeWindow_acquire(ANativeWindow* window) {
  if (window) atomic_fetch_add(&window->refs, 1);
}

EXPORT void ANativeWindow_release(ANativeWindow* window) {
  if (window == NULL || atomic_fetch_sub(&window->refs, 1) != 1) return;
  JNIEnv* env = envOf(window->vm);
  if (env) {
    (*env)->DeleteGlobalRef(env, window->surface);
    if (window->frameBuffer) (*env)->DeleteGlobalRef(env, window->frameBuffer);
  }
  pthread_mutex_destroy(&window->lock);
  free(window->locked);
  free(window->frame);
  free(window);
}

EXPORT int32_t ANativeWindow_getWidth(ANativeWindow* window) {
  if (window == NULL) return -EINVAL;
  if (window->bufferWidth > 0) return window->bufferWidth;
  int32_t width, height;
  surfaceSize(window, &width, &height);
  return width;
}

EXPORT int32_t ANativeWindow_getHeight(ANativeWindow* window) {
  if (window == NULL) return -EINVAL;
  if (window->bufferHeight > 0) return window->bufferHeight;
  int32_t width, height;
  surfaceSize(window, &width, &height);
  return height;
}

EXPORT int32_t ANativeWindow_getFormat(ANativeWindow* window) {
  return window ? window->format : -EINVAL;
}

EXPORT int32_t ANativeWindow_setBuffersGeometry(ANativeWindow* window, int32_t width,
                                                int32_t height, int32_t format) {
  if (window == NULL || width < 0 || height < 0 || (width == 0) != (height == 0)) return -EINVAL;
  window->bufferWidth = width;
  window->bufferHeight = height;
  window->format = format > 0 ? format : SIM_WINDOW_FORMAT_RGBA_8888;
  return 0;
}

/* What the window's buffers are drawn with, and the frame rate and dataspace a renderer hints. */
EXPORT int32_t ANativeWindow_setBuffersTransform(ANativeWindow* window, int32_t transform) {
  (void)transform;
  return window ? 0 : -EINVAL;
}
EXPORT int32_t ANativeWindow_setBuffersDataSpace(ANativeWindow* window, int32_t dataSpace) {
  (void)dataSpace;
  return window ? 0 : -EINVAL;
}
EXPORT int32_t ANativeWindow_getBuffersDataSpace(ANativeWindow* window) {
  return window ? 0 : -EINVAL;
}
EXPORT int32_t ANativeWindow_getBuffersDefaultDataSpace(ANativeWindow* window) {
  return window ? 0 : -EINVAL;
}
EXPORT int32_t ANativeWindow_setFrameRate(ANativeWindow* window, float frameRate,
                                          int8_t compatibility) {
  (void)frameRate;
  (void)compatibility;
  return window ? 0 : -EINVAL;
}
EXPORT int32_t ANativeWindow_setFrameRateWithChangeStrategy(ANativeWindow* window, float frameRate,
                                                            int8_t compatibility,
                                                            int8_t strategy) {
  (void)strategy;
  return ANativeWindow_setFrameRate(window, frameRate, compatibility);
}
EXPORT void ANativeWindow_tryAllocateBuffers(ANativeWindow* window) { (void)window; }

static int bytesPerPixel(int32_t format) { return format == SIM_WINDOW_FORMAT_RGB_565 ? 2 : 4; }

EXPORT int32_t ANativeWindow_lock(ANativeWindow* window, ANativeWindow_Buffer* buffer,
                                  ARect* dirty) {
  if (window == NULL || buffer == NULL) return -EINVAL;
  pthread_mutex_lock(&window->lock);
  if (window->isLocked) {
    pthread_mutex_unlock(&window->lock);
    return -EINVAL;
  }
  int32_t width = ANativeWindow_getWidth(window);
  int32_t height = ANativeWindow_getHeight(window);
  if (width <= 0 || height <= 0) {
    pthread_mutex_unlock(&window->lock);
    return -ENODEV;
  }
  int32_t format = window->format;
  if (window->locked == NULL || window->lockedWidth != width || window->lockedHeight != height ||
      window->lockedFormat != format) {
    free(window->locked);
    window->locked = calloc(1, (size_t)width * height * bytesPerPixel(format));
    if (window->locked == NULL) {
      pthread_mutex_unlock(&window->lock);
      return -ENOMEM;
    }
  }
  window->isLocked = 1;
  window->lockedWidth = width;
  window->lockedHeight = height;
  window->lockedFormat = format;
  buffer->width = width;
  buffer->height = height;
  buffer->stride = width;
  buffer->format = format;
  buffer->bits = window->locked;
  if (dirty) {
    dirty->left = 0;
    dirty->top = 0;
    dirty->right = width;
    dirty->bottom = height;
  }
  pthread_mutex_unlock(&window->lock);
  return 0;
}

EXPORT int32_t ANativeWindow_unlockAndPost(ANativeWindow* window) {
  if (window == NULL) return -EINVAL;
  pthread_mutex_lock(&window->lock);
  int wasLocked = window->isLocked;
  window->isLocked = 0;
  pthread_mutex_unlock(&window->lock);
  if (!wasLocked) return -EINVAL;
  /* The buffer is the app's again only at its next lock, so it is read here without the lock. */
  int32_t width = window->lockedWidth, height = window->lockedHeight;
  if (window->lockedFormat != SIM_WINDOW_FORMAT_RGB_565) {
    int opaque = window->lockedFormat != SIM_WINDOW_FORMAT_RGBA_8888 ||
                 !android_simulator_window_translucent(window);
    return android_simulator_window_post(window, window->locked, width, height, 0, opaque);
  }
  uint8_t* rgba = malloc((size_t)width * height * 4);
  if (rgba == NULL) return -ENOMEM;
  const uint16_t* in = (const uint16_t*)window->locked;
  for (size_t i = 0, n = (size_t)width * height; i < n; i++) {
    uint16_t p = in[i];
    uint8_t r = (p >> 11) & 0x1f, g = (p >> 5) & 0x3f, b = p & 0x1f;
    rgba[i * 4] = (uint8_t)((r << 3) | (r >> 2));
    rgba[i * 4 + 1] = (uint8_t)((g << 2) | (g >> 4));
    rgba[i * 4 + 2] = (uint8_t)((b << 3) | (b >> 2));
    rgba[i * 4 + 3] = 0xff;
  }
  int32_t result = android_simulator_window_post(window, rgba, width, height, 0, 1);
  free(rgba);
  return result;
}

EXPORT int android_simulator_window_translucent(ANativeWindow* window) {
  if (window == NULL || windowsClass == NULL) return 0;
  JNIEnv* env = envOf(window->vm);
  if (env == NULL) return 0;
  jboolean translucent =
      (*env)->CallStaticBooleanMethod(env, windowsClass, translucentMethod, window->surface);
  return cleared(env) && translucent;
}

EXPORT int32_t android_simulator_window_post(ANativeWindow* window, const uint8_t* rgba,
                                             int32_t width, int32_t height, int bottomUp,
                                             int opaque) {
  if (window == NULL || rgba == NULL || width <= 0 || height <= 0) return -EINVAL;
  JNIEnv* env = envOf(window->vm);
  if (env == NULL || windowsClass == NULL) return -ENODEV;
  if (bgraOrder < 0) {
    bgraOrder = (*env)->CallStaticBooleanMethod(env, windowsClass, bgraMethod) ? 1 : 0;
    if (!cleared(env)) bgraOrder = 1;
  }
  size_t bytes = (size_t)width * height * 4;
  pthread_mutex_lock(&window->lock);
  if (window->frameBytes != bytes) {
    if (window->frameBuffer) (*env)->DeleteGlobalRef(env, window->frameBuffer);
    window->frameBuffer = NULL;
    free(window->frame);
    window->frame = malloc(bytes);
    window->frameBytes = window->frame ? bytes : 0;
    if (window->frame) {
      jobject direct = (*env)->NewDirectByteBuffer(env, window->frame, (jlong)bytes);
      window->frameBuffer = direct ? (*env)->NewGlobalRef(env, direct) : NULL;
      if (direct) (*env)->DeleteLocalRef(env, direct);
    }
  }
  if (window->frame == NULL || window->frameBuffer == NULL) {
    pthread_mutex_unlock(&window->lock);
    return -ENOMEM;
  }
  /* Rows top-down, in the bitmap's byte order, alpha forced opaque where the surface is opaque. */
  size_t row = (size_t)width * 4;
  for (int32_t y = 0; y < height; y++) {
    const uint8_t* in = rgba + row * (size_t)(bottomUp ? height - 1 - y : y);
    uint8_t* out = window->frame + row * (size_t)y;
    if (!bgraOrder && !opaque) {
      memcpy(out, in, row);
      continue;
    }
    for (int32_t x = 0; x < width; x++, in += 4, out += 4) {
      uint8_t r = in[0], g = in[1], b = in[2], a = opaque ? 0xff : in[3];
      if (bgraOrder) {
        out[0] = b;
        out[1] = g;
        out[2] = r;
      } else {
        out[0] = r;
        out[1] = g;
        out[2] = b;
      }
      out[3] = a;
    }
  }
  /* Under the lock: the Java side copies the frame before it returns, and another post would
   * overwrite it. It calls nothing back here. */
  jboolean posted = (*env)->CallStaticBooleanMethod(env, windowsClass, postMethod,
                                                    window->surface, window->frameBuffer, width,
                                                    height);
  int ok = cleared(env) && posted;
  pthread_mutex_unlock(&window->lock);
  return ok ? 0 : -ENODEV;
}
