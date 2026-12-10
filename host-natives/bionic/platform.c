/*
 * More of libandroid.so for an APK's own (bionic) libraries, beside the asset manager and logging
 * (androidshim.cpp) and windows (nativewindow.c): the APIs a native engine's main loop uses.
 *
 * - ALooper is real: a thread's looper is an epoll set and an eventfd to wake it, so an engine
 *   that polls its own file descriptors (a NativeActivity's input pipe, its own message queue)
 *   runs. The Java main thread has one already, as on a device, which its Java Looper services:
 *   GameActivity (Unity 6's default entry point) adds a pipe to it in loadNativeCode, and its
 *   engine thread writes there to have the main thread call into Java. A thread waits on the main
 *   looper's descriptors, and when one is ready posts its callbacks to the main Looper
 *   (ee.schimke.composeai.simulator.gl.NativeLoopers), where they run before it waits again.
 * - ASensorManager has no sensors: their list is empty, and a queue made for none never fires.
 * - AChoreographer is real: a thread's is a timerfd on its ALooper, firing on a 60 Hz grid of
 *   CLOCK_MONOTONIC, whose frame callbacks get that vsync's time. Android Frame Pacing (Swappy,
 *   in Unity's player) waits, as it starts, for its looper thread to have an instance.
 * - AConfiguration answers a phone's defaults (portrait, normal size, API 36), for code that asks before the Java side has told it otherwise.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <jni.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <sys/epoll.h>
#include <sys/eventfd.h>
#include <sys/timerfd.h>
#include <unistd.h>

#define EXPORT __attribute__((visibility("default")))

/* ---- ALooper ---- */

#define ALOOPER_PREPARE_ALLOW_NON_CALLBACKS 1
#define ALOOPER_POLL_WAKE -1
#define ALOOPER_POLL_CALLBACK -2
#define ALOOPER_POLL_TIMEOUT -3
#define ALOOPER_POLL_ERROR -4
#define ALOOPER_EVENT_INPUT 1
#define ALOOPER_EVENT_OUTPUT 2
#define ALOOPER_EVENT_ERROR 4
#define ALOOPER_EVENT_HANGUP 8

typedef int (*ALooper_callbackFunc)(int fd, int events, void* data);

typedef struct Request {
  struct Request* next;
  int fd;
  int ident;
  int events;
  ALooper_callbackFunc callback;
  void* data;
  unsigned generation; /* which registration of [fd] this is: ALooper_addFd bumps it */
} Request;

typedef struct ALooper {
  int refs;
  int epoll;
  int wake;
  int allowNonCallbacks;
  pthread_mutex_t lock;
  Request* requests;
  unsigned generation;
} ALooper;

static __thread ALooper* threadLooper;

/* The thread's own reference to its looper, released when the thread exits, as Android's
 * thread-local looper is: a native worker that prepares one and exits leaks nothing. */
static pthread_key_t threadLooperKey;
static pthread_once_t threadLooperKeyOnce = PTHREAD_ONCE_INIT;

static void releaseThreadLooper(void* looper);
static void makeThreadLooperKey(void) {
  pthread_key_create(&threadLooperKey, releaseThreadLooper);
}

static uint32_t toEpoll(int events) {
  uint32_t out = 0;
  if (events & ALOOPER_EVENT_INPUT) out |= EPOLLIN;
  if (events & ALOOPER_EVENT_OUTPUT) out |= EPOLLOUT;
  return out;
}

static int fromEpoll(uint32_t events) {
  int out = 0;
  if (events & EPOLLIN) out |= ALOOPER_EVENT_INPUT;
  if (events & EPOLLOUT) out |= ALOOPER_EVENT_OUTPUT;
  if (events & EPOLLERR) out |= ALOOPER_EVENT_ERROR;
  if (events & EPOLLHUP) out |= ALOOPER_EVENT_HANGUP;
  return out;
}

static ALooper* newLooper(int opts);
static ALooper* mainLooper(void);

EXPORT ALooper* ALooper_forThread(void) { return threadLooper ? threadLooper : mainLooper(); }

EXPORT ALooper* ALooper_prepare(int opts) {
  if (threadLooper) return threadLooper;
  ALooper* main = mainLooper();
  if (main) return main;
  threadLooper = newLooper(opts);
  if (threadLooper) {
    pthread_once(&threadLooperKeyOnce, makeThreadLooperKey);
    pthread_setspecific(threadLooperKey, threadLooper);
  }
  return threadLooper;
}

