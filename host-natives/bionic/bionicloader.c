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
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <jni.h>
#include <stddef.h>

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_SoLoaderHost_deepBind(JNIEnv* env, jclass cls, jstring path) {
  (void)cls;
  const char* p = (*env)->GetStringUTFChars(env, path, NULL);
  void* handle = dlopen(p, RTLD_LAZY | RTLD_LOCAL | RTLD_DEEPBIND);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return handle ? NULL : (*env)->NewStringUTF(env, dlerror());
}
