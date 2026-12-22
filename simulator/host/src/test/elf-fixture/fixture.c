// libelffixture.so: a small Android library for ElfLibrariesTest, which loads it into the JVM with
// the ELF loader. Every function answers what an Android device would, and differs in some way from
// what the host's C library or calling convention would give code that was simply mapped and run.
#define _GNU_SOURCE
#include <android/log.h>
#include <dlfcn.h>
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <math.h>
#include <pthread.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/system_properties.h>
#include <unistd.h>

#define CLASS "ee/schimke/composeai/simulator/ElfFixture"
#define JNI(name) JNIEXPORT JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_##name

extern int fixture_dep_twice(int value);  // libelffixturedep.so, by DT_NEEDED

static JavaVM *vm;
static int constructed;
static __thread int per_thread = 7;

__attribute__((constructor)) static void construct(void) { constructed = 1; }

// ---- By name

jint JNI(add)(JNIEnv *env, jclass cls, jint a, jint b) { return a + b; }

// An overload, whose name carries its signature.
jint JNI(size__Ljava_lang_String_2)(JNIEnv *env, jclass cls, jstring s) {
  return (*env)->GetStringUTFLength(env, s);
}

jint JNI(size___3I)(JNIEnv *env, jclass cls, jintArray a) {
  return (*env)->GetArrayLength(env, a);
}

jint JNI(twice)(JNIEnv *env, jclass cls, jint value) { return fixture_dep_twice(value); }

jboolean JNI(constructed)(JNIEnv *env, jclass cls) { return constructed; }

// Calls back into Java with C varargs: more than the registers hold, of several sizes.
jstring JNI(callBack)(JNIEnv *env, jclass cls) {
  jmethodID join = (*env)->GetStaticMethodID(
      env, cls, "join", "(IJFDZBSCLjava/lang/String;IJDI)Ljava/lang/String;");
  if (!join) return NULL;
  jstring text = (*env)->NewStringUTF(env, "text");
  return (*env)->CallStaticObjectMethod(env, cls, join, 1, (jlong)1 << 40, 1.5f, 2.25, JNI_TRUE, -3,
                                        -300, 'x', text, 9, (jlong)-10, 11.5, 12);
}

// ---- Bionic's C library

// errno's numbers and flags are Linux's (EAGAIN is 11, not macOS's 35; O_CREAT 0100, not 0x200).
jint JNI(errnoOfFullPipe)(JNIEnv *env, jclass cls) {
  int fds[2];
  if (pipe2(fds, O_NONBLOCK | O_CLOEXEC)) return -errno;
  char block[4096] = {0};
  while (write(fds[1], block, sizeof block) > 0) {}
  int e = errno;
  close(fds[0]);
  close(fds[1]);
  return e;
}

// struct stat, and open's flags: the size of a file written here in two appends.
jlong JNI(writeAndStat)(JNIEnv *env, jclass cls, jstring jpath) {
  const char *path = (*env)->GetStringUTFChars(env, jpath, NULL);
  jlong size = -1;
  for (int i = 0; i < 2; i++) {
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0600);
    if (fd < 0 || write(fd, "12345", 5) != 5) goto done;
    close(fd);
  }
  struct stat st;
  if (!stat(path, &st) && S_ISREG(st.st_mode)) size = st.st_size;
done:
  (*env)->ReleaseStringUTFChars(env, jpath, path);
  return size;
}

// Its own stdio, formats, properties, log and math.
jstring JNI(format)(JNIEnv *env, jclass cls) {
  char sdk[PROP_VALUE_MAX] = "unset", out[128];
  __system_property_get("ro.build.version.sdk", sdk);
  fprintf(stderr, "elf-fixture: stderr is bionic's\n");
  __android_log_print(ANDROID_LOG_INFO, "elf-fixture", "log %d %s", 1, "two");
  snprintf(out, sizeof out, "%05d|%-4s|%.2f|%lld|sdk=[%s]", 42, "ab", sqrt(2.0), 1LL << 40,
           sdk);
  return (*env)->NewStringUTF(env, out);
}

