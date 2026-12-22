// What glibc has only since 2.38, for building against an older one (the released Linux build, so
// that it loads on Ubuntu 22.04): build.sh includes it in every Linux source.
#include <stddef.h>
#include <wchar.h>

#if defined(__GLIBC__) && !__GLIBC_PREREQ(2, 38)
static inline size_t compat_wcslcpy(wchar_t *to, const wchar_t *from, size_t size) {
  size_t length = wcslen(from);
  if (size) {
    size_t n = length < size ? length : size - 1;
    wmemcpy(to, from, n);
    to[n] = 0;
  }
  return length;
}
#define wcslcpy compat_wcslcpy
#endif
