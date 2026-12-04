/*
 * libc.so for an APK's own (bionic) x86_64 libraries on a glibc host.
 *
 * glibc's dynamic linker loads an Android library as it is once its imports resolve. The CLI
 * (BionicLibraries) clears the bionic symbol version (LIBC) from every import that means the same in both C
 * libraries, so those bind to glibc directly; the rest keep it, and bind here, where they are
 * defined at version LIBC. Those are what bionic has and glibc lacks (__errno, __sF, the
 * fortify checks bionic adds, its system properties), and what the two lay out or number
 * differently on x86_64:
 *
 * - sigset_t: 8 bytes in bionic, 128 in glibc (sigemptyset would overrun the caller's);
 * - struct sigaction: bionic's is {flags, handler, mask, restorer};
 * - jmp_buf: 88 bytes in bionic, so setjmp must not save the signal mask after it;
 * - sysconf(3) and pathconf(3) names: numbered differently;
 * - __sF: bionic's stdin/stdout/stderr before API 23 (`stderr` is `&__sF[2]`), so every stdio
 *   function taking a FILE* maps those three to glibc's streams;
 * - strerror_r: bionic's is the POSIX one; glibc's of that name is the GNU one.
 *
 * Calls to glibc's own go through `host`, looked up in libc.so.6 itself: a call by name here
 * would reach this library's definition.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>
#include <wchar.h>

#include "sysconf_table.h"

#define EXPORT(name) __asm__(#name) __attribute__((visibility("default"), used))

static void* host(const char* name) {
  static void* libc;
  if (!libc) libc = dlopen("libc.so.6", RTLD_LAZY | RTLD_NOLOAD);
  void* f = libc ? dlsym(libc, name) : NULL;
  if (!f) {
    static const char msg[] = "bionic libc shim: glibc has no ";
    write(2, msg, sizeof msg - 1);
    write(2, name, strlen(name));
    write(2, "\n", 1);
    abort();
  }
  return f;
}
#define HOST(type, name) ((type)host(#name))

/* errno */

int* bionic___errno(void) EXPORT(__errno);
int* bionic___errno(void) { return __errno_location(); }

/* stdio: bionic's __sF[3] (sizeof(FILE) is 152 on LP64 bionic) stands for glibc's streams. */

#define BIONIC_FILE_SIZE 152
char bionic___sF[3 * BIONIC_FILE_SIZE] EXPORT(__sF) __attribute__((aligned(16)));

static FILE* F(FILE* f) {
  char* p = (char*)f;
  if (p >= bionic___sF && p < bionic___sF + sizeof bionic___sF) {
    switch ((p - bionic___sF) / BIONIC_FILE_SIZE) {
      case 0: return stdin;
      case 1: return stdout;
      default: return stderr;
    }
  }
  return f;
}

#define FILE_FN(ret, name, params, args, ...)                     \
  ret bionic_##name params EXPORT(name);                          \
  ret bionic_##name params {                                      \
    __VA_ARGS__;                                                  \
    return HOST(ret(*) params, name) args;                        \
  }

