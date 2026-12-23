// The host libflutter.so: FlutterJNI's native methods over Flutter's desktop embedder engine.
//
// A Flutter APK's Java half (io.flutter.embedding.*) talks to its engine only through FlutterJNI's
// native methods. This library registers them, as the Android engine's JNI_OnLoad does, and
// implements them on the embedder API of libflutter_engine.so, the engine Flutter publishes for
// Linux (linux-x64-embedder.zip) at the APK's exact engine revision:
//
//   - platform messages both ways, so MethodChannels, plugins, text input, lifecycle, keys and
//     every other channel the embedding uses work unchanged;
//   - touch, as Android's pointer packets mapped to FlutterPointerEvents;
//   - viewport metrics;
//   - frames, drawn by the engine's software renderer and posted to the FlutterSurfaceView's
//     surface through the simulator (ee.schimke.composeai.simulator.FlutterHost);
//   - the platform task runner, on the app's main thread, as on Android.
//
// See docs/design/SIMULATOR_FLUTTER.md.

#include <dlfcn.h>
#include <jni.h>
#include <link.h>
#include <pthread.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <unistd.h>

#include <atomic>
#include <functional>
#include <map>
#include <mutex>
#include <set>
#include <string>
#include <vector>

#include "flutter_embedder.h"

namespace {

JavaVM* g_vm = nullptr;
// The embedder engine's entry points: libflutter_engine.so is loaded by path, not linked, so this
// library builds from the embedder header alone and serves every engine revision (the embedder
// API is ABI-stable, its structs versioned by struct_size).
FlutterEngineProcTable g_engine{};
jclass g_jni_class = nullptr;   // io.flutter.embedding.engine.FlutterJNI
jclass g_host_class = nullptr;  // ee.schimke.composeai.simulator.FlutterHost
jmethodID g_handle_platform_message = nullptr;
jmethodID g_handle_platform_message_response = nullptr;
jmethodID g_host_post = nullptr;
jmethodID g_host_extract_assets = nullptr;
jmethodID g_host_present = nullptr;
jmethodID g_host_first_frame = nullptr;
jclass g_log_class = nullptr;
jmethodID g_log_println = nullptr;
pthread_t g_main_thread;

// What nativeInit was given.
std::vector<std::string> g_engine_args;
std::string g_assets_dir;
std::string g_icu_path;

void Log(int priority, const char* format, ...) {
  char message[2048];
  va_list args;
  va_start(args, format);
  vsnprintf(message, sizeof message, format, args);
  va_end(args);
  static const char kLetters[] = "??VDIWEF";
  fprintf(stderr, "%c/flutter-host: %s\n", kLetters[priority & 7], message);
}

JNIEnv* Env() {
  JNIEnv* env = nullptr;
  if (g_vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
  // Engine threads (raster, UI, IO) call back into Java; attach them once, as daemons so the
  // JVM's exit does not wait for them.
  JavaVMAttachArgs attach{JNI_VERSION_1_6, const_cast<char*>("flutter-engine"), nullptr};
  g_vm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&env), &attach);
  return env;
}

bool CheckException(JNIEnv* env, const char* where) {
  if (!env->ExceptionCheck()) return false;
  Log(6, "Java exception in %s", where);
  env->ExceptionDescribe();
  env->ExceptionClear();
  return true;
}

// JNI's *UTF* string calls use modified UTF-8, which writes a character outside the BMP (an emoji)
// as two 3-byte surrogates; the engine speaks standard UTF-8. These two convert through UTF-16.
// Malformed input becomes U+FFFD.
std::string JavaString(JNIEnv* env, jstring value) {
  if (value == nullptr) return std::string();
  jsize length = env->GetStringLength(value);
  const jchar* chars = env->GetStringChars(value, nullptr);
  std::string result;
  result.reserve(static_cast<size_t>(length));
  for (jsize i = 0; i < length; i++) {
    uint32_t c = chars[i];
    if (c >= 0xD800 && c <= 0xDBFF && i + 1 < length && chars[i + 1] >= 0xDC00 &&
        chars[i + 1] <= 0xDFFF) {
      c = 0x10000 + ((c - 0xD800) << 10) + (chars[++i] - 0xDC00);
    } else if (c >= 0xD800 && c <= 0xDFFF) {
      c = 0xFFFD;
    }
    if (c < 0x80) {
      result += static_cast<char>(c);
    } else if (c < 0x800) {
      result += static_cast<char>(0xC0 | (c >> 6));
      result += static_cast<char>(0x80 | (c & 0x3F));
    } else if (c < 0x10000) {
      result += static_cast<char>(0xE0 | (c >> 12));
      result += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
      result += static_cast<char>(0x80 | (c & 0x3F));
    } else {
      result += static_cast<char>(0xF0 | (c >> 18));
      result += static_cast<char>(0x80 | ((c >> 12) & 0x3F));
      result += static_cast<char>(0x80 | ((c >> 6) & 0x3F));
      result += static_cast<char>(0x80 | (c & 0x3F));
    }
  }
  env->ReleaseStringChars(value, chars);
  return result;
}

jstring NewJavaString(JNIEnv* env, const char* utf8) {
  if (utf8 == nullptr) return nullptr;
  const unsigned char* p = reinterpret_cast<const unsigned char*>(utf8);
  std::vector<jchar> out;
  while (*p != 0) {
    uint32_t c = *p;
    int extra = c < 0x80             ? 0
                : (c >> 5) == 0x6    ? 1
                : (c >> 4) == 0xE    ? 2
                : (c >> 3) == 0x1E   ? 3
                                     : -1;
    uint32_t min = extra == 1 ? 0x80 : extra == 2 ? 0x800 : 0x10000;
    p++;
    if (extra < 0) {
      out.push_back(0xFFFD);
      continue;
    }
    if (extra > 0) {
      c &= 0x3F >> extra;
      int i = 0;
      for (; i < extra && (*p & 0xC0) == 0x80; i++, p++) c = (c << 6) | (*p & 0x3F);
      if (i < extra || c < min || c > 0x10FFFF || (c >= 0xD800 && c <= 0xDFFF)) {
        out.push_back(0xFFFD);
        continue;
      }
    }
    if (c >= 0x10000) {
      c -= 0x10000;
      out.push_back(static_cast<jchar>(0xD800 + (c >> 10)));
      out.push_back(static_cast<jchar>(0xDC00 + (c & 0x3FF)));
    } else {
      out.push_back(static_cast<jchar>(c));
    }
  }
  return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

// One FlutterJNI's engine: what nativeAttach returns as the shell holder.
struct Shell {
  jobject jni = nullptr;  // global
  FlutterEngine engine = nullptr;
  bool running = false;
  long engine_id = 0;

  std::mutex lock;
  // The surface, its size, and the safe area (Android's padding) the frame is drawn inside.
  jobject surface = nullptr;  // global
  int surface_width = 0;
  int surface_height = 0;
  FlutterWindowMetricsEvent metrics{};
  bool has_metrics = false;
  // The display the view is on: the whole surface, system bars included.
  FlutterEngineDisplay display{};
  int pad_left = 0, pad_top = 0, pad_right = 0, pad_bottom = 0;
  std::vector<uint8_t> frame;
  bool first_frame_sent = false;

  // What Java asked for before the engine ran: replayed once it does.
  std::vector<std::function<void()>> pending;

  // Platform messages from Dart awaiting Java's reply, by reply ID.
  int next_response_id = 1;
  std::map<int, const FlutterPlatformMessageResponseHandle*> responses;
};

Shell* ShellOf(jlong holder) { return reinterpret_cast<Shell*>(holder); }

// When FLUTTER_HOST_EDGE_TO_EDGE is unset, the frame is laid out inside the system bars and its
// edges are stretched under them: the embedder API has no view padding (MediaQuery.padding), so
// a safe area that Flutter cannot see is made one it does not need.
bool InsetSafeArea() {
  const char* value = getenv("FLUTTER_HOST_EDGE_TO_EDGE");
  return value == nullptr || value[0] == '\0' || value[0] == '0';
}

// ---- The platform task runner: the app's main thread. ----------------------------------------

struct Runner {
  FlutterEngine engine = nullptr;
};

Runner g_platform_runner;

bool RunsOnPlatformThread(void*) { return pthread_equal(pthread_self(), g_main_thread); }

void PostPlatformTask(FlutterTask task, uint64_t target_nanos, void* user_data) {
  JNIEnv* env = Env();
  int64_t delay = static_cast<int64_t>(target_nanos) - static_cast<int64_t>(g_engine.GetCurrentTime());
  env->CallStaticVoidMethod(g_host_class, g_host_post, reinterpret_cast<jlong>(task.runner),
                            static_cast<jlong>(task.task), static_cast<jlong>(delay));
  CheckException(env, "FlutterHost.post");
}

// The FlutterHost.runTask native: the engine of the shell whose runner it was.
std::mutex g_engines_lock;
std::vector<Shell*> g_shells;

void JNICALL RunTask(JNIEnv*, jclass, jlong runner, jlong task) {
  FlutterTask flutter_task{reinterpret_cast<FlutterTaskRunner>(runner), static_cast<uint64_t>(task)};
  std::vector<Shell*> shells;
  {
    std::lock_guard<std::mutex> guard(g_engines_lock);
    shells = g_shells;
  }
  // Every engine's platform tasks share the one runner description; the engine that posted a
  // task runs it, and any engine accepts a task of its own runner.
  for (Shell* shell : shells) {
    if (shell->engine != nullptr && g_engine.RunTask(shell->engine, &flutter_task) == kSuccess) {
      return;
    }
  }
}

// ---- Frames. --------------------------------------------------------------------------------

bool Present(void* user_data, const void* allocation, size_t row_bytes, size_t height) {
  Shell* shell = static_cast<Shell*>(user_data);
  JNIEnv* env = Env();
  jobject surface;
  int width, surface_height;
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    if (shell->surface == nullptr) return true;
    surface = env->NewLocalRef(shell->surface);
    width = shell->surface_width;
    surface_height = shell->surface_height;
    if (width <= 0 || surface_height <= 0) {
      env->DeleteLocalRef(surface);
      return true;
    }
    int frame_width = static_cast<int>(row_bytes / 4);
    int frame_height = static_cast<int>(height);
    shell->frame.assign(static_cast<size_t>(width) * surface_height * 4, 0);
    uint32_t* out = reinterpret_cast<uint32_t*>(shell->frame.data());
    const uint8_t* in = static_cast<const uint8_t*>(allocation);
    int left = shell->pad_left, top = shell->pad_top;
    // Each surface row takes the frame row it covers, clamped into the frame: the rows above and
    // below the frame (the system bars) repeat its first and last rows, and likewise columns.
    for (int y = 0; y < surface_height; y++) {
      int fy = y - top;
      if (fy < 0) fy = 0;
      if (fy >= frame_height) fy = frame_height - 1;
      if (fy < 0) break;
      const uint32_t* row = reinterpret_cast<const uint32_t*>(in + static_cast<size_t>(fy) * row_bytes);
      uint32_t* dst = out + static_cast<size_t>(y) * width;
      for (int x = 0; x < width; x++) {
        int fx = x - left;
        if (fx < 0) fx = 0;
        if (fx >= frame_width) fx = frame_width - 1;
        dst[x] = row[fx] | 0xFF000000u;  // the surface is opaque
      }
    }
  }
  jobject buffer = env->NewDirectByteBuffer(shell->frame.data(), static_cast<jlong>(shell->frame.size()));
  env->CallStaticBooleanMethod(g_host_class, g_host_present, surface, buffer, width, surface_height);
  CheckException(env, "FlutterHost.present");
  env->DeleteLocalRef(buffer);
  env->DeleteLocalRef(surface);
  bool first = false;
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    if (!shell->first_frame_sent) first = shell->first_frame_sent = true;
  }
  if (first) {
    env->CallStaticVoidMethod(g_host_class, g_host_first_frame, shell->jni);
    CheckException(env, "FlutterHost.firstFrame");
  }
  return true;
}

