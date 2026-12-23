// libelfborrows.so: what React Native apps' libraries need of Android's that apksim's loader lacks,
// for ElfLibrariesTest. It must load, and its Go runtime must get a thread-local slot that is free.
#include <dlfcn.h>
#include <jni.h>
#include <pthread.h>
#include <stdint.h>

// Imported, never called: libNitroModules' and Reanimated's.
struct AHardwareBuffer;
void AHardwareBuffer_release(struct AHardwareBuffer *buffer);
void _Unwind_Resume(void *exception);
void *borrowed[] = {(void *)AHardwareBuffer_release, (void *)_Unwind_Resume};

// Go's runtime/cgo has a function of this name, by which the simulator knows a Go library.
void x_cgo_inittls(void) {}

// Whether Go may use the slot it finds: gcc_android.c's inittls, with the reason it is wrong if not.
JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_goSlot(JNIEnv *env,
                                                                                jclass cls) {
#ifdef __x86_64__
  void *libc = dlopen("libc.so", RTLD_LAZY);
  if (dlsym(libc, "android_get_device_api_level"))
    return (*env)->NewStringUTF(env, "it would take bionic's TLS_SLOT_APP");
  pthread_key_t key;
  if (pthread_key_create(&key, NULL)) return (*env)->NewStringUTF(env, "no key");
  void *magic = (void *)0x23581321345589;
  pthread_setspecific(key, magic);
  int found = -1;
  for (int i = 0; i < 128 && found < 0; i++) {
    void *word;
    __asm__("movq %%fs:(%1), %0" : "=r"(word) : "r"((intptr_t)i * 8));
    if (word == magic) found = i;
  }
  pthread_setspecific(key, NULL);
  if (found < 0) return (*env)->NewStringUTF(env, "its key is not in the first 128 words");
#endif
  return NULL;
}