FILE_FN(int, fclose, (FILE* f), (f), f = F(f))
FILE_FN(int, ferror, (FILE* f), (f), f = F(f))
FILE_FN(int, feof, (FILE* f), (f), f = F(f))
FILE_FN(void, clearerr, (FILE* f), (f), f = F(f))
FILE_FN(int, fflush, (FILE* f), (f), f = F(f))
FILE_FN(int, fileno, (FILE* f), (f), f = F(f))
FILE_FN(int, fgetc, (FILE* f), (f), f = F(f))
FILE_FN(int, getc, (FILE* f), (f), f = F(f))
FILE_FN(char*, fgets, (char* s, int n, FILE* f), (s, n, f), f = F(f))
FILE_FN(int, fputc, (int c, FILE* f), (c, f), f = F(f))
FILE_FN(int, putc, (int c, FILE* f), (c, f), f = F(f))
FILE_FN(int, fputs, (const char* s, FILE* f), (s, f), f = F(f))
FILE_FN(int, ungetc, (int c, FILE* f), (c, f), f = F(f))
FILE_FN(wint_t, fgetwc, (FILE* f), (f), f = F(f))
FILE_FN(wint_t, getwc, (FILE* f), (f), f = F(f))
FILE_FN(wint_t, fputwc, (wchar_t c, FILE* f), (c, f), f = F(f))
FILE_FN(wint_t, putwc, (wchar_t c, FILE* f), (c, f), f = F(f))
FILE_FN(wint_t, ungetwc, (wint_t c, FILE* f), (c, f), f = F(f))
FILE_FN(int, fputws, (const wchar_t* s, FILE* f), (s, f), f = F(f))
FILE_FN(size_t, fread, (void* p, size_t s, size_t n, FILE* f), (p, s, n, f), f = F(f))
FILE_FN(size_t, fwrite, (const void* p, size_t s, size_t n, FILE* f), (p, s, n, f), f = F(f))
FILE_FN(int, fseek, (FILE* f, long o, int w), (f, o, w), f = F(f))
FILE_FN(int, fseeko, (FILE* f, off_t o, int w), (f, o, w), f = F(f))
FILE_FN(long, ftell, (FILE* f), (f), f = F(f))
FILE_FN(off_t, ftello, (FILE* f), (f), f = F(f))
FILE_FN(void, rewind, (FILE* f), (f), f = F(f))
FILE_FN(int, setvbuf, (FILE* f, char* b, int m, size_t s), (f, b, m, s), f = F(f))
FILE_FN(void, setbuf, (FILE* f, char* b), (f, b), f = F(f))
FILE_FN(void, flockfile, (FILE* f), (f), f = F(f))
FILE_FN(void, funlockfile, (FILE* f), (f), f = F(f))
FILE_FN(int, vfprintf, (FILE* f, const char* fmt, va_list ap), (f, fmt, ap), f = F(f))
FILE_FN(int, vfscanf, (FILE* f, const char* fmt, va_list ap), (f, fmt, ap), f = F(f))
FILE_FN(int, vfwprintf, (FILE* f, const wchar_t* fmt, va_list ap), (f, fmt, ap), f = F(f))

int bionic_fprintf(FILE* f, const char* fmt, ...) EXPORT(fprintf);
int bionic_fprintf(FILE* f, const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  int n = HOST(int (*)(FILE*, const char*, va_list), vfprintf)(F(f), fmt, ap);
  va_end(ap);
  return n;
}

int bionic_fscanf(FILE* f, const char* fmt, ...) EXPORT(fscanf);
int bionic_fscanf(FILE* f, const char* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  int n = HOST(int (*)(FILE*, const char*, va_list), vfscanf)(F(f), fmt, ap);
  va_end(ap);
  return n;
}

int bionic_fwprintf(FILE* f, const wchar_t* fmt, ...) EXPORT(fwprintf);
int bionic_fwprintf(FILE* f, const wchar_t* fmt, ...) {
  va_list ap;
  va_start(ap, fmt);
  int n = HOST(int (*)(FILE*, const wchar_t*, va_list), vfwprintf)(F(f), fmt, ap);
  va_end(ap);
  return n;
}

/* The fortify checks bionic has and glibc does not; the checks themselves are dropped. */

size_t bionic___fwrite_chk(const void* p, size_t s, size_t n, FILE* f, size_t len) EXPORT(__fwrite_chk);
size_t bionic___fwrite_chk(const void* p, size_t s, size_t n, FILE* f, size_t len) {
  (void)len;
  return HOST(size_t (*)(const void*, size_t, size_t, FILE*), fwrite)(p, s, n, F(f));
}

char* bionic___strchr_chk(const char* s, int c, size_t len) EXPORT(__strchr_chk);
char* bionic___strchr_chk(const char* s, int c, size_t len) { (void)len; return strchr(s, c); }

char* bionic___strrchr_chk(const char* s, int c, size_t len) EXPORT(__strrchr_chk);
char* bionic___strrchr_chk(const char* s, int c, size_t len) { (void)len; return strrchr(s, c); }

size_t bionic___strlen_chk(const char* s, size_t len) EXPORT(__strlen_chk);
size_t bionic___strlen_chk(const char* s, size_t len) { (void)len; return strlen(s); }