// ---- Platform messages. -----------------------------------------------------------------------

void OnPlatformMessage(const FlutterPlatformMessage* message, void* user_data) {
  Shell* shell = static_cast<Shell*>(user_data);
  JNIEnv* env = Env();
  int reply_id = 0;
  if (message->response_handle != nullptr) {
    std::lock_guard<std::mutex> guard(shell->lock);
    reply_id = shell->next_response_id++;
    shell->responses[reply_id] = message->response_handle;
  }
  void* data = nullptr;
  jobject buffer = nullptr;
  if (message->message_size > 0) {
    data = malloc(message->message_size);
    memcpy(data, message->message, message->message_size);
    buffer = env->NewDirectByteBuffer(data, static_cast<jlong>(message->message_size));
  }
  jstring channel = NewJavaString(env, message->channel);
  env->CallVoidMethod(shell->jni, g_handle_platform_message, channel, buffer, reply_id,
                      reinterpret_cast<jlong>(data));
  CheckException(env, "FlutterJNI.handlePlatformMessage");
  env->DeleteLocalRef(channel);
  if (buffer != nullptr) env->DeleteLocalRef(buffer);
}

struct ResponseTarget {
  Shell* shell;
  int response_id;
};

void OnPlatformMessageResponse(const uint8_t* data, size_t size, void* user_data) {
  ResponseTarget* target = static_cast<ResponseTarget*>(user_data);
  JNIEnv* env = Env();
  jobject buffer = nullptr;
  if (data != nullptr && size > 0) {
    jclass byte_buffer = env->FindClass("java/nio/ByteBuffer");
    jmethodID allocate = env->GetStaticMethodID(byte_buffer, "allocateDirect", "(I)Ljava/nio/ByteBuffer;");
    buffer = env->CallStaticObjectMethod(byte_buffer, allocate, static_cast<jint>(size));
    memcpy(env->GetDirectBufferAddress(buffer), data, size);
    env->DeleteLocalRef(byte_buffer);
  }
  env->CallVoidMethod(target->shell->jni, g_handle_platform_message_response, target->response_id, buffer);
  CheckException(env, "FlutterJNI.handlePlatformMessageResponse");
  if (buffer != nullptr) env->DeleteLocalRef(buffer);
  delete target;
}

void SendPlatformMessage(Shell* shell, const std::string& channel, std::vector<uint8_t> data,
                         int response_id) {
  FlutterPlatformMessageResponseHandle* handle = nullptr;
  if (response_id != 0) {
    g_engine.PlatformMessageCreateResponseHandle(shell->engine, OnPlatformMessageResponse,
                                               new ResponseTarget{shell, response_id}, &handle);
  }
  FlutterPlatformMessage message{};
  message.struct_size = sizeof(FlutterPlatformMessage);
  message.channel = channel.c_str();
  message.message = data.empty() ? nullptr : data.data();
  message.message_size = data.size();
  message.response_handle = handle;
  FlutterEngineResult result = g_engine.SendPlatformMessage(shell->engine, &message);
  if (result != kSuccess) Log(5, "message on %s not sent (%d)", channel.c_str(), result);
  if (handle != nullptr) g_engine.PlatformMessageReleaseResponseHandle(shell->engine, handle);
}

// Runs [work] now if the engine runs, else once it does.
void WhenRunning(Shell* shell, std::function<void()> work) {
  if (shell->running) {
    work();
  } else {
    shell->pending.push_back(std::move(work));
  }
}

void SendMetrics(Shell* shell) {
  if (!shell->has_metrics) return;
  FlutterWindowMetricsEvent metrics;
  FlutterEngineDisplay display;
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    metrics = shell->metrics;
    display = shell->display;
  }
  // Before the view's metrics, which name it: without a display, PlatformDispatcher.displays is
  // empty and FlutterView.display throws, where Android's engine always reports the screen.
  if (g_engine.NotifyDisplayUpdate != nullptr) {
    g_engine.NotifyDisplayUpdate(shell->engine, kFlutterEngineDisplaysUpdateTypeStartup, &display, 1);
  }
  g_engine.SendWindowMetricsEvent(shell->engine, &metrics);
}

void LogMessage(const char* tag, const char* message, void*) {
  JNIEnv* env = Env();
  jstring jtag = env->NewStringUTF(tag != nullptr ? tag : "flutter");
  jstring jmessage = NewJavaString(env, message);
  env->CallStaticIntMethod(g_log_class, g_log_println, 4 /* INFO */, jtag, jmessage);
  CheckException(env, "Log.println");
  env->DeleteLocalRef(jtag);
  env->DeleteLocalRef(jmessage);
}

// ---- Semantics: the embedder's nodes in the Android engine's encoding. ------------------------
//
// AccessibilityBridge.java reads semantics as PlatformViewAndroidDelegate::UpdateSemantics writes
// them (platform_view_android_delegate.cc): this is the same encoding, from the embedder's
// FlutterSemanticsNode2. The fields the embedder does not carry take the engine's defaults.

jmethodID g_update_semantics = nullptr;
jmethodID g_update_custom_actions = nullptr;

