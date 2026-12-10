/*
 * ANativeWindow for an APK's own (bionic) libraries, in the bionic route's libandroid.so: a window
 * over the Java Surface it was made from (ANativeWindow_fromSurface), whose frames reach the
 * screen through the simulator's surface views.
 *
 * On a device a native renderer (a game engine's: Unity's, a NativeActivity's) takes its
 * SurfaceView's Surface to native code, makes an ANativeWindow of it and either hands that to EGL
 * (eglCreateWindowSurface) or draws its pixels itself (ANativeWindow_lock / unlockAndPost). Here
 * neither converts or posts a frame itself: both hand it to the simulator's Java
 * (ee.schimke.composeai.simulator.gl.NativeWindows), which shows every OpenGL ES frame, Java's and
 * native, one way (WindowFrames): an EGL swap (android_simulator_window_swap, from egl.c) is read
 * back there from the context current on the thread, and a locked buffer is posted as it is.
 *
 * The Java classes are found through the simulator's sandbox class loader, which JNI_OnLoad finds
 * (the one that loads this library: SoLoaderHost's) when the simulator loads it: a native thread's FindClass would
 * search the system loader instead. libEGL.so (egl.c) finds HostGl the same way, here.
 *
 * An APK's own native code does the same: an engine's thread (Wwise's, in a Unity game) attaches
 * and calls FindClass("android/content/Context"), which on a device the boot class path answers.
 * HotSpot answers it from the system class path, which may hold a Context of its own that the app's
 * objects are not instances of. So the JNIEnv's FindClass is swapped, once (JVMTI's
 * SetJNIFunctionTable, which needs no capability), for one that on a thread with no Java frames,
 * an attached native thread, asks the sandbox's loader first, and elsewhere falls back to it when
 * the JVM's own lookup (the calling class's loader) finds nothing.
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
   * frame (a partial redraw builds on it). */
  uint8_t* locked;
  int isLocked;
  int32_t lockedWidth;
  int32_t lockedHeight;
  int32_t lockedFormat;
};

/* NativeWindows' class and methods, found once. */
static pthread_mutex_t javaLock = PTHREAD_MUTEX_INITIALIZER;
static jclass windowsClass;
static jmethodID sizeMethod, postMethod, swapMethod;

/* The JavaVM, and the simulator's sandbox class loader (NativeWindows'), from JNI_OnLoad. */
static JavaVM* javaVm;
static jobject sandboxLoader;

static JNIEnv* envOf(JavaVM* vm) {
  JNIEnv* env = NULL;
  if (vm == NULL) return NULL;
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

/* [object]'s class's loader, as a local ref, or NULL. */
static jobject loaderOf(JNIEnv* env, jclass type) {
  jclass classClass = (*env)->FindClass(env, "java/lang/Class");
  jmethodID getLoader =
      (*env)->GetMethodID(env, classClass, "getClassLoader", "()Ljava/lang/ClassLoader;");
  jobject loader = (*env)->CallObjectMethod(env, type, getLoader);
  (*env)->DeleteLocalRef(env, classClass);
  return cleared(env) ? loader : NULL;
}

/* The class [name] (dotted) through [loader], as a local ref, or NULL. */
static jclass classThrough(JNIEnv* env, jobject loader, const char* name) {
  if (loader == NULL) return NULL;
  jclass loaderClass = (*env)->FindClass(env, "java/lang/ClassLoader");
  jmethodID loadClass = (*env)->GetMethodID(env, loaderClass, "loadClass",
                                            "(Ljava/lang/String;)Ljava/lang/Class;");
  jstring string = (*env)->NewStringUTF(env, name);
  jclass found = (jclass)(*env)->CallObjectMethod(env, loader, loadClass, string);
  (*env)->DeleteLocalRef(env, string);
  (*env)->DeleteLocalRef(env, loaderClass);
  return cleared(env) ? found : NULL;
}

/* JVMTI's function table, by slot (jvmti.h, which the build does not otherwise need): 1-based
 * slot n is entry n - 1. */
#define JVMTI_VERSION_1_2 0x30010200
#define JVMTI_GET_FRAME_COUNT 15
#define JVMTI_DEALLOCATE 46
#define JVMTI_SET_JNI_FUNCTION_TABLE 119
#define JVMTI_GET_JNI_FUNCTION_TABLE 120
typedef void* const* JvmtiEnv;

static JvmtiEnv* jvmtiEnv;
static jclass (*jvmFindClass)(JNIEnv* env, const char* name);
static jclass classClassRef;
static jmethodID forNameMethod;

/* The class [name] (slashed) through the sandbox's loader, initialized as FindClass's are, or
 * NULL with no exception. */
static jclass sandboxClass(JNIEnv* env, const char* name) {
  size_t length = strlen(name);
  char* dotted = malloc(length + 1);
  if (dotted == NULL) return NULL;
  for (size_t i = 0; i <= length; i++) dotted[i] = name[i] == '/' ? '.' : name[i];
  jstring string = (*env)->NewStringUTF(env, dotted);
  free(dotted);
  jclass found = NULL;
  if (string != NULL)
    found = (jclass)(*env)->CallStaticObjectMethod(env, classClassRef, forNameMethod, string,
                                                   JNI_TRUE, sandboxLoader);
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    found = NULL;
  }
  if (string != NULL) (*env)->DeleteLocalRef(env, string);
  return found;
}

