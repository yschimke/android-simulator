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
 * The first load also wraps the JVM's JNI GetFieldID, through JVM TI's JNI function table: an
 * Android library's own JNI code asks for fields of ART's core classes by their Android names,
 * and HotSpot aborts the process on a field it lacks. java.io.FileDescriptor's int is
 * `descriptor` on Android and `fd` on OpenJDK (Material Files' libsyscall.so reads it).
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <jni.h>
#include <stddef.h>
#include <string.h>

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

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_SoLoaderHost_deepBind(JNIEnv* env, jclass cls, jstring path) {
  (void)cls;
  wrapGetFieldID(env);
  const char* p = (*env)->GetStringUTFChars(env, path, NULL);
  void* handle = dlopen(p, RTLD_LAZY | RTLD_LOCAL | RTLD_DEEPBIND);
  (*env)->ReleaseStringUTFChars(env, path, p);
  return handle ? NULL : (*env)->NewStringUTF(env, dlerror());
}