int64_t FlagsToInt64(const FlutterSemanticsFlags* f) {
  if (f == nullptr) return 0;
  int64_t r = 0;
  auto bit = [&r](bool on, int n) {
    if (on) r |= (INT64_C(1) << n);
  };
  bit(f->is_checked != kFlutterCheckStateNone, 0);
  bit(f->is_checked == kFlutterCheckStateTrue, 1);
  bit(f->is_selected == kFlutterTristateTrue, 2);
  bit(f->is_button, 3);
  bit(f->is_text_field, 4);
  bit(f->is_focused == kFlutterTristateTrue, 5);
  bit(f->is_enabled != kFlutterTristateNone, 6);
  bit(f->is_enabled == kFlutterTristateTrue, 7);
  bit(f->is_in_mutually_exclusive_group, 8);
  bit(f->is_header, 9);
  bit(f->is_obscured, 10);
  bit(f->scopes_route, 11);
  bit(f->names_route, 12);
  bit(f->is_hidden, 13);
  bit(f->is_image, 14);
  bit(f->is_live_region, 15);
  bit(f->is_toggled != kFlutterTristateNone, 16);
  bit(f->is_toggled == kFlutterTristateTrue, 17);
  bit(f->has_implicit_scrolling, 18);
  bit(f->is_multiline, 19);
  bit(f->is_read_only, 20);
  bit(f->is_focused != kFlutterTristateNone, 21);
  bit(f->is_link, 22);
  bit(f->is_slider, 23);
  bit(f->is_keyboard_key, 24);
  bit(f->is_checked == kFlutterCheckStateMixed, 25);
  bit(f->is_expanded != kFlutterTristateNone, 26);
  bit(f->is_expanded == kFlutterTristateTrue, 27);
  bit(f->is_selected != kFlutterTristateNone, 28);
  bit(f->is_required != kFlutterTristateNone, 29);
  bit(f->is_required == kFlutterTristateTrue, 30);
  bit(f->is_accessibility_focus_blocked, 31);
  return r;
}

struct SemanticsWriter {
  std::vector<int32_t> buffer;
  std::vector<std::string> strings;
  std::vector<std::vector<uint8_t>> attribute_args;

  void Int(int32_t value) { buffer.push_back(value); }
  void Float(float value) {
    int32_t bits;
    memcpy(&bits, &value, 4);
    buffer.push_back(bits);
  }
  void String(const char* value) {
    if (value == nullptr || value[0] == '\0') {
      Int(-1);
    } else {
      Int(static_cast<int32_t>(strings.size()));
      strings.push_back(value);
    }
  }
  void Attributes(size_t count, const FlutterStringAttribute** attributes) {
    if (count == 0 || attributes == nullptr) {
      Int(-1);
      return;
    }
    Int(static_cast<int32_t>(count));
    for (size_t i = 0; i < count; i++) {
      const FlutterStringAttribute* attribute = attributes[i];
      Int(static_cast<int32_t>(attribute->start));
      Int(static_cast<int32_t>(attribute->end));
      // The engine's StringAttributeType: spellOut 0, locale 1.
      bool locale = attribute->type == kLocale;
      Int(locale ? 1 : 0);
      if (locale && attribute->locale != nullptr && attribute->locale->locale != nullptr) {
        Int(static_cast<int32_t>(attribute_args.size()));
        const char* tag = attribute->locale->locale;
        attribute_args.emplace_back(tag, tag + strlen(tag));
      } else {
        Int(-1);
      }
    }
  }
  // A 3x3 row-major transform as the 4x4 column-major one Android reads, after [dx], [dy].
  void Transform(const FlutterTransformation& t, double dx, double dy) {
    float m[16] = {
        static_cast<float>(t.scaleX + dx * t.pers0), static_cast<float>(t.skewY + dy * t.pers0), 0,
        static_cast<float>(t.pers0),
        static_cast<float>(t.skewX + dx * t.pers1), static_cast<float>(t.scaleY + dy * t.pers1), 0,
        static_cast<float>(t.pers1),
        0, 0, 1, 0,
        static_cast<float>(t.transX + dx * t.pers2), static_cast<float>(t.transY + dy * t.pers2), 0,
        static_cast<float>(t.pers2)};
    for (float value : m) Float(value);
  }
};

void OnUpdateSemantics(const FlutterSemanticsUpdate2* update, void* user_data) {
  Shell* shell = static_cast<Shell*>(user_data);
  if (g_update_semantics == nullptr) return;
  JNIEnv* env = Env();
  int left, top;
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    left = shell->pad_left;
    top = shell->pad_top;
  }
  if (update->custom_action_count > 0) {
    SemanticsWriter actions;
    for (size_t i = 0; i < update->custom_action_count; i++) {
      const FlutterSemanticsCustomAction2* action = update->custom_actions[i];
      actions.Int(action->id);
      actions.Int(static_cast<int32_t>(action->override_action));
      actions.String(action->label);
      actions.String(action->hint);
    }
    jobject buffer = env->NewDirectByteBuffer(actions.buffer.data(), actions.buffer.size() * 4);
    jclass string_class = env->FindClass("java/lang/String");
    jobjectArray strings = env->NewObjectArray(actions.strings.size(), string_class, nullptr);
    for (size_t i = 0; i < actions.strings.size(); i++) {
      jstring value = NewJavaString(env, actions.strings[i].c_str());
      env->SetObjectArrayElement(strings, i, value);
      env->DeleteLocalRef(value);
    }
    env->CallVoidMethod(shell->jni, g_update_custom_actions, buffer, strings);
    CheckException(env, "FlutterJNI.updateCustomAccessibilityActions");
    env->DeleteLocalRef(buffer);
    env->DeleteLocalRef(strings);
    env->DeleteLocalRef(string_class);
  }
  if (update->node_count == 0) return;
  SemanticsWriter w;
  for (size_t i = 0; i < update->node_count; i++) {
    const FlutterSemanticsNode2* node = update->nodes[i];
    w.Int(node->id);
    int64_t flags = FlagsToInt64(node->flags2);
    w.Int(static_cast<int32_t>(flags & 0xFFFFFFFF));
    w.Int(static_cast<int32_t>(flags >> 32));
    w.Int(static_cast<int32_t>(node->actions));
    w.Int(-1);  // maxValueLength
    w.Int(-1);  // currentValueLength
    w.Int(node->text_selection_base);
    w.Int(node->text_selection_extent);
    w.Int(static_cast<int32_t>(node->platform_view_id));
    w.Int(node->scroll_child_count);
    w.Int(node->scroll_index);
    w.Int(0);  // traversalParent
    w.Float(static_cast<float>(node->scroll_position));
    w.Float(static_cast<float>(node->scroll_extent_max));
    w.Float(static_cast<float>(node->scroll_extent_min));
    w.Int(0);  // role
    w.String(node->identifier);
    w.String(node->label);
    w.Attributes(node->label_attribute_count, node->label_attributes);
    w.String(node->value);
    w.Attributes(node->value_attribute_count, node->value_attributes);
    w.String(node->increased_value);
    w.Attributes(node->increased_value_attribute_count, node->increased_value_attributes);
    w.String(node->decreased_value);
    w.Attributes(node->decreased_value_attribute_count, node->decreased_value_attributes);
    w.String(node->hint);
    w.Attributes(node->hint_attribute_count, node->hint_attributes);
    w.String(node->tooltip);
    w.String(nullptr);  // linkUrl
    w.String(nullptr);  // locale
    w.String(nullptr);  // minValue
    w.String(nullptr);  // maxValue
    w.Int(node->heading_level);
    w.Int(static_cast<int32_t>(node->text_direction));
    w.Float(static_cast<float>(node->rect.left));
    w.Float(static_cast<float>(node->rect.top));
    w.Float(static_cast<float>(node->rect.right));
    w.Float(static_cast<float>(node->rect.bottom));
    // The root is placed where the frame is: inside the safe area.
    double dx = node->id == 0 ? left : 0, dy = node->id == 0 ? top : 0;
    w.Transform(node->transform, dx, dy);
    w.Transform(node->transform, dx, dy);  // hitTestTransform
    w.Int(static_cast<int32_t>(node->child_count));
    for (size_t c = 0; c < node->child_count; c++) w.Int(node->children_in_traversal_order[c]);
    w.Int(static_cast<int32_t>(node->child_count));
    for (size_t c = 0; c < node->child_count; c++) w.Int(node->children_in_hit_test_order[c]);
    w.Int(static_cast<int32_t>(node->custom_accessibility_actions_count));
    for (size_t c = 0; c < node->custom_accessibility_actions_count; c++) {
      w.Int(node->custom_accessibility_actions[c]);
    }
  }
  jobject buffer = env->NewDirectByteBuffer(w.buffer.data(), w.buffer.size() * 4);
  jclass string_class = env->FindClass("java/lang/String");
  jobjectArray strings = env->NewObjectArray(w.strings.size(), string_class, nullptr);
  for (size_t i = 0; i < w.strings.size(); i++) {
    jstring value = NewJavaString(env, w.strings[i].c_str());
    env->SetObjectArrayElement(strings, i, value);
    env->DeleteLocalRef(value);
  }
  jclass byte_buffer_class = env->FindClass("java/nio/ByteBuffer");
  jobjectArray args = env->NewObjectArray(w.attribute_args.size(), byte_buffer_class, nullptr);
  for (size_t i = 0; i < w.attribute_args.size(); i++) {
    jobject arg = env->NewDirectByteBuffer(w.attribute_args[i].data(), w.attribute_args[i].size());
    env->SetObjectArrayElement(args, i, arg);
    env->DeleteLocalRef(arg);
  }
  env->CallVoidMethod(shell->jni, g_update_semantics, buffer, strings, args);
  CheckException(env, "FlutterJNI.updateSemantics");
  env->DeleteLocalRef(buffer);
  env->DeleteLocalRef(strings);
  env->DeleteLocalRef(args);
  env->DeleteLocalRef(string_class);
  env->DeleteLocalRef(byte_buffer_class);
}