static ALooper* newLooper(int opts) {
  ALooper* looper = calloc(1, sizeof *looper);
  if (looper == NULL) return NULL;
  looper->refs = 1;
  looper->allowNonCallbacks = (opts & ALOOPER_PREPARE_ALLOW_NON_CALLBACKS) != 0;
  looper->epoll = epoll_create1(EPOLL_CLOEXEC);
  looper->wake = eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC);
  pthread_mutex_init(&looper->lock, NULL);
  struct epoll_event event = {.events = EPOLLIN, .data.u64 = (uint32_t)looper->wake};
  epoll_ctl(looper->epoll, EPOLL_CTL_ADD, looper->wake, &event);
  return looper;
}

EXPORT void ALooper_acquire(ALooper* looper) {
  if (looper) __atomic_add_fetch(&looper->refs, 1, __ATOMIC_SEQ_CST);
}

EXPORT void ALooper_release(ALooper* looper) {
  if (looper == NULL || __atomic_sub_fetch(&looper->refs, 1, __ATOMIC_SEQ_CST) != 0) return;
  close(looper->epoll);
  close(looper->wake);
  while (looper->requests) {
    Request* next = looper->requests->next;
    free(looper->requests);
    looper->requests = next;
  }
  pthread_mutex_destroy(&looper->lock);
  if (threadLooper == looper) threadLooper = NULL;
  free(looper);
}

static void releaseThreadLooper(void* looper) {
  threadLooper = NULL;
  ALooper_release((ALooper*)looper);
}

EXPORT void ALooper_wake(ALooper* looper) {
  if (looper == NULL) return;
  uint64_t one = 1;
  ssize_t ignored = write(looper->wake, &one, sizeof one);
  (void)ignored;
}

EXPORT int ALooper_addFd(ALooper* looper, int fd, int ident, int events,
                         ALooper_callbackFunc callback, void* data) {
  if (looper == NULL || fd < 0) return -1;
  if (callback == NULL && (!looper->allowNonCallbacks || ident < 0)) return -1;
  pthread_mutex_lock(&looper->lock);
  Request* request = looper->requests;
  while (request && request->fd != fd) request = request->next;
  int existing = request != NULL;
  if (!existing) {
    request = calloc(1, sizeof *request);
    if (request == NULL) {
      pthread_mutex_unlock(&looper->lock);
      return -1;
    }
    request->next = looper->requests;
    looper->requests = request;
  }
  request->fd = fd;
  request->ident = callback ? ALOOPER_POLL_CALLBACK : ident;
  request->events = events;
  request->callback = callback;
  request->data = data;
  request->generation = ++looper->generation;
  /* The registration's generation rides with each event, so an event raised for an earlier
   * registration of the same fd number is never handed to a later one. */
  struct epoll_event event = {.events = toEpoll(events),
                              .data.u64 = ((uint64_t)request->generation << 32) | (uint32_t)fd};
  int result = epoll_ctl(looper->epoll, existing ? EPOLL_CTL_MOD : EPOLL_CTL_ADD, fd, &event);
  /* A descriptor closed while registered left epoll on its own; its number, reused, is new. */
  if (result != 0 && existing && errno == ENOENT) {
    result = epoll_ctl(looper->epoll, EPOLL_CTL_ADD, fd, &event);
  }
  pthread_mutex_unlock(&looper->lock);
  return result == 0 ? 1 : -1;
}

EXPORT int ALooper_removeFd(ALooper* looper, int fd) {
  if (looper == NULL) return -1;
  pthread_mutex_lock(&looper->lock);
  Request** link = &looper->requests;
  while (*link && (*link)->fd != fd) link = &(*link)->next;
  Request* request = *link;
  if (request) {
    *link = request->next;
    epoll_ctl(looper->epoll, EPOLL_CTL_DEL, fd, NULL);
    free(request);
  }
  pthread_mutex_unlock(&looper->lock);
  return request ? 1 : 0;
}

