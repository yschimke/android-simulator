/*
 * Loads an APK's bionic library with RTLD_DEEPBIND, for SoLoaderHost.
 *
 * The JVM's libjvm.so links GNU's libstdc++ and libgcc_s, and the java launcher loads it into the
 * global scope, which glibc searches first: an Android library's imports of the C++ runtime
 * (__cxa_throw, __gxx_personality_v0, std::exception's type_info) would bind there, while its
 * code was built against LLVM's libc++ and unwinder (libc++_shared.so beside it, and the
 * libunwind each library links in). With RTLD_DEEPBIND a library, and every dependency the same
 * dlopen loads, looks in its own dependencies first. The JVM's own System.load of it afterwards
 * finds it loaded and keeps that, so it still runs JNI_OnLoad and finds `Java_` symbols.
 *
 * Loading this library also wraps the JVM's JNI GetFieldID, through JVM TI's JNI function table: an
 * Android library's own JNI code asks for fields of ART's core classes by their Android names,
 * and HotSpot aborts the process on a field it lacks. java.io.FileDescriptor's int is
 * `descriptor` on Android and `fd` on OpenJDK (Material Files' libsyscall.so reads it).
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

/*
 * The JVM TI functions this uses, by their place in jvmtiInterface_1 (jvmti.h), so the build needs
 * only the NDK's jni.h: entries 120 and 121 (counting from 1), SetJNIFunctionTable and
 * GetJNIFunctionTable, and 47, Deallocate.
 */
typedef struct JvmtiFunctions* JvmtiEnv;
struct JvmtiFunctions {
  void* entries[130];
};
typedef int (*SetJniTable)(JvmtiEnv* env, const struct JNINativeInterface* table);
typedef int (*GetJniTable)(JvmtiEnv* env, struct JNINativeInterface** table);
typedef int (*Deallocate)(JvmtiEnv* env, unsigned char* mem);
#define JVMTI_VERSION_1_2 0x30010200

static jfieldID (*jvmGetFieldID)(JNIEnv*, jclass, const char*, const char*);

/* An Android field name for one OpenJDK has under another: [cls]'s [name], or NULL. */
static const char* openJdkField(JNIEnv* env, jclass cls, const char* name, const char* sig) {
  if (strcmp(name, "descriptor") != 0 || strcmp(sig, "I") != 0) return NULL;
  jclass fileDescriptor = (*env)->FindClass(env, "java/io/FileDescriptor");
  if (fileDescriptor == NULL) {
    (*env)->ExceptionClear(env);
    return NULL;
  }
  jboolean same = (*env)->IsSameObject(env, cls, fileDescriptor);
  (*env)->DeleteLocalRef(env, fileDescriptor);
  return same ? "fd" : NULL;
}

static jfieldID getFieldID(JNIEnv* env, jclass cls, const char* name, const char* sig) {
  const char* renamed = name && sig && cls ? openJdkField(env, cls, name, sig) : NULL;
  return jvmGetFieldID(env, cls, renamed ? renamed : name, sig);
}

static void wrapGetFieldID(JNIEnv* env) {
  if (jvmGetFieldID != NULL) return;
  JavaVM* vm;
  JvmtiEnv* jvmti;
  if ((*env)->GetJavaVM(env, &vm) != 0) return;
  if ((*vm)->GetEnv(vm, (void**)&jvmti, JVMTI_VERSION_1_2) != JNI_OK) return;
  struct JNINativeInterface* table;
  if (((GetJniTable)(*jvmti)->entries[120])(jvmti, &table) != 0) return;
  jvmGetFieldID = table->GetFieldID;
  table->GetFieldID = getFieldID;
  ((SetJniTable)(*jvmti)->entries[119])(jvmti, table);
  ((Deallocate)(*jvmti)->entries[46])(jvmti, (unsigned char*)table);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
  (void)reserved;
  JNIEnv* env;
  if ((*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6) == JNI_OK) wrapGetFieldID(env);
  return JNI_VERSION_1_6;
}

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_SoLoaderHost_deepBind(JNIEnv* env, jclass cls, jstring path) {
  (void)cls;
  const char* p = (*env)->GetStringUTFChars(env, path, NULL);
  void* handle = dlopen(p, RTLD_LAZY | RTLD_LOCAL | RTLD_DEEPBIND);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return handle ? NULL : (*env)->NewStringUTF(env, dlerror());
}

/*
 * The run's native error report (report.h): one entry per distinct source, area and message, with
 * how often it happened. A simulator error is printed the first time; an app's was already logged
 * by the app. SoLoaderHost's nativeErrors hands the entries to ErrorReport. Capped: past
 * MAX_ERRORS distinct ones only `dropped` counts.
 */
#define MAX_ERRORS 512
struct NativeError {
  char* source;
  char* area;
  char* message;
  long count;
};
static struct NativeError errors[MAX_ERRORS];
static int errorCount;
static long dropped;
static pthread_mutex_t errorsLock = PTHREAD_MUTEX_INITIALIZER;