ssize_t bionic___write_chk(int fd, const void* p, size_t n, size_t len) EXPORT(__write_chk);
ssize_t bionic___write_chk(int fd, const void* p, size_t n, size_t len) { (void)len; return write(fd, p, n); }

/* Bionic's own. */

void bionic___assert2(const char* file, int line, const char* fn, const char* msg) EXPORT(__assert2);
void bionic___assert2(const char* file, int line, const char* fn, const char* msg) {
  bionic_fprintf(stderr, "%s:%d: %s: assertion \"%s\" failed\n", file, line, fn, msg);
  abort();
}

void bionic_android_set_abort_message(const char* msg) EXPORT(android_set_abort_message);
void bionic_android_set_abort_message(const char* msg) { bionic_fprintf(stderr, "abort message: %s\n", msg); }

/*
 * Static destructors are never registered. glibc would run them at the JVM's exit, on a thread
 * the JVM has not attached (its VM thread), and fbjni's destructors then abort the process
 * ("Unable to retrieve jni environment"). An Android app's process is killed, not exited, so its
 * libraries do not count on them.
 */
int bionic___cxa_atexit(void (*fn)(void*), void* arg, void* dso) EXPORT(__cxa_atexit);
int bionic___cxa_atexit(void (*fn)(void*), void* arg, void* dso) {
  (void)fn;
  (void)arg;
  (void)dso;
  return 0;
}

/* No system properties: every one reads as unset, as an unknown one does on a device. */
int bionic___system_property_get(const char* name, char* value) EXPORT(__system_property_get);
int bionic___system_property_get(const char* name, char* value) {
  (void)name;
  value[0] = 0;
  return 0;
}

int bionic_strerror_r(int e, char* buf, size_t len) EXPORT(strerror_r);
int bionic_strerror_r(int e, char* buf, size_t len) {
  return HOST(int (*)(int, char*, size_t), __xpg_strerror_r)(e, buf, len);
}

char* bionic___gnu_strerror_r(int e, char* buf, size_t len) EXPORT(__gnu_strerror_r);
char* bionic___gnu_strerror_r(int e, char* buf, size_t len) {
  return HOST(char* (*)(int, char*, size_t), strerror_r)(e, buf, len);
}

/* sysconf(3), pathconf(3): bionic's numbering to glibc's. */

#define SYSCONF_HOST(name) return name < 0 ? (errno = EINVAL, -1) : HOST(long (*)(int), sysconf)(name);
long bionic_sysconf(int name) EXPORT(sysconf);
long bionic_sysconf(int name) {
  switch (name) {
    BIONIC_SYSCONF_CASES(SYSCONF_HOST)
  }
  errno = EINVAL;
  return -1;
}

#define PATHCONF_HOST(name) return name < 0 ? (errno = EINVAL, -1) : HOST(long (*)(const char*, int), pathconf)(path, name);
long bionic_pathconf(const char* path, int name) EXPORT(pathconf);
long bionic_pathconf(const char* path, int name) {
  switch (name) {
    BIONIC_PATHCONF_CASES(PATHCONF_HOST)
  }
  errno = EINVAL;
  return -1;
}

#undef PATHCONF_HOST
#define PATHCONF_HOST(name) return name < 0 ? (errno = EINVAL, -1) : HOST(long (*)(int, int), fpathconf)(fd, name);
long bionic_fpathconf(int fd, int name) EXPORT(fpathconf);
long bionic_fpathconf(int fd, int name) {
  switch (name) {
    BIONIC_PATHCONF_CASES(PATHCONF_HOST)
  }
  errno = EINVAL;
  return -1;
}

/* Signals: bionic's 8-byte sigset_t, its struct sigaction. */

typedef unsigned long bionic_sigset_t;

struct bionic_sigaction {
  int sa_flags;
  void* handler; /* sa_handler or sa_sigaction */
  bionic_sigset_t sa_mask;
  void (*sa_restorer)(void);
};

/* glibc's sigset_t holds signal n at bit n-1 of its first word, as the kernel's does. */
static void to_host_set(const bionic_sigset_t* in, sigset_t* out) {
  memset(out, 0, sizeof *out);
  memcpy(out, in, sizeof *in);
}

