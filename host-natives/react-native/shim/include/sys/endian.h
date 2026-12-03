// Host shim for bionic's <sys/endian.h>, and bionic's const dirname(), which the one file that
// includes it (JniJSModulesUnbundle.cpp) relies on.
#pragma once
#include <endian.h>
#ifdef __cplusplus
#include <libgen.h>
#include <cstring>
inline char* dirname(const char* path) {
  static thread_local char buffer[4096];
  std::strncpy(buffer, path ? path : "", sizeof buffer - 1);
  buffer[sizeof buffer - 1] = '\0';
  return ::dirname(buffer);
}
#endif
