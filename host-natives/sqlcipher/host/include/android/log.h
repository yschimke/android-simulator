/*
 * Host build (android-simulator's host-natives/sqlcipher): the part of the NDK's <android/log.h>
 * SQLCipher's JNI layer uses, written to stderr. Not stdout, which is the simulator's control
 * channel.
 */
#ifndef HOST_NATIVES_ANDROID_LOG_H
#define HOST_NATIVES_ANDROID_LOG_H

#include <stdarg.h>
#include <stdio.h>

#ifdef __cplusplus
extern "C" {
#endif

typedef enum android_LogPriority {
  ANDROID_LOG_UNKNOWN = 0,
  ANDROID_LOG_DEFAULT,
  ANDROID_LOG_VERBOSE,
  ANDROID_LOG_DEBUG,
  ANDROID_LOG_INFO,
  ANDROID_LOG_WARN,
  ANDROID_LOG_ERROR,
  ANDROID_LOG_FATAL,
  ANDROID_LOG_SILENT,
} android_LogPriority;

static inline char host_natives_log_level(int priority) {
  static const char levels[] = "??VDIWEFS";
  return priority >= 0 && priority <= ANDROID_LOG_SILENT ? levels[priority] : '?';
}

static inline int __android_log_vprint(int priority, const char* tag, const char* fmt, va_list ap) {
  fprintf(stderr, "%c/%s: ", host_natives_log_level(priority), tag ? tag : "");
  int n = vfprintf(stderr, fmt, ap);
  fputc('\n', stderr);
  return n;
}

static inline int __android_log_print(int priority, const char* tag, const char* fmt, ...)
    __attribute__((format(printf, 3, 4)));
static inline int __android_log_print(int priority, const char* tag, const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  int n = __android_log_vprint(priority, tag, fmt, ap);
  va_end(ap);
  return n;
}

static inline int __android_log_write(int priority, const char* tag, const char* text) {
  return fprintf(stderr, "%c/%s: %s\n", host_natives_log_level(priority), tag ? tag : "", text);
}

#ifdef __cplusplus
}
#endif

#endif
