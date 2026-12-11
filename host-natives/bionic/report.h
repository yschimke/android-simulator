/*
 * The run's error report, from native code: what a stand-in refused, or failed to do, for the app
 * (source "simulator"), and the app's own error logs ("app"). Each goes to
 * android_simulator_report in libbionicloader.so, which keeps one entry per distinct error with
 * its count, prints a simulator error the first time it is seen, and hands the lot to the Java
 * side's ErrorReport (the `errors` command). docs/design/SIMULATOR_ERRORS.md has the whole report.
 *
 * libbionicloader.so makes itself global when it loads, so a lookup by name finds it from any
 * library. Without it (a stand-in loaded on its own, as the unit tests do) a simulator error is
 * printed every time, and an app's is left to the log line that already carries it.
 *
 * Header-only, static, for C and C++. It calls nothing the bionic libc.so stand-in renames: dlsym,
 * vsnprintf and write are glibc's there too.
 */
#ifndef ANDROID_SIMULATOR_REPORT_H
#define ANDROID_SIMULATOR_REPORT_H

#include <dlfcn.h>
#include <stdarg.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

typedef void (*android_simulator_report_fn)(const char* source, const char* area,
                                            const char* message);

__attribute__((format(printf, 3, 4), unused)) static void report_error(const char* source,
                                                                        const char* area,
                                                                        const char* format, ...) {
  char message[1024];
  va_list ap;
  va_start(ap, format);
  vsnprintf(message, sizeof message, format, ap);
  va_end(ap);
  android_simulator_report_fn report =
      (android_simulator_report_fn)dlsym(RTLD_DEFAULT, "android_simulator_report");
  if (report) {
    report(source, area, message);
  } else if (strcmp(source, "app") != 0) {
    char line[1200];
    int n = snprintf(line, sizeof line, "android-simulator: %s: %s\n", area, message);
    if (n > 0) {
      ssize_t ignored = write(2, line, (size_t)n < sizeof line ? (size_t)n : sizeof line - 1);
      (void)ignored;
    }
  }
}

#endif