// ---- dart:ffi's libraries, with the ELF loader. --------------------------------------------------
//
// Dart opens a plugin's library (DynamicLibrary.open, native assets) with the engine's dlopen, which
// is glibc's and cannot take an Android library. In a launch with the ELF loader
// (host-natives/elfloader) the engine's calls come here first, by its GOT: the loader opens what
// Android would, the APK's libraries and the platform's, and glibc the rest, which is the engine's.

void* (*g_loader_dlopen)(const char*);
void* (*g_loader_dlsym)(void*, const char*);
const char* (*g_loader_dlerror)();
std::string g_engine_dir;
std::mutex g_loader_handles_mutex;
std::set<void*> g_loader_handles;
thread_local const char* g_loader_error = nullptr;

bool IsLoaders(void* handle) {
  std::lock_guard<std::mutex> lock(g_loader_handles_mutex);
  return g_loader_handles.count(handle) != 0;
}

void* EngineDlopen(const char* name, int flags) {
  g_loader_error = nullptr;
  if (name == nullptr || strncmp(name, g_engine_dir.c_str(), g_engine_dir.size()) == 0) return dlopen(name, flags);
  if (void* handle = g_loader_dlopen(name)) {
    std::lock_guard<std::mutex> lock(g_loader_handles_mutex);
    g_loader_handles.insert(handle);
    return handle;
  }
  const char* error = g_loader_dlerror();
  void* handle = dlopen(name, flags);
  if (handle == nullptr && error != nullptr) {
    dlerror();
    g_loader_error = error;
  }
  return handle;
}

void* EngineDlsym(void* handle, const char* name) {
  g_loader_error = nullptr;
  bool loaders = IsLoaders(handle);
  if (loaders || handle == RTLD_DEFAULT) {
    if (void* symbol = g_loader_dlsym(loaders ? handle : nullptr, name)) return symbol;
    const char* error = g_loader_dlerror();
    if (loaders) {
      g_loader_error = error;
      return nullptr;
    }
  }
  return dlsym(handle, name);
}

int EngineDlclose(void* handle) { return IsLoaders(handle) ? 0 : dlclose(handle); }

char* EngineDlerror() {
  if (g_loader_error == nullptr) return dlerror();
  char* error = const_cast<char*>(g_loader_error);
  g_loader_error = nullptr;
  return error;
}

// Points [engine]'s imports of the four at those above. False if it does not import them all.
bool OpenThroughLoader(void* loader, void* engine, const std::string& engine_dir) {
  g_loader_dlopen = reinterpret_cast<void* (*)(const char*)>(dlsym(loader, "simulator_host_dlopen"));
  g_loader_dlsym = reinterpret_cast<void* (*)(void*, const char*)>(dlsym(loader, "simulator_host_dlsym"));
  g_loader_dlerror = reinterpret_cast<const char* (*)()>(dlsym(loader, "simulator_host_dlerror"));
  link_map* map = nullptr;
  if (g_loader_dlopen == nullptr || g_loader_dlsym == nullptr || g_loader_dlerror == nullptr ||
      dlinfo(engine, RTLD_DI_LINKMAP, &map) != 0) {
    return false;
  }
  g_engine_dir = engine_dir + "/";
  const ElfW(Sym)* symbols = nullptr;
  const char* strings = nullptr;
  const ElfW(Rela)* relocations = nullptr;
  size_t size = 0;
  for (const ElfW(Dyn)* d = map->l_ld; d->d_tag != DT_NULL; d++) {
    if (d->d_tag == DT_SYMTAB) symbols = reinterpret_cast<const ElfW(Sym)*>(d->d_un.d_ptr);
    if (d->d_tag == DT_STRTAB) strings = reinterpret_cast<const char*>(d->d_un.d_ptr);
    if (d->d_tag == DT_JMPREL) relocations = reinterpret_cast<const ElfW(Rela)*>(d->d_un.d_ptr);
    if (d->d_tag == DT_PLTRELSZ) size = d->d_un.d_val;
  }
  if (symbols == nullptr || strings == nullptr || relocations == nullptr) return false;
  const std::map<std::string, void*> ours = {
      {"dlopen", reinterpret_cast<void*>(EngineDlopen)},
      {"dlsym", reinterpret_cast<void*>(EngineDlsym)},
      {"dlclose", reinterpret_cast<void*>(EngineDlclose)},
      {"dlerror", reinterpret_cast<void*>(EngineDlerror)},
  };
  std::map<void**, void*> slots;
  for (size_t i = 0; i < size / sizeof(ElfW(Rela)); i++) {
    const ElfW(Rela)& r = relocations[i];
    auto found = ours.find(strings + symbols[ELF64_R_SYM(r.r_info)].st_name);
    if (found != ours.end()) slots[reinterpret_cast<void**>(map->l_addr + r.r_offset)] = found->second;
  }
  if (slots.size() != ours.size()) return false;
  // The table is read-only once linked (RELRO), and goes back to that.
  uintptr_t page = static_cast<uintptr_t>(sysconf(_SC_PAGESIZE));
  uintptr_t first = reinterpret_cast<uintptr_t>(slots.begin()->first) & ~(page - 1);
  uintptr_t last = (reinterpret_cast<uintptr_t>(slots.rbegin()->first) + sizeof(void*) + page - 1) & ~(page - 1);
  if (mprotect(reinterpret_cast<void*>(first), last - first, PROT_READ | PROT_WRITE) != 0) return false;
  for (const auto& slot : slots) *slot.first = slot.second;
  mprotect(reinterpret_cast<void*>(first), last - first, PROT_READ);
  return true;
}

// ---- dart:io's Platform.operatingSystem. --------------------------------------------------------
//
// The desktop engine's Dart VM says "linux". An Android APK's Dart asks Platform.isAndroid to pick
// its plugin implementations (the generated Dart plugin registrant) and its look
// (defaultTargetPlatform). In a JIT (debug) app, Platform.operatingSystem is the native
// Platform_OperatingSystem, found through dart:io's native table ({name, function, argc}). Its
// code is
//
//     lea  "linux"(%rip), %rdi
//     mov  $5, %esi
//     call Dart_NewStringFromUTF8
//
// so it is pointed at "android", written into the int3 padding after the function, with length 7.
// When the code is not that shape, nothing is changed and Dart keeps "linux".

bool PatchOperatingSystem() {
  struct Range {
    uintptr_t start, end;
    bool exec;
  };
  std::vector<Range> ranges;
  FILE* maps = fopen("/proc/self/maps", "r");
  if (maps == nullptr) return false;
  char line[512];
  while (fgets(line, sizeof line, maps)) {
    unsigned long start, end;
    char perms[8];
    char file[400] = {0};
    if (sscanf(line, "%lx-%lx %7s %*s %*s %*s %399s", &start, &end, perms, file) < 3) continue;
    if (strstr(file, "libflutter_engine.so") == nullptr || perms[0] != 'r') continue;
    ranges.push_back({start, end, perms[2] == 'x'});
  }
  fclose(maps);
  auto executable = [&](uintptr_t address, size_t length) {
    for (const Range& range : ranges) {
      if (range.exec && address >= range.start && address + length <= range.end) return true;
    }
    return false;
  };

  static const char kName[] = "Platform_OperatingSystem";
  const char* name = nullptr;
  for (const Range& range : ranges) {
    if (range.exec) continue;
    const char* at = static_cast<const char*>(
        memmem(reinterpret_cast<void*>(range.start), range.end - range.start, kName, sizeof kName));
    if (at != nullptr && (at == reinterpret_cast<const char*>(range.start) || at[-1] == '\0')) {
      name = at;
      break;
    }
  }
  if (name == nullptr) return false;
  uintptr_t function = 0;
  for (const Range& range : ranges) {
    if (range.exec || function != 0) continue;
    for (uintptr_t p = range.start; p + 2 * sizeof(void*) <= range.end; p += sizeof(void*)) {
      if (*reinterpret_cast<const char* const*>(p) == name) {
        uintptr_t candidate = *reinterpret_cast<const uintptr_t*>(p + sizeof(void*));
        if (executable(candidate, 64)) function = candidate;
        break;
      }
    }
  }
  if (function == 0) return false;

  const uint8_t* code = reinterpret_cast<const uint8_t*>(function);
  for (size_t i = 0; i + 12 <= 48; i++) {
    // lea disp32(%rip), %rdi: 48 8d 3d <disp32>; then mov $5, %esi: be 05 00 00 00.
    if (!(code[i] == 0x48 && code[i + 1] == 0x8D && code[i + 2] == 0x3D)) continue;
    if (!(code[i + 7] == 0xBE && code[i + 8] == 5 && code[i + 9] == 0 && code[i + 10] == 0 && code[i + 11] == 0)) {
      return false;
    }
    int32_t displacement;
    memcpy(&displacement, code + i + 3, 4);
    const char* string = reinterpret_cast<const char*>(function + i + 7 + displacement);
    if (memcmp(string, "linux", 6) != 0) return false;
    // Eight bytes of int3 padding after the function to hold "android".
    uintptr_t padding = 0;
    for (size_t j = i + 12; j + 8 <= 512 && executable(function + j, 8); j++) {
      if (memcmp(code + j, "\xCC\xCC\xCC\xCC\xCC\xCC\xCC\xCC", 8) == 0) {
        padding = function + j;
        break;
      }
    }
    if (padding == 0) return false;
    long page = sysconf(_SC_PAGESIZE);
    uintptr_t first = function & ~(static_cast<uintptr_t>(page) - 1);
    uintptr_t last = (padding + 8 + page - 1) & ~(static_cast<uintptr_t>(page) - 1);
    void* pages = reinterpret_cast<void*>(first);
    if (mprotect(pages, last - first, PROT_READ | PROT_WRITE | PROT_EXEC) != 0) return false;
    memcpy(reinterpret_cast<void*>(padding), "android", 8);
    int32_t to_android = static_cast<int32_t>(padding - (function + i + 7));
    memcpy(reinterpret_cast<void*>(function + i + 3), &to_android, 4);
    int32_t length = 7;
    memcpy(reinterpret_cast<void*>(function + i + 8), &length, 4);
    mprotect(pages, last - first, PROT_READ | PROT_EXEC);
    __builtin___clear_cache(reinterpret_cast<char*>(first), reinterpret_cast<char*>(last));
    return true;
  }
  return false;
}