/* Removes [fd]'s registration if it is still the one numbered [generation]. */
static void removeRegistration(ALooper* looper, int fd, unsigned generation) {
  pthread_mutex_lock(&looper->lock);
  Request** link = &looper->requests;
  while (*link && (*link)->fd != fd) link = &(*link)->next;
  Request* request = *link;
  if (request && request->generation == generation) {
    *link = request->next;
    epoll_ctl(looper->epoll, EPOLL_CTL_DEL, fd, NULL);
    free(request);
  }
  pthread_mutex_unlock(&looper->lock);
}

/*
 * Waits up to [timeoutMillis] (forever when negative) for the thread's file descriptors: runs the
 * callbacks of those ready, and returns the ident of the first ready one without a callback, or
 * ALOOPER_POLL_CALLBACK, _WAKE or _TIMEOUT.
 */
EXPORT int ALooper_pollOnce(int timeoutMillis, int* outFd, int* outEvents, void** outData) {
  ALooper* looper = threadLooper;
  if (looper == NULL) return ALOOPER_POLL_ERROR;
  struct epoll_event events[16];
  int count = epoll_wait(looper->epoll, events, 16, timeoutMillis);
  if (count < 0) return errno == EINTR ? ALOOPER_POLL_WAKE : ALOOPER_POLL_ERROR;
  if (count == 0) return ALOOPER_POLL_TIMEOUT;
  int result = ALOOPER_POLL_WAKE;
  for (int i = 0; i < count; i++) {
    int fd = (int)(uint32_t)events[i].data.u64;
    unsigned generation = (unsigned)(events[i].data.u64 >> 32);
    if (fd == looper->wake) {
      uint64_t value;
      while (read(looper->wake, &value, sizeof value) > 0) {
      }
      continue;
    }
    pthread_mutex_lock(&looper->lock);
    Request* request = looper->requests;
    while (request && request->fd != fd) request = request->next;
    /* Gone, or registered again since epoll_wait (an earlier callback in this batch did): the
     * event was the old registration's. */
    if (request && request->generation != generation) request = NULL;
    Request copy = request ? *request : (Request){0};
    pthread_mutex_unlock(&looper->lock);
    if (request == NULL) continue;
    int ready = fromEpoll(events[i].events);
    if (copy.callback) {
      /* Removes only the registration that ran: the callback, or another thread, may have
       * registered [fd] again meanwhile. */
      if (copy.callback(fd, ready, copy.data) == 0) removeRegistration(looper, fd, copy.generation);
      if (result == ALOOPER_POLL_WAKE) result = ALOOPER_POLL_CALLBACK;
    } else if (result < 0) {
      result = copy.ident;
      if (outFd) *outFd = fd;
      if (outEvents) *outEvents = ready;
      if (outData) *outData = copy.data;
    }
  }
  return result;
}

static int64_t nowMillis(void) {
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  return (int64_t)now.tv_sec * 1000 + now.tv_nsec / 1000000;
}

/*
 * As pollOnce, but runs callbacks until an ident, a wake, a timeout or an error. A positive timeout
 * is one deadline for the whole call, as Android's: callbacks do not restart it.
 */
EXPORT int ALooper_pollAll(int timeoutMillis, int* outFd, int* outEvents, void** outData) {
  int64_t deadline = timeoutMillis > 0 ? nowMillis() + timeoutMillis : 0;
  int remaining = timeoutMillis;
  for (;;) {
    int result = ALooper_pollOnce(remaining, outFd, outEvents, outData);
    if (result != ALOOPER_POLL_CALLBACK) return result;
    /* A zero timeout drains what is ready, more than one pollOnce batch, until pollOnce times out. */
    if (timeoutMillis > 0) {
      int64_t left = deadline - nowMillis();
      if (left <= 0) return ALOOPER_POLL_TIMEOUT;
      remaining = (int)left;
    }
  }
}

/* ---- The Java main thread's looper ---- */

static pthread_mutex_t mainLock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t mainDispatched = PTHREAD_COND_INITIALIZER;
static ALooper* theMainLooper;
static int mainPending;
static JavaVM* mainVm;
static jclass loopersClass;
static jmethodID postMethod;

static JNIEnv* currentEnv(void) {
  if (mainVm == NULL) {
    jint (*created)(JavaVM**, jsize, jsize*) =
        (jint(*)(JavaVM**, jsize, jsize*))dlsym(RTLD_DEFAULT, "JNI_GetCreatedJavaVMs");
    jsize count = 0;
    if (created == NULL || created(&mainVm, 1, &count) != JNI_OK || count < 1) mainVm = NULL;
  }
  JNIEnv* env = NULL;
  if (mainVm == NULL || (*mainVm)->GetEnv(mainVm, (void**)&env, JNI_VERSION_1_6) != JNI_OK) {
    return NULL;
  }
  return env;
}