/* Whether this thread has no Java frames: an attached native thread's FindClass, which HotSpot
 * answers from the system class path. */
static int nativeOnly(void) {
  typedef int (*GetFrameCount)(JvmtiEnv*, jobject, jint*);
  jint frames = -1;
  if (((GetFrameCount)(*jvmtiEnv)[JVMTI_GET_FRAME_COUNT])(jvmtiEnv, NULL, &frames) != 0) return 0;
  return frames == 0;
}

static jclass findClassOrSandbox(JNIEnv* env, const char* name) {
  if (sandboxLoader == NULL || name == NULL || (*env)->ExceptionCheck(env))
    return jvmFindClass(env, name);
  if (nativeOnly()) {
    jclass found = sandboxClass(env, name);
    if (found != NULL) return found;
    return jvmFindClass(env, name);
  }
  jclass found = jvmFindClass(env, name);
  if (found != NULL) return found;
  jthrowable thrown = (*env)->ExceptionOccurred(env);
  (*env)->ExceptionClear(env);
  found = sandboxClass(env, name);
  if (found == NULL && thrown != NULL) (*env)->Throw(env, thrown);
  if (thrown != NULL) (*env)->DeleteLocalRef(env, thrown);
  return found;
}

static void installFindClass(JavaVM* vm, JNIEnv* env) {
  JvmtiEnv* jvmti = NULL;
  if (jvmFindClass != NULL) return;
  if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK || jvmti == NULL) return;
  jvmtiEnv = jvmti;
  jclass classClass = (*env)->FindClass(env, "java/lang/Class");
  if (classClass == NULL) {
    (*env)->ExceptionClear(env);
    return;
  }
  classClassRef = (*env)->NewGlobalRef(env, classClass);
  (*env)->DeleteLocalRef(env, classClass);
  forNameMethod = (*env)->GetStaticMethodID(
      env, classClassRef, "forName", "(Ljava/lang/String;ZLjava/lang/ClassLoader;)Ljava/lang/Class;");
  if (forNameMethod == NULL) {
    (*env)->ExceptionClear(env);
    return;
  }
  typedef int (*GetTable)(JvmtiEnv*, struct JNINativeInterface**);
  typedef int (*SetTable)(JvmtiEnv*, const struct JNINativeInterface*);
  typedef int (*Deallocate)(JvmtiEnv*, unsigned char*);
  struct JNINativeInterface* table = NULL;
  if (((GetTable)(*jvmti)[JVMTI_GET_JNI_FUNCTION_TABLE])(jvmti, &table) != 0 || table == NULL)
    return;
  jvmFindClass = table->FindClass;
  table->FindClass = findClassOrSandbox;
  if (((SetTable)(*jvmti)[JVMTI_SET_JNI_FUNCTION_TABLE])(jvmti, table) != 0) jvmFindClass = NULL;
  ((Deallocate)(*jvmti)[JVMTI_DEALLOCATE])(jvmti, (unsigned char*)table);
}

/* Called as the simulator loads this library, on a thread whose FindClass sees its sandbox. */
EXPORT jint JNI_OnLoad(JavaVM* vm, void* reserved) {
  (void)reserved;
  javaVm = vm;
  JNIEnv* env = NULL;
  if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_VERSION_1_6;
  /* A class of the simulator's own with no Android in it: initializing android.os.Looper here, in
   * the middle of loading, would be too early for the sandbox's shadows. */
  jclass windows = (*env)->FindClass(env, "ee/schimke/composeai/simulator/gl/NativeWindows");
  if (windows == NULL) {
    (*env)->ExceptionClear(env);
    return JNI_VERSION_1_6;
  }
  jobject loader = loaderOf(env, windows);
  if (loader != NULL) {
    sandboxLoader = (*env)->NewGlobalRef(env, loader);
    (*env)->DeleteLocalRef(env, loader);
    installFindClass(vm, env);
  }
  (*env)->DeleteLocalRef(env, windows);
  return JNI_VERSION_1_6;
}

