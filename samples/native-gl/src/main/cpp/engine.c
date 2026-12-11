// The engine: what a game engine's player does with its SurfaceView, without the game. JNI_OnLoad
// (run by the loader) registers the methods Renderer declares. When the surface changes the engine
// makes an ANativeWindow of it, and its own render thread, attached to the VM, draws OpenGL ES 3
// into it through EGL: a red triangle on green, or on blue once the view is tapped. After ten
// frames it logs `NativeGlSample: PASS` and tells the main thread, through a pipe on the main
// thread's ALooper (GameActivity's way, Unity 6's default), which calls Renderer.onEngineMessage
// there. It asks OpenSL ES for an engine as a game's mixer would at startup, and plays half a second
// of silence through AAudio as Wwise and Oboe find it: dlopen'd by name with RTLD_LOCAL alone (no
// binding mode, which bionic takes), its stream's data callback counting frames, which must keep
// up with the stream's rate as a device's would (`NativeGlSample: PASS audio …`).
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <SLES/OpenSLES.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <dlfcn.h>
#include <android/looper.h>
#include <android/native_window_jni.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

#define TAG "NativeGlSample"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static JavaVM* vm;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
static ANativeWindow* pending;  // the window the render thread is to draw into next
static int windowVersion;       // bumped on each surface change
static atomic_int tapped;
static atomic_int frames;
static char renderer[256] = "";
static int messages[2] = {-1, -1};  // the pipe to the main thread's looper: read, write
static jclass rendererClass;
static jmethodID onEngineMessage;

static const char* VERTEX =
    "#version 300 es\n"
    "layout(location = 0) in vec2 position;\n"
    "void main() { gl_Position = vec4(position, 0.0, 1.0); }\n";
static const char* FRAGMENT =
    "#version 300 es\n"
    "precision mediump float;\n"
    "out vec4 color;\n"
    "void main() { color = vec4(1.0, 0.0, 0.0, 1.0); }\n";

static GLuint shader(GLenum type, const char* source) {
  GLuint s = glCreateShader(type);
  glShaderSource(s, 1, &source, NULL);
  glCompileShader(s);
  GLint ok = 0;
  glGetShaderiv(s, GL_COMPILE_STATUS, &ok);
  if (!ok) {
    char log[512];
    glGetShaderInfoLog(s, sizeof log, NULL, log);
    LOGE("FAIL compile: %s", log);
  }
  return s;
}

