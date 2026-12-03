// Host libjnigraphics: a locked Bitmap's pixels live in a buffer copied from and back to the Java
// Bitmap (copyPixelsToBuffer / copyPixelsFromBuffer), keyed by the Bitmap's identity.
#include <android/bitmap.h>
#include <cstdlib>
#include <mutex>
#include <vector>

namespace {
struct Locked { jobject bitmap; void* pixels; jlong size; };
std::mutex lock;
std::vector<Locked> locked;

jlong byteCount(JNIEnv* env, jobject bitmap) {
  jclass c = env->GetObjectClass(bitmap);
  return env->CallIntMethod(bitmap, env->GetMethodID(c, "getByteCount", "()I"));
}
}

extern "C" int AndroidBitmap_getInfo(JNIEnv* env, jobject bitmap, AndroidBitmapInfo* info) {
  if (!bitmap || !info) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  jclass c = env->GetObjectClass(bitmap);
  info->width = env->CallIntMethod(bitmap, env->GetMethodID(c, "getWidth", "()I"));
  info->height = env->CallIntMethod(bitmap, env->GetMethodID(c, "getHeight", "()I"));
  info->stride = env->CallIntMethod(bitmap, env->GetMethodID(c, "getRowBytes", "()I"));
  info->format = info->height ? (info->stride / (info->width ? info->width : 1) == 4
                                     ? ANDROID_BITMAP_FORMAT_RGBA_8888
                                     : ANDROID_BITMAP_FORMAT_RGB_565)
                              : ANDROID_BITMAP_FORMAT_NONE;
  info->flags = 0;
  return env->ExceptionCheck() ? ANDROID_BITMAP_RESULT_JNI_EXCEPTION : ANDROID_BITMAP_RESULT_SUCCESS;
}

extern "C" int AndroidBitmap_lockPixels(JNIEnv* env, jobject bitmap, void** addrPtr) {
  if (!bitmap) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  jlong size = byteCount(env, bitmap);
  void* pixels = std::malloc(size > 0 ? size : 1);
  if (!pixels) return ANDROID_BITMAP_RESULT_ALLOCATION_FAILED;
  jobject buffer = env->NewDirectByteBuffer(pixels, size);
  jclass c = env->GetObjectClass(bitmap);
  env->CallVoidMethod(bitmap, env->GetMethodID(c, "copyPixelsToBuffer", "(Ljava/nio/Buffer;)V"), buffer);
  env->DeleteLocalRef(buffer);
  if (env->ExceptionCheck()) { std::free(pixels); return ANDROID_BITMAP_RESULT_JNI_EXCEPTION; }
  std::lock_guard<std::mutex> guard(lock);
  locked.push_back({env->NewGlobalRef(bitmap), pixels, size});
  if (addrPtr) *addrPtr = pixels;
  return ANDROID_BITMAP_RESULT_SUCCESS;
}

extern "C" int AndroidBitmap_unlockPixels(JNIEnv* env, jobject bitmap) {
  Locked entry{};
  {
    std::lock_guard<std::mutex> guard(lock);
    for (auto it = locked.begin(); it != locked.end(); ++it) {
      if (env->IsSameObject(it->bitmap, bitmap)) { entry = *it; locked.erase(it); break; }
    }
  }
  if (!entry.pixels) return ANDROID_BITMAP_RESULT_BAD_PARAMETER;
  jobject buffer = env->NewDirectByteBuffer(entry.pixels, entry.size);
  jclass c = env->GetObjectClass(bitmap);
  env->CallVoidMethod(bitmap, env->GetMethodID(c, "copyPixelsFromBuffer", "(Ljava/nio/Buffer;)V"), buffer);
  env->DeleteLocalRef(buffer);
  env->DeleteGlobalRef(entry.bitmap);
  std::free(entry.pixels);
  return env->ExceptionCheck() ? ANDROID_BITMAP_RESULT_JNI_EXCEPTION : ANDROID_BITMAP_RESULT_SUCCESS;
}