// ---- Threads: bionic's pthread types, thread locals, and a JVM thread made from here

static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t changed = PTHREAD_COND_INITIALIZER;
static jclass fixture_class;

static void *on_thread(void *arg) {
  int *result = arg;
  JNIEnv *env;
  if ((*vm)->AttachCurrentThread(vm, &env, NULL) != JNI_OK) return NULL;
  jmethodID call = (*env)->GetStaticMethodID(env, fixture_class, "fromThread", "(I)I");
  int answer = (*env)->CallStaticIntMethod(env, fixture_class, call, per_thread);
  (*vm)->DetachCurrentThread(vm);
  pthread_mutex_lock(&lock);
  *result = answer;
  pthread_cond_signal(&changed);
  pthread_mutex_unlock(&lock);
  return NULL;
}

jint JNI(thread)(JNIEnv *env, jclass cls) {
  int result = -1;
  pthread_t t;
  per_thread = 1;  // this thread's; the new one's is still 7
  if (pthread_create(&t, NULL, on_thread, &result)) return -2;
  pthread_mutex_lock(&lock);
  while (result == -1) pthread_cond_wait(&changed, &lock);
  pthread_mutex_unlock(&lock);
  pthread_join(t, NULL);
  return result;
}

// ---- Libraries it opens itself

static void *opened;
static void *open_on_thread(void *name) {
  opened = dlopen(name, RTLD_NOW);
  return opened ? NULL : strdup(dlerror());
}

// From this thread, or one the JVM does not know: null, or what dlerror says.
jstring JNI(open)(JNIEnv *env, jclass cls, jstring jname, jboolean own_thread) {
  const char *name = (*env)->GetStringUTFChars(env, jname, NULL);
  char *error = NULL;
  if (own_thread) {
    pthread_t t;
    pthread_create(&t, NULL, open_on_thread, (void *)name);
    pthread_join(t, (void **)&error);
  } else {
    error = open_on_thread((void *)name);
  }
  (*env)->ReleaseStringUTFChars(env, jname, name);
  jstring result = error ? (*env)->NewStringUTF(env, error) : NULL;
  free(error);
  return result;
}

// ---- Registered by JNI_OnLoad, under names no symbol gives

// Past the registers of either ABI, in the sizes AAPCS64 and Apple's variant of it lay out differently.
static jstring many(JNIEnv *env, jclass cls, jint a, jlong b, jint c, jlong d, jint e, jlong f, jint g,
                    jbyte h, jshort i, jboolean j, jint k, jlong l, jfloat m, jdouble n, jstring o) {
  char out[256];
  const char *s = (*env)->GetStringUTFChars(env, o, NULL);
  snprintf(out, sizeof out, "%d %lld %d %lld %d %lld %d %d %d %d %d %lld %.1f %.1f %s", a,
           (long long)b, c, (long long)d, e, (long long)f, g, h, i, j, k, (long long)l, m, n, s);
  (*env)->ReleaseStringUTFChars(env, o, s);
  return (*env)->NewStringUTF(env, out);
}

static jint loads(JNIEnv *env, jclass cls);
static int onload_calls;

jint JNI_OnLoad(JavaVM *jvm, void *reserved) {
  vm = jvm;
  onload_calls++;
  JNIEnv *env;
  if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  jclass cls = (*env)->FindClass(env, CLASS);  // the app's class, from its loader
  if (!cls) return JNI_ERR;
  fixture_class = (*env)->NewGlobalRef(env, cls);
  static const JNINativeMethod methods[] = {
      {"many", "(IJIJIJIBSZIJFDLjava/lang/String;)Ljava/lang/String;", (void *)many},
      {"onLoadCalls", "()I", (void *)loads},
  };
  return (*env)->RegisterNatives(env, cls, methods, 2) ? JNI_ERR : JNI_VERSION_1_6;
}

static jint loads(JNIEnv *env, jclass cls) { return onload_calls; }