/* Runs on the main thread, posted there by the watcher: the main looper's ready callbacks. */
static void JNICALL dispatchMain(JNIEnv* env, jclass cls, jlong unused) {
  (void)env;
  (void)cls;
  (void)unused;
  ALooper* saved = threadLooper;
  threadLooper = theMainLooper;
  /* One batch, then back to the Java message queue: a descriptor that stays ready (a writable
   * socket) is dispatched again when the watcher, still seeing it ready, posts the next turn. */
  ALooper_pollOnce(0, NULL, NULL, NULL);
  threadLooper = saved;
  pthread_mutex_lock(&mainLock);
  mainPending = 0;
  pthread_cond_broadcast(&mainDispatched);
  pthread_mutex_unlock(&mainLock);
}

/* Waits for the main looper's descriptors, and has the main thread run their callbacks. */
static void* watchMain(void* unused) {
  (void)unused;
  JNIEnv* env = NULL;
  if ((*mainVm)->AttachCurrentThreadAsDaemon(mainVm, &env, NULL) != JNI_OK) return NULL;
  struct pollfd ready = {.fd = theMainLooper->epoll, .events = POLLIN};
  for (;;) {
    if (poll(&ready, 1, -1) <= 0) continue;
    pthread_mutex_lock(&mainLock);
    mainPending = 1;
    pthread_mutex_unlock(&mainLock);
    (*env)->CallStaticVoidMethod(env, loopersClass, postMethod, (jlong)(intptr_t)theMainLooper);
    if ((*env)->ExceptionCheck(env)) {
      (*env)->ExceptionDescribe(env);
      (*env)->ExceptionClear(env);
    }
    pthread_mutex_lock(&mainLock);
    while (mainPending) pthread_cond_wait(&mainDispatched, &mainLock);
    pthread_mutex_unlock(&mainLock);
  }
  return NULL;
}

/* NativeLoopers, through android.os.Looper's class loader (the simulator's sandbox). */
static jclass loadLoopers(JNIEnv* env) {
  jclass looper = (*env)->FindClass(env, "android/os/Looper");
  if (looper == NULL) return NULL;
  jclass classClass = (*env)->FindClass(env, "java/lang/Class");
  jmethodID getLoader =
      (*env)->GetMethodID(env, classClass, "getClassLoader", "()Ljava/lang/ClassLoader;");
  jobject loader = (*env)->CallObjectMethod(env, looper, getLoader);
  jclass loaderClass = (*env)->FindClass(env, "java/lang/ClassLoader");
  jmethodID loadClass = (*env)->GetMethodID(env, loaderClass, "loadClass",
                                            "(Ljava/lang/String;)Ljava/lang/Class;");
  jstring name = (*env)->NewStringUTF(env, "ee.schimke.composeai.simulator.gl.NativeLoopers");
  jclass found = loader ? (jclass)(*env)->CallObjectMethod(env, loader, loadClass, name) : NULL;
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionClear(env);
    found = NULL;
  }
  return found;
}

static void startMain(void) {
  JNIEnv* env = currentEnv();
  if (env == NULL) return;
  jclass looper = (*env)->FindClass(env, "android/os/Looper");
  if (looper == NULL) {
    (*env)->ExceptionClear(env);
    return;
  }
  jmethodID my = (*env)->GetStaticMethodID(env, looper, "myLooper", "()Landroid/os/Looper;");
  jmethodID main = (*env)->GetStaticMethodID(env, looper, "getMainLooper", "()Landroid/os/Looper;");
  jobject mine = (*env)->CallStaticObjectMethod(env, looper, my);
  jobject theirs = (*env)->CallStaticObjectMethod(env, looper, main);
  int onMain = mine != NULL && (*env)->IsSameObject(env, mine, theirs);
  if ((*env)->ExceptionCheck(env) || !onMain) {
    (*env)->ExceptionClear(env);
    return;
  }
  jclass found = loadLoopers(env);
  if (found == NULL) return;
  JNINativeMethod dispatch = {"dispatch", "(J)V", (void*)dispatchMain};
  postMethod = (*env)->GetStaticMethodID(env, found, "post", "(J)V");
  if (postMethod == NULL || (*env)->RegisterNatives(env, found, &dispatch, 1) != JNI_OK) {
    (*env)->ExceptionClear(env);
    return;
  }
  loopersClass = (jclass)(*env)->NewGlobalRef(env, found);
  ALooper* made = newLooper(ALOOPER_PREPARE_ALLOW_NON_CALLBACKS);
  if (made == NULL) return;
  made->refs = 1 << 30; /* the main thread's: never released */
  theMainLooper = made;
  threadLooper = made;
  pthread_t watcher;
  pthread_create(&watcher, NULL, watchMain, NULL);
  pthread_detach(watcher);
}

