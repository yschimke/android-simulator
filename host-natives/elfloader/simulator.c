// Android Simulator's own part of libelfloader, beside the unmodified copies in upstream/:
//
// - what stands in for the upstream files this build leaves out (macOS only; the Linux build of
//   upstream never had them): aaudio.c (AAudio, over AudioToolbox) and nativegl.c (native EGL and
//   ANativeWindow, over ANGLE). Each answers that there is no such library here, as upstream does on
//   a Mac without ANGLE, so an import of theirs stays unserved;
// - dev.apksim.ElfLoaderBridge.nativeUnserved, by which Java learns what a library needs that the
//   loader has no implementation of before the library is loaded;
// - simulator_lookup, which adds to the functions upstream has (resolve.c);
// - simulator_dlopen, by which a library that native code opens is checked the same way (dlopen.c);
// - simulator_dlsym, by which Go's runtime finds a thread-local slot that is free (dlopen.c);
// - simulator_elf_find, by which a library whose JNI_OnLoad fails fails to load (onload.c).
#include <dlfcn.h>
#include <fcntl.h>
#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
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

#ifdef __linux__
void *linux_lookup(const char *name);  // linux.c
#endif

static JavaVM *vm;
static jclass bridge;
static jmethodID refusal;  // ElfLoaderBridge.refusal(String path): why not to load it, or null

#ifdef __linux__
FILE *simulator_stderr;  // compat.h says why

__attribute__((constructor)) static void keep_stderr(void) {
#undef stderr
  int fd = fcntl(STDERR_FILENO, F_DUPFD_CLOEXEC, 3);
  simulator_stderr = fd < 0 ? NULL : fdopen(fd, "w");
  if (simulator_stderr) setvbuf(simulator_stderr, NULL, _IONBF, 0);
  else simulator_stderr = stderr;
#define stderr simulator_stderr
}
#endif

// Android's libc has the C++ unwinder's _Unwind_Resume, and a library built without its own (React
// Native's Reanimated) imports it: its functions call it once they have cleaned up after an exception
// that passes through them. Upstream has none. The host's (libgcc) will not do, as it would call the
// APK's libc++_shared with frames of its own kind, and libc++_shared keeps its unwinder to itself. But
// it has what throws an exception again, from where it is called: the frames above it are the same, so
// the exception goes on to the handler it was on its way to. x86_64 only: elsewhere the app ends, with
// the reason in its log.
#if defined(__linux__) && defined(__x86_64__)
int linux_raised(const void *exception);  // linux.c: the host's unwinder raised it, and goes on with it
extern void _Unwind_Resume(void *);
typedef struct { void *thrown; void *rethrow; } Rethrow;  // returned in rax and rdx

// _Unwind_Exception's first field is the exception's class: LLVM's C++, whose last byte tells an
// exception from a reference to one (std::rethrow_exception's).
#define CXX_EXCEPTION 0x434C4E47432B2B00ull  // "CLNGC++\0"

__attribute__((visibility("hidden"), used)) Rethrow simulator_rethrow(uint64_t *exception, void *caller) {
  if (linux_raised(exception)) return (Rethrow){exception, (void *)_Unwind_Resume};
  static __thread void *held;
  static __thread void (*release)(void *);
  Module *from = elf_module_for(caller);
  void *(*begin)(void *) = elf_find_visible(from, "__cxa_begin_catch");
  void (*end)(void) = elf_find_visible(from, "__cxa_end_catch");
  void *(*current)(void) = elf_find_visible(from, "__cxa_current_primary_exception");
  void (*drop)(void *) = elf_find_visible(from, "__cxa_decrement_exception_refcount");
  void *rethrow = elf_find_visible(from, "__cxa_rethrow_primary_exception");
  if ((*exception & ~0xffull) != CXX_EXCEPTION || !begin || !end || !current || !drop || !rethrow) {
    fprintf(stderr, "[simulator] an exception passed through %s, which uses Android's own unwinder "
                    "(_Unwind_Resume), and the ELF loader found no libc++_shared to go on with it\n",
            from ? from->name : "a library");
    abort();
  }
  // Caught here, which undoes the throw's count of uncaught exceptions, and kept past the catch.
  begin(exception);
  void *thrown = current();
  end();
  // The rethrow takes a reference of its own, so this one is over once it has. It does not return,
  // so the next exception on this thread is what lets it go.
  // The new one is kept first: the old one's destructor can come through here too.
  void *old = held;
  void (*let_go)(void *) = release;
  held = thrown;
  release = drop;
  if (old) let_go(old);
  return (Rethrow){thrown, rethrow};
}

// Leaves no frame of its own, as an unwinder that knows only the APK's libraries could not pass one.
void simulator_unwind_resume(void *exception);
__asm__(
    ".text\n"
    ".hidden simulator_unwind_resume\n"
    ".globl simulator_unwind_resume\n"
    ".type simulator_unwind_resume, @function\n"
    "simulator_unwind_resume:\n"
    "  movq (%rsp), %rsi\n"
    "  subq $8, %rsp\n"
    "  call simulator_rethrow\n"
    "  addq $8, %rsp\n"
    "  movq %rax, %rdi\n"
    "  jmp *%rdx\n"
    ".size simulator_unwind_resume, .-simulator_unwind_resume\n");