/* [text] made safe as JNI's modified UTF-8 and as one tab-separated field: ASCII only. */
static void printable(char* out, size_t size, const char* text) {
  size_t i = 0;
  for (; text[i] && i + 1 < size; i++) {
    unsigned char c = (unsigned char)text[i];
    out[i] = c >= 0x80 ? '?' : c < 0x20 ? ' ' : (char)c;
  }
  while (i > 0 && out[i - 1] == ' ') i--; /* a log's trailing newline */
  out[i] = 0;
}

__attribute__((visibility("default"))) void android_simulator_report(const char* rawSource,
                                                                      const char* rawArea,
                                                                      const char* rawMessage) {
  if (!rawSource || !rawArea || !rawMessage) return;
  char source[32], area[128], message[1024];
  printable(source, sizeof source, rawSource);
  printable(area, sizeof area, rawArea);
  printable(message, sizeof message, rawMessage);
  int first = 0;
  pthread_mutex_lock(&errorsLock);
  int i = 0;
  for (; i < errorCount; i++) {
    if (strcmp(errors[i].message, message) == 0 && strcmp(errors[i].area, area) == 0 &&
        strcmp(errors[i].source, source) == 0) {
      errors[i].count++;
      break;
    }
  }
  if (i == errorCount) {
    if (errorCount < MAX_ERRORS) {
      errors[errorCount++] = (struct NativeError){strdup(source), strdup(area), strdup(message), 1};
      first = 1;
    } else {
      dropped++;
    }
  }
  pthread_mutex_unlock(&errorsLock);
  if (first && strcmp(source, "app") != 0) {
    char line[1200];
    int n = snprintf(line, sizeof line, "android-simulator: %s: %s\n", area, message);
    if (n > 0) {
      ssize_t ignored = write(2, line, (size_t)n < sizeof line ? (size_t)n : sizeof line - 1);
      (void)ignored;
    }
  }
}

/* Global, so report.h's lookup by name finds android_simulator_report from any library. */
__attribute__((constructor)) static void shareReport(void) {
  Dl_info self;
  if (dladdr((void*)android_simulator_report, &self) && self.dli_fname) {
    dlopen(self.dli_fname, RTLD_LAZY | RTLD_NOLOAD | RTLD_GLOBAL);
  }
}

/*
 * The entries, one a line as "source\tarea\tcount\tmessage", then "dropped\t<n>" when the cap was
 * reached; malloc'd, for the caller to free.
 */
__attribute__((visibility("default"))) char* android_simulator_errors(void) {
  pthread_mutex_lock(&errorsLock);
  size_t size = 64;
  for (int i = 0; i < errorCount; i++) {
    size += strlen(errors[i].source) + strlen(errors[i].area) + strlen(errors[i].message) + 32;
  }
  char* text = malloc(size);
  size_t at = 0;
  if (text) {
    text[0] = 0;
    for (int i = 0; i < errorCount; i++) {
      at += snprintf(text + at, size - at, "%s\t%s\t%ld\t%s\n", errors[i].source, errors[i].area,
                     errors[i].count, errors[i].message);
    }
    if (dropped) snprintf(text + at, size - at, "dropped\t%ld\n", dropped);
  }
  pthread_mutex_unlock(&errorsLock);
  return text;
}

/* SoLoaderHost.nativeErrors: android_simulator_errors' text. */
/* SoLoaderHost.setenv: --fake-services' proxy in the environment libcurl reads. */
JNIEXPORT void JNICALL
Java_ee_schimke_composeai_simulator_SoLoaderHost_setenv(JNIEnv* env, jclass cls, jstring name, jstring value) {
  (void)cls;
  const char* n = (*env)->GetStringUTFChars(env, name, NULL);
  const char* v = (*env)->GetStringUTFChars(env, value, NULL);
  setenv(n, v, 1);
  (*env)->ReleaseStringUTFChars(env, value, v);
  (*env)->ReleaseStringUTFChars(env, name, n);
}

JNIEXPORT jstring JNICALL
Java_ee_schimke_composeai_simulator_SoLoaderHost_nativeErrors(JNIEnv* env, jclass cls) {
  (void)cls;
  char* text = android_simulator_errors();
  if (!text) return NULL;
  jstring result = (*env)->NewStringUTF(env, text);
  free(text);
  return result;
}

/* Starts the native report again: its entries freed, so the cap counts from none. */
__attribute__((visibility("default"))) void android_simulator_errors_clear(void) {
  pthread_mutex_lock(&errorsLock);
  for (int i = 0; i < errorCount; i++) {
    free(errors[i].source);
    free(errors[i].area);
    free(errors[i].message);
  }
  errorCount = 0;
  dropped = 0;
  pthread_mutex_unlock(&errorsLock);
}

/* SoLoaderHost.nativeClearErrors. */
JNIEXPORT void JNICALL
Java_ee_schimke_composeai_simulator_SoLoaderHost_nativeClearErrors(JNIEnv* env, jclass cls) {
  (void)env;
  (void)cls;
  android_simulator_errors_clear();
}