/*
 * The Java main thread's looper, made the first time that thread asks for one; NULL on any other
 * thread, which has none until it prepares its own.
 */
static ALooper* mainLooper(void) {
  if (theMainLooper == NULL) {
    /* Only the main thread makes it, so another thread asking first does not settle it. */
    JNIEnv* env = currentEnv();
    if (env == NULL) return NULL;
    pthread_mutex_lock(&mainLock);
    if (theMainLooper == NULL) startMain();
    pthread_mutex_unlock(&mainLock);
  }
  return theMainLooper && threadLooper == theMainLooper ? theMainLooper : NULL;
}

/* ---- ASensorManager: no sensors ---- */

typedef struct ASensorManager {
  int unused;
} ASensorManager;
typedef struct ASensorEventQueue {
  ALooper* looper;
} ASensorEventQueue;
typedef const void* ASensorRef;
typedef ASensorRef const* ASensorList;

static ASensorManager sensorManager;

EXPORT ASensorManager* ASensorManager_getInstance(void) { return &sensorManager; }
EXPORT ASensorManager* ASensorManager_getInstanceForPackage(const char* package) {
  (void)package;
  return &sensorManager;
}
EXPORT int ASensorManager_getSensorList(ASensorManager* manager, ASensorList* list) {
  static const ASensorRef none[1] = {NULL};
  (void)manager;
  if (list) *list = none;
  return 0;
}
EXPORT int ASensorManager_getDynamicSensorList(ASensorManager* manager, ASensorList* list) {
  return ASensorManager_getSensorList(manager, list);
}
EXPORT ASensorRef ASensorManager_getDefaultSensor(ASensorManager* manager, int type) {
  (void)manager;
  (void)type;
  return NULL;
}
EXPORT ASensorRef ASensorManager_getDefaultSensorEx(ASensorManager* manager, int type,
                                                    int wakeUp) {
  (void)manager;
  (void)type;
  (void)wakeUp;
  return NULL;
}
/* There are no sensors, so these are only ever asked of NULL; they answer as for an unknown one. */
EXPORT const char* ASensor_getName(ASensorRef sensor) {
  (void)sensor;
  return "";
}
EXPORT const char* ASensor_getVendor(ASensorRef sensor) {
  (void)sensor;
  return "";
}
EXPORT int ASensor_getType(ASensorRef sensor) {
  (void)sensor;
  return 0;
}
EXPORT float ASensor_getResolution(ASensorRef sensor) {
  (void)sensor;
  return 0;
}
EXPORT int ASensor_getMinDelay(ASensorRef sensor) {
  (void)sensor;
  return 0;
}
EXPORT const char* ASensor_getStringType(ASensorRef sensor) {
  (void)sensor;
  return "";
}
EXPORT int ASensor_getReportingMode(ASensorRef sensor) {
  (void)sensor;
  return 0;
}
EXPORT int ASensor_isWakeUpSensor(ASensorRef sensor) {
  (void)sensor;
  return 0;
}
EXPORT int ASensor_getHandle(ASensorRef sensor) {
  (void)sensor;
  return 0;
}