// ---- FlutterJNI's natives. ---------------------------------------------------------------------

void JNICALL NativeInit(JNIEnv* env, jclass, jobject context, jobjectArray args, jstring bundle_path,
                        jstring app_storage_path, jstring engine_caches_path, jlong, jint) {
  g_main_thread = pthread_self();
  // The engine flags that mean the same on the host; the rest name Android's files (snapshots,
  // AOT libraries, ICU inside libflutter.so).
  static const char* kKept[] = {"--enable-dart-profiling", "--trace-startup", "--start-paused",
                                "--disable-service-auth-codes", "--endless-trace-buffer",
                                "--trace-skia", "--trace-systrace", "--verbose-logging",
                                "--old-gen-heap-size=", "--log-tag=", "--vm-service-port=",
                                "--dart-flags=", "--leak-vm="};
  g_engine_args.assign({"flutter"});
  jsize count = args == nullptr ? 0 : env->GetArrayLength(args);
  for (jsize i = 0; i < count; i++) {
    jstring arg = static_cast<jstring>(env->GetObjectArrayElement(args, i));
    std::string value = JavaString(env, arg);
    env->DeleteLocalRef(arg);
    for (const char* kept : kKept) {
      if (value.rfind(kept, 0) == 0) {
        g_engine_args.push_back(value);
        break;
      }
    }
  }
  // The assets: the extracted kernel's directory, filled with the rest of flutter_assets.
  std::string kernel = JavaString(env, bundle_path);
  if (!kernel.empty()) {
    g_assets_dir = kernel.substr(0, kernel.rfind('/'));
  } else {
    g_assets_dir = JavaString(env, app_storage_path) + "/flutter_assets";
  }
  jclass context_class = env->GetObjectClass(context);
  jmethodID get_assets = env->GetMethodID(context_class, "getAssets", "()Landroid/content/res/AssetManager;");
  jobject assets = env->CallObjectMethod(context, get_assets);
  jstring from = env->NewStringUTF("flutter_assets");
  jstring to = NewJavaString(env, g_assets_dir.c_str());
  env->CallStaticVoidMethod(g_host_class, g_host_extract_assets, assets, from, to);
  CheckException(env, "FlutterHost.extractAssets");
  (void)engine_caches_path;
}

void JNICALL NativePrefetchDefaultFontManager(JNIEnv*, jclass) {}

jboolean JNICALL NativeGetIsSoftwareRenderingEnabled(JNIEnv*, jobject) { return JNI_FALSE; }

void JNICALL NativeUpdateDisplayMetrics(JNIEnv*, jobject, jlong) {}
void JNICALL NativeUpdateRefreshRate(JNIEnv*, jobject, jfloat) {}
void JNICALL NativeOnVsync(JNIEnv*, jobject, jlong, jlong, jlong) {}

jobject JNICALL NativeLookupCallbackInformation(JNIEnv*, jclass, jlong) { return nullptr; }

// FlutterTextUtils' emoji properties, which the Android engine answers from ICU. These are the
// ranges Unicode's emoji data lists, coarsely: enough for the text editing they serve.
jboolean JNICALL IsEmoji(JNIEnv*, jobject, jint c) {
  return (c >= 0x1F300 && c <= 0x1FAFF) || (c >= 0x2600 && c <= 0x27BF) || c == 0x00A9 ||
         c == 0x00AE || (c >= 0x1F000 && c <= 0x1F2FF) || c == 0x203C || c == 0x2049;
}
jboolean JNICALL IsEmojiModifier(JNIEnv*, jobject, jint c) { return c >= 0x1F3FB && c <= 0x1F3FF; }
jboolean JNICALL IsEmojiModifierBase(JNIEnv*, jobject, jint c) {
  return (c >= 0x1F466 && c <= 0x1F469) || c == 0x261D || c == 0x270A || c == 0x270B ||
         (c >= 0x1F44A && c <= 0x1F450) || (c >= 0x1F645 && c <= 0x1F64F) || c == 0x1F44D;
}
jboolean JNICALL IsVariationSelector(JNIEnv*, jobject, jint c) { return c >= 0xFE00 && c <= 0xFE0F; }
jboolean JNICALL IsRegionalIndicator(JNIEnv*, jobject, jint c) { return c >= 0x1F1E6 && c <= 0x1F1FF; }

jlong JNICALL NativeAttach(JNIEnv* env, jobject, jobject jni) {
  g_main_thread = pthread_self();
  Shell* shell = new Shell();
  shell->jni = env->NewGlobalRef(jni);
  std::lock_guard<std::mutex> guard(g_engines_lock);
  g_shells.push_back(shell);
  return reinterpret_cast<jlong>(shell);
}

void JNICALL NativeDestroy(JNIEnv* env, jobject, jlong holder) {
  Shell* shell = ShellOf(holder);
  {
    std::lock_guard<std::mutex> guard(g_engines_lock);
    for (auto it = g_shells.begin(); it != g_shells.end(); ++it) {
      if (*it == shell) {
        g_shells.erase(it);
        break;
      }
    }
  }
  if (shell->engine != nullptr) g_engine.Shutdown(shell->engine);
  if (shell->surface != nullptr) env->DeleteGlobalRef(shell->surface);
  env->DeleteGlobalRef(shell->jni);
  // The shell is left allocated: engine threads may still hold it for a last callback.
}

jobject JNICALL NativeSpawn(JNIEnv* env, jobject, jlong, jstring, jstring, jstring, jobject, jlong) {
  jclass error = env->FindClass("java/lang/UnsupportedOperationException");
  env->ThrowNew(error, "FlutterEngineGroup.spawn is not supported by the simulator's host Flutter engine");
  return nullptr;
}

