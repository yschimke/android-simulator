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
#include <string>
#include <sys/mman.h>
#include <unistd.h>
#include <vector>

#include "../../bionic/report.h"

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
  int n = dprintf(log_fd, "%c/%s: %s\n", level, tag ? tag : "", text ? text : "");
  // The app's own errors, for the run's error report (an error or fatal log, as logcat's *:E).
  if (prio >= ANDROID_LOG_ERROR) report_error("app", tag ? tag : "", "%s", text ? text : "");
  return n;
}
// One log here, whichever buffer (main, system, crash) it names.
int __android_log_buf_write(int bufID, int prio, const char* tag, const char* text) {
  (void)bufID;
  return __android_log_write(prio, tag, text);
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
extern "C" off64_t AAsset_seek64(AAsset* asset, off64_t offset, int whence) {
  off64_t base = whence == SEEK_SET   ? 0
                 : whence == SEEK_CUR ? static_cast<off64_t>(asset->position)
                 : whence == SEEK_END ? static_cast<off64_t>(asset->bytes.size())
                                      : -1;
  if (base < 0 || base + offset < 0 || base + offset > static_cast<off64_t>(asset->bytes.size())) {
    return -1;
  }
  asset->position = static_cast<size_t>(base + offset);
  return static_cast<off64_t>(asset->position);
}
extern "C" off_t AAsset_seek(AAsset* asset, off_t offset, int whence) {
  return static_cast<off_t>(AAsset_seek64(asset, offset, whence));
}
extern "C" off64_t AAsset_getRemainingLength64(AAsset* asset) {
  return asset->bytes.size() - asset->position;
}
extern "C" off_t AAsset_getRemainingLength(AAsset* asset) {
  return static_cast<off_t>(AAsset_getRemainingLength64(asset));
}
// The asset is in memory here, not in the APK as stored: true for every asset.
extern "C" int AAsset_isAllocated(AAsset*) { return 1; }
// A file descriptor over the asset's bytes (an anonymous file), from offset 0, as a device gives
// one into the APK for an asset stored uncompressed (an engine's media, a game's audio banks).
extern "C" int AAsset_openFileDescriptor64(AAsset* asset, off64_t* start, off64_t* length) {
#ifdef __linux__
  int fd = memfd_create("asset", MFD_CLOEXEC);
#else
  char path[] = "/tmp/asset-XXXXXX";
  int fd = mkstemp(path);
  if (fd >= 0) unlink(path);
#endif
  if (fd < 0) return -1;
  size_t written = 0;
  while (written < asset->bytes.size()) {
    ssize_t n = write(fd, asset->bytes.data() + written, asset->bytes.size() - written);
    if (n <= 0) {
      close(fd);
      return -1;
    }
    written += static_cast<size_t>(n);
  }
  if (start) *start = 0;
  if (length) *length = static_cast<off64_t>(asset->bytes.size());
  return fd;
}
extern "C" int AAsset_openFileDescriptor(AAsset* asset, off_t* start, off_t* length) {
  off64_t start64 = 0, length64 = 0;
  int fd = AAsset_openFileDescriptor64(asset, &start64, &length64);
  if (start) *start = static_cast<off_t>(start64);
  if (length) *length = static_cast<off_t>(length64);
  return fd;
}

// A directory of assets: the names Java's AssetManager.list gives for it.
struct AAssetDir {
  std::vector<std::string> names;
  size_t next = 0;
};
extern "C" AAssetDir* AAssetManager_openDir(AAssetManager* mgr, const char* dirName) {
  JNIEnv* env = envOf(mgr->vm);
  auto* dir = new AAssetDir();
  jclass managerClass = env->GetObjectClass(mgr->manager);
  jmethodID list =
      env->GetMethodID(managerClass, "list", "(Ljava/lang/String;)[Ljava/lang/String;");
  jstring name = env->NewStringUTF(dirName ? dirName : "");
  auto names = static_cast<jobjectArray>(env->CallObjectMethod(mgr->manager, list, name));
  env->DeleteLocalRef(name);
  if (env->ExceptionCheck() || names == nullptr) {
    env->ExceptionClear();
    return dir;
  }
  for (jsize i = 0, n = env->GetArrayLength(names); i < n; i++) {
    auto entry = static_cast<jstring>(env->GetObjectArrayElement(names, i));
    const char* chars = env->GetStringUTFChars(entry, nullptr);
    dir->names.emplace_back(chars);
    env->ReleaseStringUTFChars(entry, chars);
    env->DeleteLocalRef(entry);
  }
  env->DeleteLocalRef(names);
  return dir;
}
extern "C" const char* AAssetDir_getNextFileName(AAssetDir* dir) {
  return dir->next < dir->names.size() ? dir->names[dir->next++].c_str() : nullptr;
}
extern "C" void AAssetDir_rewind(AAssetDir* dir) { dir->next = 0; }
extern "C" void AAssetDir_close(AAssetDir* dir) { delete dir; }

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

#ifndef ANDROID_SIMULATOR_NATIVE_WINDOW
// ANativeWindow: no Surface is backed by a native window on the host, so none is ever returned,
// and a library that only links these (CameraX's image utilities) still loads. The bionic route's
// libandroid.so has real ones instead (host-natives/bionic/nativewindow.c).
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
#endif

// ATrace: tracing is never enabled here.
extern "C" bool ATrace_isEnabled() { return false; }
extern "C" void ATrace_beginSection(const char*) {}
extern "C" void ATrace_endSection() {}
extern "C" void ATrace_beginAsyncSection(const char*, int32_t) {}
extern "C" void ATrace_endAsyncSection(const char*, int32_t) {}
extern "C" void ATrace_setCounter(const char*, int64_t) {}