EXPORT ASensorEventQueue* ASensorManager_createEventQueue(ASensorManager* manager, ALooper* looper,
                                                          int ident, ALooper_callbackFunc callback,
                                                          void* data) {
  (void)manager;
  (void)ident;
  (void)callback;
  (void)data;
  ASensorEventQueue* queue = calloc(1, sizeof *queue);
  if (queue) queue->looper = looper;
  return queue;
}
EXPORT int ASensorManager_destroyEventQueue(ASensorManager* manager, ASensorEventQueue* queue) {
  (void)manager;
  free(queue);
  return 0;
}
EXPORT int ASensorEventQueue_enableSensor(ASensorEventQueue* queue, ASensorRef sensor) {
  (void)queue;
  return sensor ? 0 : -EINVAL;
}
EXPORT int ASensorEventQueue_disableSensor(ASensorEventQueue* queue, ASensorRef sensor) {
  (void)queue;
  return sensor ? 0 : -EINVAL;
}
EXPORT int ASensorEventQueue_registerSensor(ASensorEventQueue* queue, ASensorRef sensor,
                                            int32_t samplingPeriodUs, int64_t maxBatchReportLatencyUs) {
  (void)queue;
  (void)samplingPeriodUs;
  (void)maxBatchReportLatencyUs;
  return sensor ? 0 : -EINVAL;
}
EXPORT int ASensorEventQueue_setEventRate(ASensorEventQueue* queue, ASensorRef sensor,
                                          int32_t usec) {
  (void)queue;
  (void)usec;
  return sensor ? 0 : -EINVAL;
}
EXPORT int ASensorEventQueue_hasEvents(ASensorEventQueue* queue) {
  (void)queue;
  return 0;
}
EXPORT ssize_t ASensorEventQueue_getEvents(ASensorEventQueue* queue, void* events, size_t count) {
  (void)queue;
  (void)events;
  (void)count;
  return 0;
}

/* ---- AChoreographer: frame callbacks at 60 Hz on the thread's looper ---- */

#define VSYNC_NANOS 16666667LL

typedef void (*FrameCallback)(long frameTimeNanos, void* data);
typedef void (*FrameCallback64)(int64_t frameTimeNanos, void* data);

typedef struct FramePost {
  struct FramePost* next;
  int64_t due; /* CLOCK_MONOTONIC */
  FrameCallback callback;
  FrameCallback64 callback64;
  void* data;
} FramePost;

typedef struct AChoreographer {
  ALooper* looper;
  int timer;
  pthread_mutex_t lock;
  FramePost* posts;
} AChoreographer;

static __thread AChoreographer* threadChoreographer;

/* A thread's choreographer goes when the thread exits, as its looper does: its timer leaves the
 * looper, which it holds a reference to (so whichever goes first, the looper outlives it). */
static pthread_key_t threadChoreographerKey;
static pthread_once_t threadChoreographerKeyOnce = PTHREAD_ONCE_INIT;

static void releaseThreadChoreographer(void* choreographer) {
  AChoreographer* c = choreographer;
  if (threadChoreographer == c) threadChoreographer = NULL;
  ALooper_removeFd(c->looper, c->timer);
  close(c->timer);
  while (c->posts) {
    FramePost* next = c->posts->next;
    free(c->posts);
    c->posts = next;
  }
  pthread_mutex_destroy(&c->lock);
  ALooper_release(c->looper);
  free(c);
}

static void makeThreadChoreographerKey(void) {
  pthread_key_create(&threadChoreographerKey, releaseThreadChoreographer);
}

static int64_t monotonicNanos(void) {
  struct timespec now;
  clock_gettime(CLOCK_MONOTONIC, &now);
  return (int64_t)now.tv_sec * 1000000000LL + now.tv_nsec;
}

/* The first vsync at or after `at`. */
static int64_t vsyncAfter(int64_t at) { return (at + VSYNC_NANOS - 1) / VSYNC_NANOS * VSYNC_NANOS; }

/* Arms the timer for the earliest post; with the lock held. */
static void armChoreographer(AChoreographer* c) {
  int64_t due = INT64_MAX;
  for (FramePost* p = c->posts; p; p = p->next)
    if (p->due < due) due = p->due;
  struct itimerspec when = {0};
  if (due != INT64_MAX) {
    when.it_value.tv_sec = due / 1000000000LL;
    when.it_value.tv_nsec = due % 1000000000LL;
  }
  timerfd_settime(c->timer, TFD_TIMER_ABSTIME, &when, NULL);
}