static void from_host_set(const sigset_t* in, bionic_sigset_t* out) { memcpy(out, in, sizeof *out); }

int bionic_sigemptyset(bionic_sigset_t* set) EXPORT(sigemptyset);
int bionic_sigemptyset(bionic_sigset_t* set) { *set = 0; return 0; }

int bionic_sigfillset(bionic_sigset_t* set) EXPORT(sigfillset);
int bionic_sigfillset(bionic_sigset_t* set) { *set = ~0UL; return 0; }

static int valid_signal(int s) {
  if (s < 1 || s > 64) {
    errno = EINVAL;
    return 0;
  }
  return 1;
}

int bionic_sigaddset(bionic_sigset_t* set, int s) EXPORT(sigaddset);
int bionic_sigaddset(bionic_sigset_t* set, int s) {
  if (!valid_signal(s)) return -1;
  *set |= 1UL << (s - 1);
  return 0;
}

int bionic_sigdelset(bionic_sigset_t* set, int s) EXPORT(sigdelset);
int bionic_sigdelset(bionic_sigset_t* set, int s) {
  if (!valid_signal(s)) return -1;
  *set &= ~(1UL << (s - 1));
  return 0;
}

int bionic_sigismember(const bionic_sigset_t* set, int s) EXPORT(sigismember);
int bionic_sigismember(const bionic_sigset_t* set, int s) {
  if (!valid_signal(s)) return -1;
  return (*set >> (s - 1)) & 1;
}

static int mask_call(int how, const bionic_sigset_t* set, bionic_sigset_t* old, int thread) {
  sigset_t in, out;
  if (set) to_host_set(set, &in);
  typedef int (*mask_fn)(int, const sigset_t*, sigset_t*);
  mask_fn fn = thread ? HOST(mask_fn, pthread_sigmask) : HOST(mask_fn, sigprocmask);
  int r = fn(how, set ? &in : NULL, old ? &out : NULL);
  if (r == 0 && old) from_host_set(&out, old);
  return r;
}

int bionic_pthread_sigmask(int how, const bionic_sigset_t* set, bionic_sigset_t* old) EXPORT(pthread_sigmask);
int bionic_pthread_sigmask(int how, const bionic_sigset_t* set, bionic_sigset_t* old) {
  return mask_call(how, set, old, 1);
}

int bionic_sigprocmask(int how, const bionic_sigset_t* set, bionic_sigset_t* old) EXPORT(sigprocmask);
int bionic_sigprocmask(int how, const bionic_sigset_t* set, bionic_sigset_t* old) {
  return mask_call(how, set, old, 0);
}

int bionic_sigaction(int s, const struct bionic_sigaction* act, struct bionic_sigaction* old) EXPORT(sigaction);
int bionic_sigaction(int s, const struct bionic_sigaction* act, struct bionic_sigaction* old) {
  struct sigaction in, out;
  if (act) {
    memset(&in, 0, sizeof in);
    in.sa_handler = (void (*)(int))act->handler;
    in.sa_flags = act->sa_flags & ~0x04000000; /* SA_RESTORER: glibc supplies its own */
    to_host_set(&act->sa_mask, &in.sa_mask);
  }
  typedef int (*sigaction_fn)(int, const struct sigaction*, struct sigaction*);
  int r = HOST(sigaction_fn, sigaction)(s, act ? &in : NULL, old ? &out : NULL);
  if (r == 0 && old) {
    old->handler = (void*)out.sa_handler;
    old->sa_flags = out.sa_flags & ~0x04000000;
    old->sa_restorer = NULL;
    from_host_set(&out.sa_mask, &old->sa_mask);
  }
  return r;
}

/*
 * setjmp: glibc's saves the signal mask after the registers, past the end of bionic's 88-byte
 * jmp_buf. _setjmp saves none (and records that it did not, which longjmp reads), so it is the
 * one called, by a tail jump: setjmp must return in its caller's frame.
 */
__asm__(
    ".globl setjmp\n"
    ".type setjmp, @function\n"
    "setjmp:\n"
    "  jmp _setjmp@PLT\n"
    ".size setjmp, .-setjmp\n");
