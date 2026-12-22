// Android Simulator's own part of libelfloader, beside the unmodified copies in upstream/:
//
// - what stands in for the upstream files this build leaves out (macOS only; the Linux build of
//   upstream never had them): aaudio.c (AAudio, over AudioToolbox) and nativegl.c (native EGL and
//   ANativeWindow, over ANGLE). Each answers that there is no such library here, as upstream does on
//   a Mac without ANGLE, so an import of theirs stays unserved;
// - dev.apksim.ElfLoaderBridge.nativeUnserved, by which Java learns what a library needs that the
//   loader has no implementation of before the library is loaded;
// - simulator_dlopen, by which a library that native code opens is checked the same way (dlopen.c);
// - simulator_elf_find, by which a library whose JNI_OnLoad fails fails to load (onload.c).
#include <jni.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

#include "upstream/elfloader.h"

#ifdef __APPLE__
void *aaudio_lookup(const char *name) { (void)name; return NULL; }
int aaudio_enabled(void) { return 0; }
void aaudio_set_enabled(int on) { (void)on; }

#ifdef __aarch64__
void nativegl_init(void *env) { (void)env; }
void *nativegl_lookup(const char *name) { (void)name; return NULL; }
int nativegl_available(void) { return 0; }
int nativegl_binds(const char *name) { (void)name; return 0; }
int nativegl_load(void) { return 0; }
const char *nativegl_problem(void) { return "this build of the loader has no native EGL"; }
int nativegl_current(void) { return 0; }
void *nativegl_surfaces_end(void) { return NULL; }
void nativegl_surfaces_free(void *all) { (void)all; }
#endif
#endif

static JavaVM *vm;
static jclass bridge;
static jmethodID refusal;  // ElfLoaderBridge.refusal(String path): why not to load it, or null

// Those of [names] that the shim has nothing for: elfloader.c's resolve() asks the same function,
// after the libraries it has loaded, and gives what is left a stub.
JNIEXPORT jobjectArray JNICALL Java_dev_apksim_ElfLoaderBridge_nativeUnserved(
    JNIEnv *env, jclass cls, jobjectArray names) {
  if (!bridge) {
    refusal = (*env)->GetStaticMethodID(env, cls, "refusal", "(Ljava/lang/String;)Ljava/lang/String;");
    if (!refusal) return NULL;
    (*env)->GetJavaVM(env, &vm);
    bridge = (*env)->NewGlobalRef(env, cls);
  }
  jsize count = (*env)->GetArrayLength(env, names), missing = 0;
  jclass string = (*env)->FindClass(env, "java/lang/String");
  jobjectArray found = (*env)->NewObjectArray(env, count, string, NULL);
  if (!found) return NULL;
  for (jsize i = 0; i < count; i++) {
    jstring name = (*env)->GetObjectArrayElement(env, names, i);
    const char *s = (*env)->GetStringUTFChars(env, name, NULL);
    if (!s) return NULL;
    if (!bionic_lookup(s)) (*env)->SetObjectArrayElement(env, found, missing++, name);
    (*env)->ReleaseStringUTFChars(env, name, s);
    (*env)->DeleteLocalRef(env, name);
  }
  return found;
}

// The JNI_OnLoad that checked_onload is to run: nativeLoad looks it up right before calling it.
static __thread jint (*library_onload)(JavaVM *, void *);

// Whether the last JNI_OnLoad to finish on this thread failed (nativeOnloadFailed).
static __thread int onload_failed;

// A library's JNI_OnLoad, whose answer ART checks and upstream's nativeLoad drops: one that is no
// version Android has, JNI_ERR above all, fails the load. nativeLoad's caller gets the exception.
static jint checked_onload(JavaVM *jvm, void *reserved) {
  jint version = library_onload(jvm, reserved);
  onload_failed = version != JNI_VERSION_1_2 && version != JNI_VERSION_1_4 && version != JNI_VERSION_1_6;
  if (!onload_failed) return version;
  JNIEnv *env = NULL;
  if ((*jvm)->GetEnv(jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || (*env)->ExceptionCheck(env)) return version;
  char why[96];
  if (version == JNI_ERR) snprintf(why, sizeof why, "JNI_ERR returned from JNI_OnLoad");
  else snprintf(why, sizeof why, "Bad JNI version returned from JNI_OnLoad: %d", (int)version);
  jclass error = (*env)->FindClass(env, "java/lang/UnsatisfiedLinkError");
  if (error) (*env)->ThrowNew(env, error, why);
  return version;
}

// Whether the load that just threw on this thread did so for its JNI_OnLoad's answer, whatever the
// exception: one that JNI_OnLoad left pending is the one thrown. Answers once.
JNIEXPORT jboolean JNICALL Java_dev_apksim_ElfLoaderBridge_nativeOnloadFailed(JNIEnv *env, jclass cls) {
  (void)env, (void)cls;
  int failed = onload_failed;
  onload_failed = 0;
  return failed ? JNI_TRUE : JNI_FALSE;
}

void *simulator_elf_find(Module *m, const char *name) {
  void *found = elf_find(m, name);
  if (!found || strcmp(name, "JNI_OnLoad")) return found;
  library_onload = found;
  return checked_onload;
}

// elf_load for native code's dlopen, on whatever thread that is.
Module *simulator_dlopen(const char *path, char *err, size_t errlen) {
  const char *base = strrchr(path, '/');
  JNIEnv *env = NULL;
  if (!bridge || elf_loaded(base ? base + 1 : path) || access(path, R_OK)) return elf_load(path, err, errlen);
  int attached = (*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_EDETACHED;
  if (attached && (*vm)->AttachCurrentThreadAsDaemon(vm, (void **)&env, NULL) != JNI_OK) return elf_load(path, err, errlen);
  // The caller may have an exception of its own pending, under which no call into Java is allowed.
  jthrowable pending = (*env)->ExceptionOccurred(env);
  (*env)->ExceptionClear(env);
  int refused = 0;
  jvalue arg = {.l = (*env)->NewStringUTF(env, path)};
  jstring why = arg.l ? (*env)->CallStaticObjectMethodA(env, bridge, refusal, &arg) : NULL;
  if ((*env)->ExceptionCheck(env)) {
    (*env)->ExceptionDescribe(env);
    (*env)->ExceptionClear(env);
  } else if (why) {
    const char *s = (*env)->GetStringUTFChars(env, why, NULL);
    if (s) {
      strlcpy(err, s, errlen);
      (*env)->ReleaseStringUTFChars(env, why, s);
    }
    refused = 1;
  }
  (*env)->DeleteLocalRef(env, why);
  (*env)->DeleteLocalRef(env, arg.l);
  if (pending) {
    (*env)->Throw(env, pending);
    (*env)->DeleteLocalRef(env, pending);
  }
  if (attached) (*vm)->DetachCurrentThread(vm);
  return refused ? NULL : elf_load(path, err, errlen);
}