/* The looper's callback: runs every post that is due, at its vsync's time. */
static int choreographerFired(int fd, int events, void* data) {
  (void)events;
  AChoreographer* c = data;
  uint64_t expirations;
  while (read(fd, &expirations, sizeof expirations) > 0) {
  }
  int64_t now = monotonicNanos();
  int64_t frameTime = now / VSYNC_NANOS * VSYNC_NANOS;
  FramePost* due = NULL;
  pthread_mutex_lock(&c->lock);
  for (FramePost** p = &c->posts; *p;) {
    if ((*p)->due <= now) {
      FramePost* post = *p;
      *p = post->next;
      post->next = due;
      due = post;
    } else {
      p = &(*p)->next;
    }
  }
  armChoreographer(c);
  pthread_mutex_unlock(&c->lock);
  /* In the order posted (the list above is reversed). */
  FramePost* ordered = NULL;
  while (due) {
    FramePost* next = due->next;
    due->next = ordered;
    ordered = due;
    due = next;
  }
  while (ordered) {
    FramePost* post = ordered;
    ordered = post->next;
    if (post->callback64) post->callback64(frameTime, post->data);
    else post->callback((long)frameTime, post->data);
    free(post);
  }
  return 1;
}

/* This thread's, made on its looper (as on a device, none for a thread with no looper). */
EXPORT AChoreographer* AChoreographer_getInstance(void) {
  if (threadChoreographer) return threadChoreographer;
  ALooper* looper = ALooper_forThread();
  if (!looper) return NULL;
  AChoreographer* c = calloc(1, sizeof *c);
  if (!c) return NULL;
  c->timer = timerfd_create(CLOCK_MONOTONIC, TFD_NONBLOCK | TFD_CLOEXEC);
  if (c->timer < 0) {
    free(c);
    return NULL;
  }
  pthread_mutex_init(&c->lock, NULL);
  c->looper = looper;
  if (ALooper_addFd(looper, c->timer, ALOOPER_POLL_CALLBACK, ALOOPER_EVENT_INPUT,
                    choreographerFired, c) != 1) {
    close(c->timer);
    free(c);
    return NULL;
  }
  ALooper_acquire(looper);
  threadChoreographer = c;
  pthread_once(&threadChoreographerKeyOnce, makeThreadChoreographerKey);
  pthread_setspecific(threadChoreographerKey, c);
  return c;
}

static void postFrame(AChoreographer* c, FrameCallback callback, FrameCallback64 callback64,
                      void* data, int64_t delayMillis) {
  if (!c || (!callback && !callback64)) return;
  FramePost* post = calloc(1, sizeof *post);
  if (!post) return;
  post->callback = callback;
  post->callback64 = callback64;
  post->data = data;
  /* The next vsync after the delay, never the one that is now (it has been drawn). */
  post->due = vsyncAfter(monotonicNanos() + delayMillis * 1000000LL + 1);
  pthread_mutex_lock(&c->lock);
  post->next = c->posts;
  c->posts = post;
  armChoreographer(c);
  pthread_mutex_unlock(&c->lock);
}

EXPORT void AChoreographer_postFrameCallback(AChoreographer* c, FrameCallback callback,
                                             void* data) {
  postFrame(c, callback, NULL, data, 0);
}
EXPORT void AChoreographer_postFrameCallbackDelayed(AChoreographer* c, FrameCallback callback,
                                                    void* data, long delayMillis) {
  postFrame(c, callback, NULL, data, delayMillis);
}
EXPORT void AChoreographer_postFrameCallback64(AChoreographer* c, FrameCallback64 callback,
                                               void* data) {
  postFrame(c, NULL, callback, data, 0);
}
EXPORT void AChoreographer_postFrameCallbackDelayed64(AChoreographer* c, FrameCallback64 callback,
                                                      void* data, uint32_t delayMillis) {
  postFrame(c, NULL, callback, data, delayMillis);
}
/* The rate never changes, so a refresh-rate callback is never called. */
EXPORT void AChoreographer_registerRefreshRateCallback(AChoreographer* c, void* callback,
                                                       void* data) {
  (void)c;
  (void)callback;
  (void)data;
}
EXPORT void AChoreographer_unregisterRefreshRateCallback(AChoreographer* c, void* callback,
                                                         void* data) {
  (void)c;
  (void)callback;
  (void)data;
}

/* ---- AConfiguration: a phone's defaults ---- */

typedef struct AConfiguration {
  int32_t orientation, density, keyboard, navigation, keysHidden, navHidden, sdkVersion,
      screenSize, screenLong, uiModeType, uiModeNight, screenWidthDp, screenHeightDp,
      smallestScreenWidthDp, layoutDirection, touchscreen, mcc, mnc;
  char language[2];
  char country[2];
} AConfiguration;