// Draws into [window] until the surface changes again; returns the change it stopped for.
static int draw(EGLDisplay display, ANativeWindow* window, int version) {
  // No EGL_SURFACE_TYPE, as many engines ask: EGL's default is a window.
  const EGLint attributes[] = {EGL_RENDERABLE_TYPE,
                               EGL_OPENGL_ES3_BIT, EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8,
                               EGL_BLUE_SIZE, 8, EGL_DEPTH_SIZE, 16, EGL_NONE};
  EGLConfig config;
  EGLint count = 0;
  if (!eglChooseConfig(display, attributes, &config, 1, &count) || count < 1) {
    LOGE("FAIL eglChooseConfig: 0x%x", eglGetError());
    return version;
  }
  EGLint format = 0;
  eglGetConfigAttrib(display, config, EGL_NATIVE_VISUAL_ID, &format);
  ANativeWindow_setBuffersGeometry(window, 0, 0, format);
  const EGLint contextAttributes[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
  EGLContext context = eglCreateContext(display, config, EGL_NO_CONTEXT, contextAttributes);
  EGLSurface surface = eglCreateWindowSurface(display, config, window, NULL);
  if (context == EGL_NO_CONTEXT || surface == EGL_NO_SURFACE ||
      !eglMakeCurrent(display, surface, surface, context)) {
    LOGE("FAIL EGL context or window surface: 0x%x", eglGetError());
    return version;
  }
  snprintf(renderer, sizeof renderer, "%s, %s", glGetString(GL_RENDERER), glGetString(GL_VERSION));
  LOGI("renderer %s; window %dx%d, format %d", renderer, ANativeWindow_getWidth(window),
       ANativeWindow_getHeight(window), format);
  GLuint program = glCreateProgram();
  glAttachShader(program, shader(GL_VERTEX_SHADER, VERTEX));
  glAttachShader(program, shader(GL_FRAGMENT_SHADER, FRAGMENT));
  glLinkProgram(program);
  const GLfloat triangle[] = {-0.6f, -0.4f, 0.6f, -0.4f, 0.0f, 0.6f};
  GLuint buffer;
  glGenBuffers(1, &buffer);
  glBindBuffer(GL_ARRAY_BUFFER, buffer);
  glBufferData(GL_ARRAY_BUFFER, sizeof triangle, triangle, GL_STATIC_DRAW);
  glVertexAttribPointer(0, 2, GL_FLOAT, GL_FALSE, 0, NULL);
  glEnableVertexAttribArray(0);
  int current = version;
  while (current == version) {
    EGLint width = 0, height = 0;
    eglQuerySurface(display, surface, EGL_WIDTH, &width);
    eglQuerySurface(display, surface, EGL_HEIGHT, &height);
    glViewport(0, 0, width, height);
    if (atomic_load(&tapped)) glClearColor(0, 0, 1, 1);
    else glClearColor(0, 1, 0, 1);
    glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
    glUseProgram(program);
    glDrawArrays(GL_TRIANGLES, 0, 3);
    GLenum error = glGetError();
    if (error != GL_NO_ERROR) LOGE("FAIL GL error 0x%x", error);
    if (!eglSwapBuffers(display, surface)) LOGE("FAIL eglSwapBuffers: 0x%x", eglGetError());
    if (atomic_fetch_add(&frames, 1) + 1 == 10) {
      LOGI("PASS 10 frames drawn by the engine's thread (%dx%d)", width, height);
      int32_t count = 10;
      if (messages[1] >= 0 && write(messages[1], &count, sizeof count) != sizeof count) {
        LOGE("FAIL writing to the main looper's pipe");
      }
    }
    pthread_mutex_lock(&lock);
    current = windowVersion;
    pthread_mutex_unlock(&lock);
  }
  eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
  eglDestroySurface(display, surface);
  eglDestroyContext(display, context);
  return current;
}

// The render thread: waits for a window, draws into it until it changes, and again.
static void* render(void* unused) {
  (void)unused;
  JNIEnv* env;
  (*vm)->AttachCurrentThread(vm, &env, NULL);
  EGLDisplay display = eglGetDisplay(EGL_DEFAULT_DISPLAY);
  EGLint major = 0, minor = 0;
  if (!eglInitialize(display, &major, &minor)) {
    LOGE("FAIL eglInitialize: 0x%x", eglGetError());
    return NULL;
  }
  LOGI("EGL %d.%d", major, minor);
  int version = 0;
  for (;;) {
    pthread_mutex_lock(&lock);
    while (pending == NULL || windowVersion == version) pthread_cond_wait(&changed, &lock);
    ANativeWindow* window = pending;
    ANativeWindow_acquire(window);
    version = windowVersion;
    pthread_mutex_unlock(&lock);
    // [version] stays the one drawn: a window that replaced it mid-draw is drawn next.
    draw(display, window, version);
    ANativeWindow_release(window);
  }
  return NULL;
}

static void surfaceChanged(JNIEnv* env, jclass cls, jobject surface) {
  (void)cls;
  ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
  if (surface && window == NULL) LOGE("FAIL ANativeWindow_fromSurface gave no window");
  pthread_mutex_lock(&lock);
  if (pending) ANativeWindow_release(pending);
  pending = window;
  windowVersion++;
  pthread_cond_broadcast(&changed);
  pthread_mutex_unlock(&lock);
}

static void touch(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  atomic_store(&tapped, !atomic_load(&tapped));
  LOGI("tapped: %s", atomic_load(&tapped) ? "blue" : "green");
}

static jint frameCount(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  return atomic_load(&frames);
}

static jstring rendererName(JNIEnv* env, jclass cls) {
  (void)cls;
  return (*env)->NewStringUTF(env, renderer);
}

// On the main thread, from its looper: a message from the engine thread, handed to Java.
static int onMessage(int fd, int events, void* data) {
  (void)events;
  (void)data;
  int32_t count;
  if (read(fd, &count, sizeof count) != sizeof count) return 1;
  JNIEnv* env;
  if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) {
    LOGE("FAIL the main looper's callback ran on a thread outside the VM");
    return 1;
  }
  (*env)->CallStaticVoidMethod(env, rendererClass, onEngineMessage, count);
  return 1;
}

// What a game's mixer does first: an OpenSL ES engine, realized. Without an audio device, it goes on.
static void audio(void) {
  SLObjectItf engine = NULL;
  SLresult result = slCreateEngine(&engine, 0, NULL, 0, NULL, NULL);
  if (result == SL_RESULT_SUCCESS && engine != NULL) {
    result = (*engine)->Realize(engine, SL_BOOLEAN_FALSE);
    LOGI("audio: OpenSL ES engine %s", result == SL_RESULT_SUCCESS ? "realized" : "failed");
    (*engine)->Destroy(engine);
  } else {
    LOGI("audio: no OpenSL ES engine (0x%x); playing silent", (unsigned)result);
  }
}

// AAudio's functions, looked up as a mixer that also runs where it is missing does.
static struct {
  aaudio_result_t (*createBuilder)(AAudioStreamBuilder**);
  void (*setDataCallback)(AAudioStreamBuilder*, AAudioStream_dataCallback, void*);
  void (*setPerformanceMode)(AAudioStreamBuilder*, aaudio_performance_mode_t);
  aaudio_result_t (*openStream)(AAudioStreamBuilder*, AAudioStream**);
  aaudio_result_t (*deleteBuilder)(AAudioStreamBuilder*);
  int32_t (*sampleRate)(AAudioStream*);
  aaudio_result_t (*start)(AAudioStream*);
  aaudio_result_t (*stop)(AAudioStream*);
  aaudio_result_t (*close)(AAudioStream*);
} aaudio;

