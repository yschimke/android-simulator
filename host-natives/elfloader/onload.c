// upstream's JNI bridge, as it is, but for where it finds a library's JNI_OnLoad: simulator.c's
// simulator_elf_find, which has a failed one fail the load, as on Android. And
// what nativeLoad readies before its first load, for native code that opens a library before any Java
// does (Flutter's Dart).
#define elf_find simulator_elf_find
#ifdef __APPLE__
#include "upstream/jnibridge.c"
#else
#include "upstream/linux/jnibridge_linux.c"
#endif

JNIEXPORT void JNICALL Java_dev_apksim_ElfLoaderBridge_nativeReady(JNIEnv *env, jclass cls, jstring libraries) {
  (void)cls;
  jnigraphics_init(env);
  assets_init(env);
  alooper_init(env);
  atrace_init(env);
  const char *dir = (*env)->GetStringUTFChars(env, libraries, NULL);
  if (!dir) return;
  strlcpy(search, dir, sizeof search);
  elf_set_search_dir(dir);
  (*env)->ReleaseStringUTFChars(env, libraries, dir);
}
