// Host implementations of the NDK APIs React Native's C++ calls: liblog and the asset manager.
#include <android/hardware_buffer_jni.h>
#include <android/trace.h>
#include <cerrno>
#include <android/asset_manager_jni.h>
#include <android/log.h>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <fcntl.h>
#include <unistd.h>
#include <vector>

extern "C" {
static const char kLevels[] = "??VDIWEFS";

// The log goes to a copy of stderr taken when this library loads, before an app's own libraries run:
// gomobile's runtime (libgojni.so) points file descriptors 1 and 2 at pipes and forwards what it
// reads there to __android_log_write, so a log written to fd 2 would come back to the reader that
// is writing it, and once the pipe filled every write to stderr in the process would block.
static int log_fd = 2;
__attribute__((constructor)) static void keep_stderr() {
  int fd = fcntl(2, F_DUPFD_CLOEXEC, 3);
  if (fd >= 0) log_fd = fd;
}

int __android_log_write(int prio, const char* tag, const char* text) {
  char level = prio >= 0 && prio <= 8 ? kLevels[prio] : '?';
  std::fflush(stderr);
  return dprintf(log_fd, "%c/%s: %s\n", level, tag ? tag : "", text ? text : "");
}
int __android_log_vprint(int prio, const char* tag, const char* fmt, va_list ap) {
  char buffer[4096];
  std::vsnprintf(buffer, sizeof buffer, fmt, ap);
  return __android_log_write(prio, tag, buffer);
}
int __android_log_print(int prio, const char* tag, const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  int n = __android_log_vprint(prio, tag, fmt, ap);
  va_end(ap);
  return n;
}
void __android_log_assert(const char* cond, const char* tag, const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  if (fmt) __android_log_vprint(ANDROID_LOG_FATAL, tag, fmt, ap);
  else __android_log_print(ANDROID_LOG_FATAL, tag, "assertion failed: %s", cond ? cond : "");
  va_end(ap);
  std::abort();
}
}

// An AAssetManager is the Java AssetManager (a global ref) and the VM to call it on.
struct AAssetManager {
  JavaVM* vm;
  jobject manager;
};
struct AAsset {
  std::vector<char> bytes;
  size_t position = 0;
};

static JNIEnv* envOf(JavaVM* vm) {
  JNIEnv* env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) {
    vm->AttachCurrentThread(&env, nullptr);
  }
  return env;
}

extern "C" AAssetManager* AAssetManager_fromJava(JNIEnv* env, jobject assetManager) {
  auto* mgr = new AAssetManager();
  env->GetJavaVM(&mgr->vm);
  mgr->manager = env->NewGlobalRef(assetManager);
  return mgr;
}

extern "C" AAsset* AAssetManager_open(AAssetManager* mgr, const char* filename, int) {
  JNIEnv* env = envOf(mgr->vm);
  jclass managerClass = env->GetObjectClass(mgr->manager);
  jmethodID open = env->GetMethodID(managerClass, "open", "(Ljava/lang/String;)Ljava/io/InputStream;");
  jstring name = env->NewStringUTF(filename);
  jobject stream = env->CallObjectMethod(mgr->manager, open, name);
  env->DeleteLocalRef(name);
  if (env->ExceptionCheck() || stream == nullptr) {
    env->ExceptionClear();
    return nullptr;
  }
  jclass streamClass = env->GetObjectClass(stream);
  jmethodID readAll = env->GetMethodID(streamClass, "readAllBytes", "()[B");
  jmethodID close = env->GetMethodID(streamClass, "close", "()V");
  auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(stream, readAll));
  env->CallVoidMethod(stream, close);
  if (env->ExceptionCheck() || bytes == nullptr) {
    env->ExceptionClear();
    return nullptr;
  }
  auto* asset = new AAsset();
  jsize length = env->GetArrayLength(bytes);
  asset->bytes.resize(length);
  env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte*>(asset->bytes.data()));
  env->DeleteLocalRef(bytes);
  env->DeleteLocalRef(stream);
  return asset;
}

extern "C" const void* AAsset_getBuffer(AAsset* asset) { return asset->bytes.data(); }
extern "C" off_t AAsset_getLength(AAsset* asset) { return asset->bytes.size(); }
extern "C" off64_t AAsset_getLength64(AAsset* asset) { return asset->bytes.size(); }
extern "C" int AAsset_read(AAsset* asset, void* buf, size_t count) {
  size_t n = std::min(count, asset->bytes.size() - asset->position);
  std::memcpy(buf, asset->bytes.data() + asset->position, n);
  asset->position += n;
  return static_cast<int>(n);
}
extern "C" void AAsset_close(AAsset* asset) { delete asset; }

// AHardwareBuffer: no graphics memory on the host, so none is ever allocated or converted.
extern "C" int AHardwareBuffer_allocate(const AHardwareBuffer_Desc*, AHardwareBuffer** out) {
  *out = nullptr;
  return -ENOSYS;
}
extern "C" void AHardwareBuffer_acquire(AHardwareBuffer*) {}
extern "C" void AHardwareBuffer_release(AHardwareBuffer*) {}
extern "C" void AHardwareBuffer_describe(const AHardwareBuffer*, AHardwareBuffer_Desc* desc) {
  *desc = {};
}
extern "C" int AHardwareBuffer_lock(AHardwareBuffer*, uint64_t, int32_t, const ARect*, void** out) {
  *out = nullptr;
  return -ENOSYS;
}
extern "C" int AHardwareBuffer_unlock(AHardwareBuffer*, int32_t*) { return -ENOSYS; }
extern "C" AHardwareBuffer* AHardwareBuffer_fromHardwareBuffer(JNIEnv*, jobject) { return nullptr; }
extern "C" jobject AHardwareBuffer_toHardwareBuffer(JNIEnv*, AHardwareBuffer*) { return nullptr; }

// ANativeWindow: no Surface is backed by a native window on the host, so none is ever returned,
// and a library that only links these (CameraX's image utilities) still loads.
struct ANativeWindow;
struct ANativeWindow_Buffer;
extern "C" ANativeWindow* ANativeWindow_fromSurface(JNIEnv*, jobject) { return nullptr; }
extern "C" void ANativeWindow_acquire(ANativeWindow*) {}
extern "C" void ANativeWindow_release(ANativeWindow*) {}
extern "C" int32_t ANativeWindow_getWidth(ANativeWindow*) { return -EINVAL; }
extern "C" int32_t ANativeWindow_getHeight(ANativeWindow*) { return -EINVAL; }
extern "C" int32_t ANativeWindow_getFormat(ANativeWindow*) { return -EINVAL; }
extern "C" int32_t ANativeWindow_setBuffersGeometry(ANativeWindow*, int32_t, int32_t, int32_t) {
  return -EINVAL;
}
extern "C" int32_t ANativeWindow_lock(ANativeWindow*, ANativeWindow_Buffer*, ARect*) { return -EINVAL; }
extern "C" int32_t ANativeWindow_unlockAndPost(ANativeWindow*) { return -EINVAL; }

// ATrace: tracing is never enabled here.
extern "C" bool ATrace_isEnabled() { return false; }
extern "C" void ATrace_beginSection(const char*) {}
extern "C" void ATrace_endSection() {}
extern "C" void ATrace_beginAsyncSection(const char*, int32_t) {}
extern "C" void ATrace_endAsyncSection(const char*, int32_t) {}
extern "C" void ATrace_setCounter(const char*, int64_t) {}