void JNICALL NativeRunBundleAndSnapshotFromLibrary(JNIEnv* env, jobject, jlong holder, jstring,
                                                   jstring entrypoint, jstring library_url, jobject,
                                                   jobject entrypoint_args, jlong engine_id) {
  Shell* shell = ShellOf(holder);
  if (shell->engine != nullptr) return;

  static std::string entry;
  entry = JavaString(env, entrypoint);
  std::string library = JavaString(env, library_url);
  if (!library.empty()) Log(5, "entrypoint library %s is ignored", library.c_str());
  static std::vector<std::string> dart_args;
  dart_args.clear();
  if (entrypoint_args != nullptr) {
    jclass list = env->FindClass("java/util/List");
    jmethodID size = env->GetMethodID(list, "size", "()I");
    jmethodID get = env->GetMethodID(list, "get", "(I)Ljava/lang/Object;");
    jint n = env->CallIntMethod(entrypoint_args, size);
    for (jint i = 0; i < n; i++) {
      jstring arg = static_cast<jstring>(env->CallObjectMethod(entrypoint_args, get, i));
      dart_args.push_back(JavaString(env, arg));
      env->DeleteLocalRef(arg);
    }
  }
  static std::vector<const char*> dart_argv;
  dart_argv.clear();
  for (const std::string& arg : dart_args) dart_argv.push_back(arg.c_str());
  static std::vector<const char*> argv;
  argv.clear();
  for (const std::string& arg : g_engine_args) argv.push_back(arg.c_str());

  FlutterRendererConfig renderer{};
  renderer.type = kSoftware;
  renderer.software.struct_size = sizeof(FlutterSoftwareRendererConfig);
  renderer.software.surface_present_callback = Present;

  static FlutterTaskRunnerDescription platform{};
  platform.struct_size = sizeof(FlutterTaskRunnerDescription);
  platform.user_data = &g_platform_runner;
  platform.runs_task_on_current_thread_callback = RunsOnPlatformThread;
  platform.post_task_callback = PostPlatformTask;
  platform.identifier = 1;
  static FlutterCustomTaskRunners runners{};
  runners.struct_size = sizeof(FlutterCustomTaskRunners);
  runners.platform_task_runner = &platform;

  FlutterProjectArgs project{};
  project.struct_size = sizeof(FlutterProjectArgs);
  project.assets_path = g_assets_dir.c_str();
  project.icu_data_path = g_icu_path.c_str();
  project.command_line_argc = static_cast<int>(argv.size());
  project.command_line_argv = argv.data();
  project.platform_message_callback = OnPlatformMessage;
  project.custom_task_runners = &runners;
  if (!entry.empty() && entry != "main") project.custom_dart_entrypoint = entry.c_str();
  project.dart_entrypoint_argc = static_cast<int>(dart_argv.size());
  project.dart_entrypoint_argv = dart_argv.empty() ? nullptr : dart_argv.data();
  project.update_semantics_callback2 = OnUpdateSemantics;
  project.log_message_callback = LogMessage;
  project.log_tag = "flutter";
  project.shutdown_dart_vm_when_done = true;
  project.engine_id = engine_id;

  FlutterEngineResult result =
      g_engine.Initialize(FLUTTER_ENGINE_VERSION, &renderer, &project, shell, &shell->engine);
  if (result != kSuccess) {
    Log(6, "FlutterEngineInitialize failed (%d): assets %s, icu %s", result, g_assets_dir.c_str(),
        g_icu_path.c_str());
    shell->engine = nullptr;
    return;
  }
  result = g_engine.RunInitialized(shell->engine);
  if (result != kSuccess) {
    Log(6, "FlutterEngineRunInitialized failed (%d)", result);
    return;
  }
  shell->running = true;
  g_engine.UpdateSemanticsEnabled(shell->engine, true);
  SendMetrics(shell);
  std::vector<std::function<void()>> pending;
  pending.swap(shell->pending);
  for (auto& work : pending) work();
}

void JNICALL NativeDispatchEmptyPlatformMessage(JNIEnv* env, jobject, jlong holder, jstring channel,
                                                jint response_id) {
  Shell* shell = ShellOf(holder);
  std::string name = JavaString(env, channel);
  WhenRunning(shell, [shell, name, response_id] { SendPlatformMessage(shell, name, {}, response_id); });
}

void JNICALL NativeDispatchPlatformMessage(JNIEnv* env, jobject, jlong holder, jstring channel,
                                           jobject message, jint position, jint response_id) {
  Shell* shell = ShellOf(holder);
  std::string name = JavaString(env, channel);
  std::vector<uint8_t> data;
  if (message != nullptr && position > 0) {
    const uint8_t* address = static_cast<const uint8_t*>(env->GetDirectBufferAddress(message));
    if (address != nullptr) data.assign(address, address + position);
  }
  WhenRunning(shell, [shell, name, data = std::move(data), response_id]() mutable {
    SendPlatformMessage(shell, name, std::move(data), response_id);
  });
}

void JNICALL NativeCleanupMessageData(JNIEnv*, jobject, jlong data) { free(reinterpret_cast<void*>(data)); }

const FlutterPlatformMessageResponseHandle* TakeResponse(Shell* shell, int response_id) {
  std::lock_guard<std::mutex> guard(shell->lock);
  auto it = shell->responses.find(response_id);
  if (it == shell->responses.end()) return nullptr;
  auto handle = it->second;
  shell->responses.erase(it);
  return handle;
}

void JNICALL NativeInvokePlatformMessageResponseCallback(JNIEnv* env, jobject, jlong holder, jint response_id,
                                                         jobject message, jint position) {
  Shell* shell = ShellOf(holder);
  auto handle = TakeResponse(shell, response_id);
  if (handle == nullptr || shell->engine == nullptr) return;
  const uint8_t* address = message == nullptr ? nullptr : static_cast<const uint8_t*>(env->GetDirectBufferAddress(message));
  g_engine.SendPlatformMessageResponse(shell->engine, handle, address, address == nullptr ? 0 : position);
}

void JNICALL NativeInvokePlatformMessageEmptyResponseCallback(JNIEnv*, jobject, jlong holder, jint response_id) {
  Shell* shell = ShellOf(holder);
  auto handle = TakeResponse(shell, response_id);
  if (handle == nullptr || shell->engine == nullptr) return;
  g_engine.SendPlatformMessageResponse(shell->engine, handle, nullptr, 0);
}

void JNICALL NativeNotifyLowMemoryWarning(JNIEnv*, jobject, jlong holder) {
  Shell* shell = ShellOf(holder);
  if (shell->running) g_engine.NotifyLowMemoryWarning(shell->engine);
}

jobject JNICALL NativeGetBitmap(JNIEnv*, jobject, jlong) { return nullptr; }

void JNICALL NativeSurfaceCreated(JNIEnv* env, jobject, jlong holder, jobject surface) {
  Shell* shell = ShellOf(holder);
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    if (shell->surface != nullptr) env->DeleteGlobalRef(shell->surface);
    shell->surface = env->NewGlobalRef(surface);
    shell->first_frame_sent = false;
  }
  WhenRunning(shell, [shell] { g_engine.ScheduleFrame(shell->engine); });
}

void JNICALL NativeSurfaceWindowChanged(JNIEnv* env, jobject self, jlong holder, jobject surface) {
  NativeSurfaceCreated(env, self, holder, surface);
}


void JNICALL NativeSurfaceChanged(JNIEnv*, jobject, jlong holder, jint width, jint height) {
  Shell* shell = ShellOf(holder);
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    shell->surface_width = width;
    shell->surface_height = height;
  }
  WhenRunning(shell, [shell] { g_engine.ScheduleFrame(shell->engine); });
}

void JNICALL NativeSurfaceDestroyed(JNIEnv* env, jobject, jlong holder) {
  Shell* shell = ShellOf(holder);
  std::lock_guard<std::mutex> guard(shell->lock);
  if (shell->surface != nullptr) env->DeleteGlobalRef(shell->surface);
  shell->surface = nullptr;
}

void JNICALL NativeSetViewportMetrics(JNIEnv*, jobject, jlong holder, jfloat device_pixel_ratio,
                                      jint width, jint height, jint pad_top, jint pad_right,
                                      jint pad_bottom, jint pad_left, jint inset_top, jint inset_right,
                                      jint inset_bottom, jint inset_left, jint, jint, jint, jint, jint,
                                      jintArray, jintArray, jintArray, jint, jint, jint, jint, jint,
                                      jint, jint, jint) {
  Shell* shell = ShellOf(holder);
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    if (!InsetSafeArea()) pad_top = pad_right = pad_bottom = pad_left = 0;
    shell->pad_left = pad_left;
    shell->pad_top = pad_top;
    shell->pad_right = pad_right;
    shell->pad_bottom = pad_bottom;
    FlutterWindowMetricsEvent& metrics = shell->metrics;
    metrics = {};
    metrics.struct_size = sizeof(FlutterWindowMetricsEvent);
    metrics.width = static_cast<size_t>(width - pad_left - pad_right > 0 ? width - pad_left - pad_right : 1);
    metrics.height = static_cast<size_t>(height - pad_top - pad_bottom > 0 ? height - pad_top - pad_bottom : 1);
    metrics.pixel_ratio = device_pixel_ratio;
    auto beyond = [](int inset, int pad) { return inset > pad ? static_cast<double>(inset - pad) : 0.0; };
    metrics.physical_view_inset_top = beyond(inset_top, pad_top);
    metrics.physical_view_inset_right = beyond(inset_right, pad_right);
    metrics.physical_view_inset_bottom = beyond(inset_bottom, pad_bottom);
    metrics.physical_view_inset_left = beyond(inset_left, pad_left);
    metrics.view_id = 0;
    metrics.display_id = 0;
    FlutterEngineDisplay& display = shell->display;
    display = {};
    display.struct_size = sizeof(FlutterEngineDisplay);
    display.display_id = 0;
    display.single_display = true;
    display.refresh_rate = 60.0;
    display.width = static_cast<size_t>(width > 0 ? width : 1);
    display.height = static_cast<size_t>(height > 0 ? height : 1);
    display.device_pixel_ratio = device_pixel_ratio;
    shell->has_metrics = true;
  }
  WhenRunning(shell, [shell] { SendMetrics(shell); });
}