EXPORT JNIEnv* android_simulator_env(void) {
  if (javaVm == NULL) {
    jsize count = 0;
    if (JNI_GetCreatedJavaVMs(&javaVm, 1, &count) != JNI_OK || count < 1) javaVm = NULL;
  }
  return envOf(javaVm);
}

EXPORT jclass android_simulator_class(JNIEnv* env, const char* name) {
  return env ? classThrough(env, sandboxLoader, name) : NULL;
}

static int32_t post(ANativeWindow* window, const uint8_t* rgba, int32_t width, int32_t height,
                    int opaque);

/* Finds NativeWindows, once: through the sandbox's loader, else [surface]'s. Zero on success. */
static int loadJava(JNIEnv* env, jobject surface) {
  pthread_mutex_lock(&javaLock);
  if (windowsClass == NULL) {
    const char* name = "ee.schimke.composeai.simulator.gl.NativeWindows";
    jclass found = classThrough(env, sandboxLoader, name);
    if (found == NULL && surface != NULL) {
      jclass surfaceClass = (*env)->GetObjectClass(env, surface);
      jobject loader = loaderOf(env, surfaceClass);
      found = classThrough(env, loader, name);
      if (loader) (*env)->DeleteLocalRef(env, loader);
      (*env)->DeleteLocalRef(env, surfaceClass);
    }
    if (found != NULL) {
      sizeMethod = (*env)->GetStaticMethodID(env, found, "size", "(Landroid/view/Surface;)[I");
      postMethod = (*env)->GetStaticMethodID(env, found, "post",
                                             "(Landroid/view/Surface;Ljava/nio/ByteBuffer;IIZ)Z");
      swapMethod = (*env)->GetStaticMethodID(env, found, "swap", "(Landroid/view/Surface;IIZZ)Z");
      if (cleared(env) && sizeMethod && postMethod && swapMethod) {
        windowsClass = (jclass)(*env)->NewGlobalRef(env, found);
      }
      (*env)->DeleteLocalRef(env, found);
    }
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
  }
  pthread_mutex_destroy(&window->lock);
  free(window->locked);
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
    /* An RGBX buffer is opaque; an RGBA one is where its surface is (NativeWindows.post). */
    int opaque = window->lockedFormat != SIM_WINDOW_FORMAT_RGBA_8888;
    return post(window, window->locked, width, height, opaque);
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
  int32_t result = post(window, rgba, width, height, 1);
  free(rgba);
  return result;
}

/* Posts the window's [width] x [height] RGBA buffer, top row first; [opaque] ignores its alpha. */
static int32_t post(ANativeWindow* window, const uint8_t* rgba, int32_t width, int32_t height,
                    int opaque) {
  if (window == NULL || rgba == NULL || width <= 0 || height <= 0) return -EINVAL;
  JNIEnv* env = envOf(window->vm);
  if (env == NULL || windowsClass == NULL) return -ENODEV;
  jobject buffer =
      (*env)->NewDirectByteBuffer(env, (void*)rgba, (jlong)width * height * 4);
  if (buffer == NULL) {
    cleared(env);
    return -ENOMEM;
  }
  jboolean posted = (*env)->CallStaticBooleanMethod(env, windowsClass, postMethod,
                                                    window->surface, buffer, width, height,
                                                    opaque ? JNI_TRUE : JNI_FALSE);
  (*env)->DeleteLocalRef(env, buffer);
  return cleared(env) && posted ? 0 : -ENODEV;
}

EXPORT int android_simulator_window_swap(ANativeWindow* window, int32_t width, int32_t height,
                                         int alphaChannel, int current) {
  if (window == NULL) return -EINVAL;
  JNIEnv* env = envOf(window->vm);
  if (env == NULL || windowsClass == NULL) return -ENODEV;
  jboolean shown = (*env)->CallStaticBooleanMethod(
      env, windowsClass, swapMethod, window->surface, width, height,
      alphaChannel ? JNI_TRUE : JNI_FALSE, current ? JNI_TRUE : JNI_FALSE);
  return cleared(env) && shown ? 0 : -ENODEV;
}