EXPORT AConfiguration* AConfiguration_new(void) {
  AConfiguration* config = calloc(1, sizeof *config);
  if (config == NULL) return NULL;
  config->orientation = 1;   /* ACONFIGURATION_ORIENTATION_PORT */
  config->density = 420;     /* the simulator's phone */
  config->keyboard = 1;      /* ACONFIGURATION_KEYBOARD_NOKEYS */
  config->navigation = 1;    /* ACONFIGURATION_NAVIGATION_NONAV */
  config->keysHidden = 3;    /* ACONFIGURATION_KEYSHIDDEN_SOFT */
  config->navHidden = 2;     /* ACONFIGURATION_NAVHIDDEN_YES */
  config->touchscreen = 3;   /* ACONFIGURATION_TOUCHSCREEN_FINGER */
  config->screenSize = 2;    /* ACONFIGURATION_SCREENSIZE_NORMAL */
  config->screenLong = 2;    /* ACONFIGURATION_SCREENLONG_YES */
  config->uiModeType = 1;    /* ACONFIGURATION_UI_MODE_TYPE_NORMAL */
  config->uiModeNight = 1;   /* ACONFIGURATION_UI_MODE_NIGHT_NO */
  config->screenWidthDp = 411;
  config->screenHeightDp = 914;
  config->smallestScreenWidthDp = 411;
  config->layoutDirection = 1; /* ACONFIGURATION_LAYOUTDIR_LTR */
  config->sdkVersion = 36;
  memcpy(config->language, "en", 2);
  memcpy(config->country, "US", 2);
  return config;
}
EXPORT void AConfiguration_delete(AConfiguration* config) { free(config); }
EXPORT void AConfiguration_fromAssetManager(AConfiguration* out, void* manager) {
  (void)manager;
  AConfiguration* defaults = AConfiguration_new();
  if (out && defaults) *out = *defaults;
  free(defaults);
}
EXPORT void AConfiguration_copy(AConfiguration* dest, AConfiguration* src) {
  if (dest && src) *dest = *src;
}
EXPORT void AConfiguration_getLanguage(AConfiguration* c, char* out) { memcpy(out, c->language, 2); }
EXPORT void AConfiguration_getCountry(AConfiguration* c, char* out) { memcpy(out, c->country, 2); }
EXPORT void AConfiguration_setLanguage(AConfiguration* c, const char* in) {
  if (in) memcpy(c->language, in, 2);
}
EXPORT void AConfiguration_setCountry(AConfiguration* c, const char* in) {
  if (in) memcpy(c->country, in, 2);
}
EXPORT int32_t AConfiguration_diff(AConfiguration* a, AConfiguration* b) {
  return a && b && memcmp(a, b, sizeof *a) != 0 ? -1 : 0;
}
EXPORT int32_t AConfiguration_match(AConfiguration* base, AConfiguration* requested) {
  (void)base;
  (void)requested;
  return 1;
}
EXPORT int32_t AConfiguration_isBetterThan(AConfiguration* base, AConfiguration* test,
                                           AConfiguration* requested) {
  (void)base;
  (void)test;
  (void)requested;
  return 0;
}

#define FIELD(Name, field)                                                     \
  EXPORT int32_t AConfiguration_get##Name(AConfiguration* c) { return c->field; } \
  EXPORT void AConfiguration_set##Name(AConfiguration* c, int32_t v) { c->field = v; }

FIELD(Mcc, mcc)
FIELD(Mnc, mnc)
FIELD(Orientation, orientation)
FIELD(Touchscreen, touchscreen)
FIELD(Density, density)
FIELD(Keyboard, keyboard)
FIELD(Navigation, navigation)
FIELD(KeysHidden, keysHidden)
FIELD(NavHidden, navHidden)
FIELD(SdkVersion, sdkVersion)
FIELD(ScreenSize, screenSize)
FIELD(ScreenLong, screenLong)
FIELD(UiModeType, uiModeType)
FIELD(UiModeNight, uiModeNight)
FIELD(ScreenWidthDp, screenWidthDp)
FIELD(ScreenHeightDp, screenHeightDp)
FIELD(SmallestScreenWidthDp, smallestScreenWidthDp)
FIELD(LayoutDirection, layoutDirection)