#else
static void simulator_unwind_resume(void *exception) {
  (void)exception;
  fprintf(stderr, "[simulator] a C++ exception passed through a library that uses Android's own unwinder "
                  "(_Unwind_Resume), which the ELF loader does not have\n");
  abort();
}
#endif

// The platform's graphics, windows, audio and native main loop, on Linux: the libraries of
// host-natives/bionic, which SoLoaderHost has loaded by then (ElfLoaderBridge.platform). Only by
// these names, as the libraries they need export many more; and ahead of upstream's own, as a looper
// of one is not the other's.
static const char *const platform_names[] = {
    "ALooper_", "ASensor", "AChoreographer", "AConfiguration_", "ANativeWindow_", "AHardwareBuffer_",
    "AAudio", "egl", "gl", "slCreateEngine", "slQuery", "SL_IID_",
};
enum { PLATFORM_LIBRARIES = 16 };
static struct { char name[64]; void *handle; } platform[PLATFORM_LIBRARIES];
static _Atomic int platform_libraries;

static void *platform_lookup(const char *name) {
  int count = atomic_load(&platform_libraries);
  if (!count) return NULL;
  for (size_t i = 0; i < sizeof platform_names / sizeof platform_names[0]; i++) {
    size_t length = strlen(platform_names[i]);
    if (strncmp(name, platform_names[i], length)) continue;
    // glClear, and not glob, which is libc's and which dlsym finds in what the library needs.
    if (platform_names[i][0] == 'g' && !(name[length] >= 'A' && name[length] <= 'Z')) continue;
    for (int n = 0; n < count; n++) {
      void *found = dlsym(platform[n].handle, name);
      if (found) return found;
    }
    return NULL;
  }
  return NULL;
}

// Whether [basename] is one of them.
int simulator_platform_library(const char *basename) {
  for (int n = 0; n < atomic_load(&platform_libraries); n++) {
    if (!strcmp(platform[n].name, basename)) return 1;
  }
  return 0;
}

// ElfLoaderBridge.platform's: [path], a library that is already loaded.
JNIEXPORT jboolean JNICALL Java_dev_apksim_ElfLoaderBridge_nativePlatform(JNIEnv *env, jclass cls,
                                                                         jstring path) {
  (void)cls;
  const char *s = (*env)->GetStringUTFChars(env, path, NULL);
  if (!s) return JNI_FALSE;
  void *handle = dlopen(s, RTLD_LAZY | RTLD_LOCAL | RTLD_NOLOAD);
  int n = atomic_load(&platform_libraries);
  if (handle && n < PLATFORM_LIBRARIES) {
    const char *base = strrchr(s, '/');
    snprintf(platform[n].name, sizeof platform[n].name, "%s", base ? base + 1 : s);
    platform[n].handle = handle;
    atomic_store(&platform_libraries, n + 1);
  }
  (*env)->ReleaseStringUTFChars(env, path, s);
  return handle != NULL;
}

// The stand-ins', linux.c's, then upstream's bionic_lookup, and what is only here.
void *simulator_lookup(const char *name) {
  void *found = platform_lookup(name);
#ifdef __linux__
  if (!found) found = linux_lookup(name);
#endif
  if (!found) found = bionic_lookup(name);
  return !found && !strcmp(name, "_Unwind_Resume") ? (void *)simulator_unwind_resume : found;
}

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
    if (!simulator_lookup(s)) (*env)->SetObjectArrayElement(env, found, missing++, name);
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

#if defined(__linux__) && defined(__x86_64__)
// Go keeps each thread's goroutine in a word of the thread's own block, found once per process
// (runtime/cgo's gcc_android.c, inittls). Where libc has android_get_device_api_level, Android 10's
// mark, it takes bionic's TLS_SLOT_APP, %fs:0x10. glibc keeps a pointer to the thread there: a Go
// library's first call from Java took that for its goroutine and crashed. Told that the function is
// missing, Go does as it did before Android 10: it makes a pthread key and looks for the key's value
// in the 128 words from %fs:0. glibc has its first 15 keys there.
enum { GO_KEYS = 4 };
static pthread_key_t go_keys[GO_KEYS];
static _Atomic int go_keys_left;

// Kept until a Go library asks, as other libraries' keys could take all the low ones by then.
__attribute__((constructor)) static void keep_go_keys(void) {
  for (int n = 0; n < GO_KEYS && !pthread_key_create(&go_keys[n], NULL); n++) go_keys_left = n + 1;
}

static int is_go(const void *caller) {
  Module *m = elf_module_for(caller);
  return m && elf_find(m, "x_cgo_inittls");
}
#endif

// A function of Android's libraries that code at [caller] asks dlsym for.
void *simulator_dlsym(const char *name, const void *caller) {
#if defined(__linux__) && defined(__x86_64__)
  if (!strcmp(name, "android_get_device_api_level") && is_go(caller)) {
    // Go makes its key next, and pthread_key_create gives the lowest that is free.
    int n = atomic_fetch_sub(&go_keys_left, 1);
    if (n > 0) pthread_key_delete(go_keys[n - 1]);
    return NULL;
  }
#endif
  return simulator_lookup(name);
}
