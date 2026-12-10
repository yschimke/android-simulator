// The loader, as Unity's libmain.so is to its player: Java loads this library by name, then hands it
// the app's nativeLibraryDir, and it opens the engine there by its full path and runs the engine's
// JNI_OnLoad itself, which registers the engine's JNI methods.
#include <android/log.h>
#include <dlfcn.h>
#include <jni.h>
#include <stdio.h>

#define TAG "NativeGlSample"

static JavaVM* vm;

JNIEXPORT jint JNI_OnLoad(JavaVM* loaded, void* reserved) {
  (void)reserved;
  vm = loaded;
  return JNI_VERSION_1_6;
}

JNIEXPORT jboolean JNICALL Java_ee_schimke_composeai_samples_nativegl_NativeLoader_load(
    JNIEnv* env, jclass cls, jstring dir) {
  (void)cls;
  const char* path = (*env)->GetStringUTFChars(env, dir, NULL);
  char engine[4096];
  snprintf(engine, sizeof engine, "%s/libnativegl.so", path);
  (*env)->ReleaseStringUTFChars(env, dir, path);
  void* handle = dlopen(engine, RTLD_NOW);
  if (handle == NULL) {
    __android_log_print(ANDROID_LOG_ERROR, TAG, "FAIL load %s: %s", engine, dlerror());
    return JNI_FALSE;
  }
  jint (*onLoad)(JavaVM*, void*) = (jint(*)(JavaVM*, void*))dlsym(handle, "JNI_OnLoad");
  if (onLoad == NULL || onLoad(vm, NULL) < JNI_VERSION_1_6) {
    __android_log_print(ANDROID_LOG_ERROR, TAG, "FAIL the engine's JNI_OnLoad");
    return JNI_FALSE;
  }
  __android_log_print(ANDROID_LOG_INFO, TAG, "loaded %s", engine);
  return JNI_TRUE;
}