// Android's PointerData (lib/ui/window/pointer_data.h): 36 eight-byte fields.
struct AndroidPointerData {
  int64_t embedder_id;
  int64_t time_stamp;
  int64_t change;
  int64_t kind;
  int64_t signal_kind;
  int64_t device;
  int64_t pointer_identifier;
  double physical_x;
  double physical_y;
  double physical_delta_x;
  double physical_delta_y;
  int64_t buttons;
  int64_t obscured;
  int64_t synthesized;
  double pressure;
  double pressure_min;
  double pressure_max;
  double distance;
  double distance_max;
  double size;
  double radius_major;
  double radius_minor;
  double radius_min;
  double radius_max;
  double orientation;
  double tilt;
  int64_t platform_data;
  double scroll_delta_x;
  double scroll_delta_y;
  double pan_x;
  double pan_y;
  double pan_delta_x;
  double pan_delta_y;
  double scale;
  double rotation;
  int64_t view_id;
};
static_assert(sizeof(AndroidPointerData) == 36 * 8, "PointerData is 36 fields");

void JNICALL NativeDispatchPointerDataPacket(JNIEnv* env, jobject, jlong holder, jobject buffer, jint position) {
  Shell* shell = ShellOf(holder);
  if (!shell->running) return;
  const uint8_t* address = static_cast<const uint8_t*>(env->GetDirectBufferAddress(buffer));
  if (address == nullptr) return;
  size_t count = static_cast<size_t>(position) / sizeof(AndroidPointerData);
  std::vector<FlutterPointerEvent> events;
  int left, top;
  {
    std::lock_guard<std::mutex> guard(shell->lock);
    left = shell->pad_left;
    top = shell->pad_top;
  }
  for (size_t i = 0; i < count; i++) {
    AndroidPointerData data;
    memcpy(&data, address + i * sizeof(AndroidPointerData), sizeof data);
    static const FlutterPointerPhase kPhases[] = {kCancel, kAdd, kRemove, kHover, kDown,
                                                 kMove, kUp, kPanZoomStart, kPanZoomUpdate, kPanZoomEnd};
    static const FlutterPointerDeviceKind kKinds[] = {
        kFlutterPointerDeviceKindTouch, kFlutterPointerDeviceKindMouse, kFlutterPointerDeviceKindStylus,
        kFlutterPointerDeviceKindStylus, kFlutterPointerDeviceKindTrackpad};
    if (data.change < 0 || data.change > 9) continue;
    FlutterPointerEvent event{};
    event.struct_size = sizeof(FlutterPointerEvent);
    event.phase = kPhases[data.change];
    event.timestamp = static_cast<size_t>(data.time_stamp);
    event.x = data.physical_x - left;
    event.y = data.physical_y - top;
    event.device = static_cast<int32_t>(data.device);
    event.signal_kind = data.signal_kind == 1 ? kFlutterPointerSignalKindScroll
                        : data.signal_kind == 2 ? kFlutterPointerSignalKindScrollInertiaCancel
                        : data.signal_kind == 3 ? kFlutterPointerSignalKindScale
                                                : kFlutterPointerSignalKindNone;
    event.scroll_delta_x = data.scroll_delta_x;
    event.scroll_delta_y = data.scroll_delta_y;
    event.device_kind = data.kind >= 0 && data.kind <= 4 ? kKinds[data.kind] : kFlutterPointerDeviceKindTouch;
    event.buttons = data.buttons;
    event.pan_x = data.pan_x;
    event.pan_y = data.pan_y;
    event.scale = data.scale;
    event.rotation = data.rotation;
    event.view_id = 0;
    event.pressure = data.pressure;
    event.pressure_min = data.pressure_min;
    event.pressure_max = data.pressure_max;
    events.push_back(event);
  }
  if (!events.empty()) g_engine.SendPointerEvent(shell->engine, events.data(), events.size());
}

void JNICALL NativeDispatchSemanticsAction(JNIEnv* env, jobject, jlong holder, jint node, jint action,
                                           jobject args, jint position) {
  Shell* shell = ShellOf(holder);
  if (!shell->running) return;
  const uint8_t* address = args == nullptr ? nullptr : static_cast<const uint8_t*>(env->GetDirectBufferAddress(args));
  g_engine.DispatchSemanticsAction(shell->engine, static_cast<uint64_t>(node),
                                       static_cast<FlutterSemanticsAction>(action), address,
                                       address == nullptr ? 0 : position);
}

// Semantics stay on whatever Java asks: the simulator reads a Flutter app's widgets through them
// (hierarchy, tap by text) with accessibility off, where the Android engine would build no tree.
void JNICALL NativeSetSemanticsEnabled(JNIEnv*, jobject, jlong, jboolean) {}

void JNICALL NativeSetAccessibilityFeatures(JNIEnv*, jobject, jlong holder, jint flags) {
  Shell* shell = ShellOf(holder);
  WhenRunning(shell, [shell, flags] {
    g_engine.UpdateAccessibilityFeatures(shell->engine, static_cast<FlutterAccessibilityFeature>(flags));
  });
}

void JNICALL NativeRegisterTexture(JNIEnv*, jobject, jlong, jlong, jobject) {
  Log(5, "external textures are not supported: a texture-backed widget draws nothing");
}
void JNICALL NativeRegisterImageTexture(JNIEnv*, jobject, jlong, jlong, jobject, jboolean) {
  Log(5, "image textures are not supported: a texture-backed widget draws nothing");
}
void JNICALL NativeMarkTextureFrameAvailable(JNIEnv*, jobject, jlong, jlong) {}
void JNICALL NativeUnregisterTexture(JNIEnv*, jobject, jlong, jlong) {}

void JNICALL NativeScheduleFrame(JNIEnv*, jobject, jlong holder) {
  Shell* shell = ShellOf(holder);
  if (shell->running) g_engine.ScheduleFrame(shell->engine);
}

void JNICALL NativeLoadDartDeferredLibrary(JNIEnv*, jobject, jlong, jint, jobjectArray) {
  Log(5, "deferred components are not supported");
}
void JNICALL NativeUpdateJavaAssetManager(JNIEnv*, jobject, jlong, jobject, jstring) {}
void JNICALL NativeDeferredComponentInstallFailure(JNIEnv*, jobject, jint, jstring, jboolean) {}
void JNICALL NativeImageHeaderCallback(JNIEnv*, jclass, jlong, jint, jint) {}
jboolean JNICALL NativeIsSurfaceControlEnabled(JNIEnv*, jobject, jlong) { return JNI_FALSE; }

#define METHOD(name, signature, function) \
  { const_cast<char*>(name), const_cast<char*>(signature), reinterpret_cast<void*>(function) }