static atomic_long callbackFrames;

static aaudio_data_callback_result_t fill(AAudioStream* stream, void* user, void* data, int32_t frames) {
  (void)stream, (void)user, (void)data;
  atomic_fetch_add(&callbackFrames, frames);
  return AAUDIO_CALLBACK_RESULT_CONTINUE;
}

static long long millis(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec * 1000LL + t.tv_nsec / 1000000;
}

// Half a second of a callback stream: its callback must have been asked for about that much audio.
static void* playAAudio(void* unused) {
  (void)unused;
  void* lib = dlopen("libaaudio.so", RTLD_LOCAL);
  if (lib == NULL) {
    LOGE("FAIL audio: dlopen(libaaudio.so, RTLD_LOCAL): %s", dlerror());
    return NULL;
  }
  *(void**)&aaudio.createBuilder = dlsym(lib, "AAudio_createStreamBuilder");
  *(void**)&aaudio.setDataCallback = dlsym(lib, "AAudioStreamBuilder_setDataCallback");
  *(void**)&aaudio.setPerformanceMode = dlsym(lib, "AAudioStreamBuilder_setPerformanceMode");
  *(void**)&aaudio.openStream = dlsym(lib, "AAudioStreamBuilder_openStream");
  *(void**)&aaudio.deleteBuilder = dlsym(lib, "AAudioStreamBuilder_delete");
  *(void**)&aaudio.sampleRate = dlsym(lib, "AAudioStream_getSampleRate");
  *(void**)&aaudio.start = dlsym(lib, "AAudioStream_requestStart");
  *(void**)&aaudio.stop = dlsym(lib, "AAudioStream_requestStop");
  *(void**)&aaudio.close = dlsym(lib, "AAudioStream_close");
  AAudioStreamBuilder* builder;
  AAudioStream* stream = NULL;
  if (!aaudio.createBuilder || !aaudio.close || aaudio.createBuilder(&builder) != AAUDIO_OK) {
    LOGE("FAIL audio: no AAudio stream builder");
    return NULL;
  }
  aaudio.setDataCallback(builder, fill, NULL);
  aaudio.setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
  aaudio_result_t opened = aaudio.openStream(builder, &stream);
  aaudio.deleteBuilder(builder);
  if (opened != AAUDIO_OK) {
    LOGE("FAIL audio: AAudio stream did not open (%d)", opened);
    return NULL;
  }
  int32_t rate = aaudio.sampleRate(stream);
  long long started = millis();
  aaudio.start(stream);
  usleep(500 * 1000);
  aaudio.stop(stream);
  long long elapsed = millis() - started;
  long frames = atomic_load(&callbackFrames);
  aaudio.close(stream);
  long expected = (long)rate * elapsed / 1000;
  if (frames >= expected / 2 && frames <= expected * 2) {
    LOGI("PASS audio: AAudio played %ld frames in %lld ms at %d Hz", frames, elapsed, rate);
  } else {
    LOGE("FAIL audio: AAudio played %ld frames in %lld ms at %d Hz (%ld expected)", frames, elapsed,
         rate, expected);
  }
  return NULL;
}

JNIEXPORT jint JNI_OnLoad(JavaVM* loaded, void* reserved) {
  (void)reserved;
  vm = loaded;
  JNIEnv* env;
  if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  jclass renderer = (*env)->FindClass(env, "ee/schimke/composeai/samples/nativegl/Renderer");
  if (renderer == NULL) return JNI_ERR;
  const JNINativeMethod methods[] = {
      {"surfaceChanged", "(Landroid/view/Surface;)V", (void*)surfaceChanged},
      {"touch", "()V", (void*)touch},
      {"frames", "()I", (void*)frameCount},
      {"renderer", "()Ljava/lang/String;", (void*)rendererName},
  };
  if ((*env)->RegisterNatives(env, renderer, methods, 4) != JNI_OK) return JNI_ERR;
  rendererClass = (*env)->NewGlobalRef(env, renderer);
  onEngineMessage = (*env)->GetStaticMethodID(env, renderer, "onEngineMessage", "(I)V");
  // This runs on the main thread (the loader's caller), whose looper GameActivity uses too.
  ALooper* main = ALooper_forThread();
  if (main == NULL) {
    LOGE("FAIL the main thread has no ALooper");
  } else if (pipe(messages) != 0 ||
             ALooper_addFd(main, messages[0], 0, ALOOPER_EVENT_INPUT, onMessage, NULL) != 1) {
    LOGE("FAIL adding a pipe to the main thread's ALooper");
  }
  audio();
  pthread_t thread;
  pthread_create(&thread, NULL, playAAudio, NULL);
  pthread_detach(thread);
  pthread_create(&thread, NULL, render, NULL);
  pthread_detach(thread);
  return JNI_VERSION_1_6;
}