const JNINativeMethod kFlutterJniMethods[] = {
    METHOD("nativeInit",
           "(Landroid/content/Context;[Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;JI)V",
           NativeInit),
    METHOD("nativePrefetchDefaultFontManager", "()V", NativePrefetchDefaultFontManager),
    METHOD("nativeGetIsSoftwareRenderingEnabled", "()Z", NativeGetIsSoftwareRenderingEnabled),
    METHOD("nativeUpdateDisplayMetrics", "(J)V", NativeUpdateDisplayMetrics),
    METHOD("nativeUpdateRefreshRate", "(F)V", NativeUpdateRefreshRate),
    METHOD("nativeOnVsync", "(JJJ)V", NativeOnVsync),
    METHOD("nativeLookupCallbackInformation", "(J)Lio/flutter/view/FlutterCallbackInformation;",
           NativeLookupCallbackInformation),
    METHOD("nativeFlutterTextUtilsIsEmoji", "(I)Z", IsEmoji),
    METHOD("nativeFlutterTextUtilsIsEmojiModifier", "(I)Z", IsEmojiModifier),
    METHOD("nativeFlutterTextUtilsIsEmojiModifierBase", "(I)Z", IsEmojiModifierBase),
    METHOD("nativeFlutterTextUtilsIsVariationSelector", "(I)Z", IsVariationSelector),
    METHOD("nativeFlutterTextUtilsIsRegionalIndicator", "(I)Z", IsRegionalIndicator),
    METHOD("nativeAttach", "(Lio/flutter/embedding/engine/FlutterJNI;)J", NativeAttach),
    METHOD("nativeSpawn",
           "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/util/List;J)Lio/flutter/embedding/engine/FlutterJNI;",
           NativeSpawn),
    METHOD("nativeDestroy", "(J)V", NativeDestroy),
    METHOD("nativeRunBundleAndSnapshotFromLibrary",
           "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Landroid/content/res/AssetManager;Ljava/util/List;J)V",
           NativeRunBundleAndSnapshotFromLibrary),
    METHOD("nativeDispatchEmptyPlatformMessage", "(JLjava/lang/String;I)V", NativeDispatchEmptyPlatformMessage),
    METHOD("nativeCleanupMessageData", "(J)V", NativeCleanupMessageData),
    METHOD("nativeDispatchPlatformMessage", "(JLjava/lang/String;Ljava/nio/ByteBuffer;II)V",
           NativeDispatchPlatformMessage),
    METHOD("nativeInvokePlatformMessageResponseCallback", "(JILjava/nio/ByteBuffer;I)V",
           NativeInvokePlatformMessageResponseCallback),
    METHOD("nativeInvokePlatformMessageEmptyResponseCallback", "(JI)V",
           NativeInvokePlatformMessageEmptyResponseCallback),
    METHOD("nativeNotifyLowMemoryWarning", "(J)V", NativeNotifyLowMemoryWarning),
    METHOD("nativeGetBitmap", "(J)Landroid/graphics/Bitmap;", NativeGetBitmap),
    METHOD("nativeSurfaceCreated", "(JLandroid/view/Surface;)V", NativeSurfaceCreated),
    METHOD("nativeSurfaceWindowChanged", "(JLandroid/view/Surface;)V", NativeSurfaceWindowChanged),
    METHOD("nativeSurfaceChanged", "(JII)V", NativeSurfaceChanged),
    METHOD("nativeSurfaceDestroyed", "(J)V", NativeSurfaceDestroyed),
    METHOD("nativeSetViewportMetrics", "(JFIIIIIIIIIIIIIII[I[I[IIIIIIIII)V", NativeSetViewportMetrics),
    METHOD("nativeDispatchPointerDataPacket", "(JLjava/nio/ByteBuffer;I)V", NativeDispatchPointerDataPacket),
    METHOD("nativeDispatchSemanticsAction", "(JIILjava/nio/ByteBuffer;I)V", NativeDispatchSemanticsAction),
    METHOD("nativeSetSemanticsEnabled", "(JZ)V", NativeSetSemanticsEnabled),
    METHOD("nativeSetAccessibilityFeatures", "(JI)V", NativeSetAccessibilityFeatures),
    METHOD("nativeRegisterTexture",
           "(JJLjava/lang/ref/WeakReference;)V", NativeRegisterTexture),
    METHOD("nativeRegisterImageTexture", "(JJLjava/lang/ref/WeakReference;Z)V", NativeRegisterImageTexture),
    METHOD("nativeMarkTextureFrameAvailable", "(JJ)V", NativeMarkTextureFrameAvailable),
    METHOD("nativeScheduleFrame", "(J)V", NativeScheduleFrame),
    METHOD("nativeUnregisterTexture", "(JJ)V", NativeUnregisterTexture),
    METHOD("nativeLoadDartDeferredLibrary", "(JI[Ljava/lang/String;)V", NativeLoadDartDeferredLibrary),
    METHOD("nativeUpdateJavaAssetManager", "(JLandroid/content/res/AssetManager;Ljava/lang/String;)V",
           NativeUpdateJavaAssetManager),
    METHOD("nativeDeferredComponentInstallFailure", "(ILjava/lang/String;Z)V",
           NativeDeferredComponentInstallFailure),
    METHOD("nativeImageHeaderCallback", "(JII)V", NativeImageHeaderCallback),
    METHOD("nativeIsSurfaceControlEnabled", "(J)Z", NativeIsSurfaceControlEnabled),
};

std::string SystemProperty(JNIEnv* env, const char* name) {
  jclass system = env->FindClass("java/lang/System");
  jmethodID get = env->GetStaticMethodID(system, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;");
  jstring key = env->NewStringUTF(name);
  jstring value = static_cast<jstring>(env->CallStaticObjectMethod(system, get, key));
  std::string result = JavaString(env, value);
  env->DeleteLocalRef(key);
  if (value != nullptr) env->DeleteLocalRef(value);
  env->DeleteLocalRef(system);
  return result;
}

std::string LibraryDirectory() {
  Dl_info info;
  if (dladdr(reinterpret_cast<void*>(&LibraryDirectory), &info) == 0 || info.dli_fname == nullptr) return ".";
  std::string path(info.dli_fname);
  size_t slash = path.rfind('/');
  return slash == std::string::npos ? "." : path.substr(0, slash);
}

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM* vm, void*) {
  g_vm = vm;
  JNIEnv* env = nullptr;
  if (vm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6) != JNI_OK) return JNI_ERR;
  g_main_thread = pthread_self();

  jclass jni = env->FindClass("io/flutter/embedding/engine/FlutterJNI");
  jclass host = env->FindClass("ee/schimke/composeai/simulator/FlutterHost");
  if (jni == nullptr || host == nullptr) {
    env->ExceptionClear();
    Log(6, "the host Flutter engine runs only in the simulator, with the app's FlutterJNI");
    return JNI_ERR;
  }
  g_jni_class = static_cast<jclass>(env->NewGlobalRef(jni));
  g_host_class = static_cast<jclass>(env->NewGlobalRef(host));

  // One at a time: a method this FlutterJNI lacks (an older or newer embedding) is skipped rather
  // than failing the rest; one it has that is not here is an UnsatisfiedLinkError when called.
  int registered = 0;
  for (const JNINativeMethod& method : kFlutterJniMethods) {
    if (env->RegisterNatives(g_jni_class, &method, 1) == 0) {
      registered++;
    } else {
      env->ExceptionClear();
      Log(5, "FlutterJNI.%s%s not registered", method.name, method.signature);
    }
  }
  JNINativeMethod run_task = METHOD("runTask", "(JJ)V", RunTask);
  if (env->RegisterNatives(g_host_class, &run_task, 1) != 0) return JNI_ERR;

  g_handle_platform_message =
      env->GetMethodID(g_jni_class, "handlePlatformMessage", "(Ljava/lang/String;Ljava/nio/ByteBuffer;IJ)V");
  g_handle_platform_message_response =
      env->GetMethodID(g_jni_class, "handlePlatformMessageResponse", "(ILjava/nio/ByteBuffer;)V");
  g_update_semantics = env->GetMethodID(g_jni_class, "updateSemantics",
                                        "(Ljava/nio/ByteBuffer;[Ljava/lang/String;[Ljava/nio/ByteBuffer;)V");
  g_update_custom_actions = env->GetMethodID(g_jni_class, "updateCustomAccessibilityActions",
                                             "(Ljava/nio/ByteBuffer;[Ljava/lang/String;)V");
  if (g_update_semantics == nullptr || g_update_custom_actions == nullptr) {
    env->ExceptionClear();
    Log(5, "FlutterJNI has no updateSemantics of the shape this shim writes: no semantics");
  }
  g_host_post = env->GetStaticMethodID(g_host_class, "post", "(JJJ)V");
  g_host_extract_assets = env->GetStaticMethodID(
      g_host_class, "extractAssets", "(Landroid/content/res/AssetManager;Ljava/lang/String;Ljava/lang/String;)V");
  g_host_present =
      env->GetStaticMethodID(g_host_class, "present", "(Landroid/view/Surface;Ljava/nio/ByteBuffer;II)Z");
  g_host_first_frame = env->GetStaticMethodID(g_host_class, "firstFrame", "(Ljava/lang/Object;)V");
  jclass log = env->FindClass("android/util/Log");
  g_log_class = static_cast<jclass>(env->NewGlobalRef(log));
  g_log_println = env->GetStaticMethodID(g_log_class, "println", "(ILjava/lang/String;Ljava/lang/String;)I");
  if (env->ExceptionCheck() || g_handle_platform_message == nullptr || g_host_post == nullptr ||
      g_host_present == nullptr || g_log_println == nullptr) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    return JNI_ERR;
  }

  // The engine: the directory the CLI provisioned for the APK's engine revision, else this
  // library's own (host-natives/flutter/spike.sh puts all three together).
  std::string dir = SystemProperty(env, "composeai.simulator.flutter.engine");
  if (dir.empty()) dir = LibraryDirectory();
  std::string engine_path = dir + "/libflutter_engine.so";
  void* engine = dlopen(engine_path.c_str(), RTLD_NOW | RTLD_LOCAL);
  auto get_procs = engine == nullptr ? nullptr
                                     : reinterpret_cast<FlutterEngineResult (*)(FlutterEngineProcTable*)>(
                                           dlsym(engine, "FlutterEngineGetProcAddresses"));
  g_engine.struct_size = sizeof(FlutterEngineProcTable);
  if (get_procs == nullptr || get_procs(&g_engine) != kSuccess) {
    Log(6, "no Flutter embedder engine at %s: %s", engine_path.c_str(), engine == nullptr ? dlerror() : "no proc table");
    return JNI_ERR;
  }
  g_icu_path = dir + "/icudtl.dat";
  if (void* loader = dlopen("libelfloader.so", RTLD_NOW | RTLD_NOLOAD)) {
    if (!OpenThroughLoader(loader, engine, dir)) {
      Log(5, "Dart cannot open the APK's libraries: the engine does not call dlopen as this shim expects");
    }
  }

  if (getenv("FLUTTER_HOST_LINUX") == nullptr && !PatchOperatingSystem()) {
    Log(5, "Platform.operatingSystem stays \"linux\": its native is not the shape this patches");
  }
  // Debug builds run with asserts, where the framework's defaultTargetPlatform takes android
  // from FLUTTER_TEST even when the patch above did not apply.
  setenv("FLUTTER_TEST", "android", 0);
  Log(4, "registered %d FlutterJNI natives; engine %s", registered, engine_path.c_str());
  return JNI_VERSION_1_6;
}
