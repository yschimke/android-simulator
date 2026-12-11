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
 * - strerror_r: bionic's is the POSIX one; glibc's of that name is the GNU one;
 * - struct addrinfo: bionic's has ai_canonname before ai_addr, glibc's after;
 * - sem_t: 16 bytes in bionic (a count, then reserved), 32 in glibc (sem_init would overrun it).
 *
 * Calls to glibc's own go through `host`, looked up in libc.so.6 itself: a call by name here
 * would reach this library's definition.
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <netdb.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/select.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <sys/ucontext.h>
#include <linux/futex.h>
#include <limits.h>
#include <link.h>
#include <time.h>
#include <stdint.h>
#include <unistd.h>
#include <wchar.h>

#include "report.h"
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

/*
 * dlopen: bionic binds every library now and takes a mode with neither RTLD_LAZY nor RTLD_NOW
 * (RTLD_LOCAL alone, which is 0), where glibc refuses it as invalid. Wwise asks for libaaudio.so
 * that way, and on a refusal goes on with no audio output. Its other flags are glibc's.
 */
/*
 * ANDROID_SIMULATOR_TRACE=dlopen prints every dlopen through this libc, with the flags asked for
 * and whether it got a handle: which optional libraries an engine probes for, and which it goes on
 * without (docs/design/SIMULATOR_TRIAGE.md). The stand-in's own lookups of the host's libc.so.6
 * show too.
 */
static void trace_dlopen(const char* name, int flags, void* handle) {
  static int tracing = -1;
  if (tracing < 0) {
    const char* trace = getenv("ANDROID_SIMULATOR_TRACE");
    tracing = trace != NULL && strstr(trace, "dlopen") != NULL;
  }
  if (!tracing) return;
  char line[600];
  int n = snprintf(line, sizeof line, "android-simulator: trace: dlopen(%s, 0x%x) = %s\n",
                   name ? name : "NULL", flags, handle ? "loaded" : "failed");
  if (n > 0) {
    ssize_t ignored = write(2, line, (size_t)n < sizeof line ? (size_t)n : sizeof line - 1);
    (void)ignored;
  }
}

typedef void* (*dlopen_fn)(const char*, int);
void* bionic_dlopen(const char* name, int flags) EXPORT(dlopen);
void* bionic_dlopen(const char* name, int flags) {
  static dlopen_fn real;
  if (!real) real = (dlopen_fn)dlvsym(RTLD_DEFAULT, "dlopen", "GLIBC_2.34");
  if (!real) real = (dlopen_fn)dlvsym(RTLD_DEFAULT, "dlopen", "GLIBC_2.2.5");
  int asked = flags;
  if (!(flags & (RTLD_LAZY | RTLD_NOW))) flags |= RTLD_NOW;
  void* handle = real(name, flags);
  trace_dlopen(name, asked, handle);
  if (handle || (flags & RTLD_NOLOAD)) return handle;
  /* Reported, then asked again: the report read dlerror, and the app's own dlerror reads it next. */
  const char* error = dlerror();
  report_error("simulator", "dlopen", "%s", error ? error : name ? name : "(null)");
  return real(name, flags);
}

/* errno */

int* bionic___errno(void) EXPORT(__errno);
int* bionic___errno(void) { return __errno_location(); }

/*
 * ctype: bionic's macros index _ctype_ (OpenBSD's table, 1 + 256 entries for EOF and each byte) with
 * its own classes (_U 0x01 upper, _L 0x02 lower, _N 0x04 digit, _S 0x08 space, _P 0x10 punct, _C 0x20
 * control, _X 0x40 hex, _B 0x80 blank); glibc has no such table. Bytes past 127 are in none.
 */
const char bionic__ctype_[1 + 256] EXPORT(_ctype_) = {
    0x00, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x28, 0x28, 0x28, 0x28, 0x28, 0x20,
    0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20, 0x20,
    0x20, 0x88, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10, 0x10,
    0x10, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04, 0x04, 0x10, 0x10, 0x10, 0x10, 0x10,
    0x10, 0x10, 0x41, 0x41, 0x41, 0x41, 0x41, 0x41, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01,
    0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x01, 0x10, 0x10, 0x10, 0x10,
    0x10, 0x10, 0x42, 0x42, 0x42, 0x42, 0x42, 0x42, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02,
    0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x02, 0x10, 0x10, 0x10, 0x10,
    0x20,
};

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

char* bionic___strncpy_chk2(char* d, const char* s, size_t n, size_t dlen, size_t slen) EXPORT(__strncpy_chk2);
char* bionic___strncpy_chk2(char* d, const char* s, size_t n, size_t dlen, size_t slen) {
  (void)dlen;
  (void)slen;
  return strncpy(d, s, n);
}

/* fd_set is 1024 bits in both. */
void bionic___FD_SET_chk(int fd, fd_set* set, size_t len) EXPORT(__FD_SET_chk);
void bionic___FD_SET_chk(int fd, fd_set* set, size_t len) { (void)len; FD_SET(fd, set); }

void bionic___FD_CLR_chk(int fd, fd_set* set, size_t len) EXPORT(__FD_CLR_chk);
void bionic___FD_CLR_chk(int fd, fd_set* set, size_t len) { (void)len; FD_CLR(fd, set); }

int bionic___FD_ISSET_chk(int fd, const fd_set* set, size_t len) EXPORT(__FD_ISSET_chk);
int bionic___FD_ISSET_chk(int fd, const fd_set* set, size_t len) { (void)len; return FD_ISSET(fd, set); }

/*
 * The stack protector's canary, which older NDK x86_64 code reads from here rather than from
 * %fs:0x28. A fixed value: every frame stores and checks the same one.
 */
uintptr_t bionic___stack_chk_guard EXPORT(__stack_chk_guard) = 0x2a5f8c3e91d7b604UL;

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

void* bionic___system_property_find(const char* name) EXPORT(__system_property_find);
void* bionic___system_property_find(const char* name) {
  (void)name;
  return NULL;
}

int bionic___system_property_read(const void* pi, char* name, char* value)
    EXPORT(__system_property_read);
int bionic___system_property_read(const void* pi, char* name, char* value) {
  (void)pi;
  if (name) name[0] = 0;
  if (value) value[0] = 0;
  return 0;
}

/* An app may not set properties (Unity tries): refused, as the property service refuses it. */
int bionic___system_property_set(const char* name, const char* value) EXPORT(__system_property_set);
int bionic___system_property_set(const char* name, const char* value) {
  (void)name;
  (void)value;
  return -1;
}

mode_t bionic___umask_chk(mode_t mode) EXPORT(__umask_chk);
mode_t bionic___umask_chk(mode_t mode) { return umask(mode); }

/*
 * pthread_cleanup_push/pop, which bionic's <pthread.h> makes calls (glibc's are macros over a
 * different structure). Android has no pthread cancellation, so a handler runs when pop asks, or
 * when the thread calls pthread_exit with it still pushed (this pthread_exit, below).
 */
struct bionic_cleanup {
  struct bionic_cleanup* prev;
  void (*routine)(void*);
  void* arg;
};
static __thread struct bionic_cleanup* cleanups;

void bionic___pthread_cleanup_push(struct bionic_cleanup* c, void (*routine)(void*), void* arg)
    EXPORT(__pthread_cleanup_push);
void bionic___pthread_cleanup_push(struct bionic_cleanup* c, void (*routine)(void*), void* arg) {
  c->routine = routine;
  c->arg = arg;
  c->prev = cleanups;
  cleanups = c;
}

void bionic___pthread_cleanup_pop(struct bionic_cleanup* c, int execute) EXPORT(__pthread_cleanup_pop);
void bionic___pthread_cleanup_pop(struct bionic_cleanup* c, int execute) {
  cleanups = c->prev;
  if (execute) c->routine(c->arg);
}

/* pthread_exit: the handlers still pushed run, newest first, then glibc's. */
void bionic_pthread_exit(void* value) EXPORT(pthread_exit);
void bionic_pthread_exit(void* value) {
  while (cleanups) {
    struct bionic_cleanup* c = cleanups;
    cleanups = c->prev;
    c->routine(c->arg);
  }
  typedef void (*Exit)(void*) __attribute__((noreturn));
  static Exit glibcExit;
  if (glibcExit == NULL) glibcExit = (Exit)dlsym(RTLD_NEXT, "pthread_exit");
  glibcExit(value);
}

/*
 * C++ static initialization guards, which bionic's libc has (at LIBC_O) and glibc leaves to the C++
 * runtime, which this process may not have loaded. Byte 0 is the compiler's "done" flag, byte 1
 * "under way"; one lock and condition serve every guard, as in libstdc++.
 */
static pthread_mutex_t guard_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t guard_done = PTHREAD_COND_INITIALIZER;

int bionic___cxa_guard_acquire(uint64_t* guard) EXPORT(__cxa_guard_acquire);
int bionic___cxa_guard_acquire(uint64_t* guard) {
  volatile uint8_t* g = (volatile uint8_t*)guard;
  if (__atomic_load_n(&g[0], __ATOMIC_ACQUIRE)) return 0;
  pthread_mutex_lock(&guard_lock);
  while (g[1]) pthread_cond_wait(&guard_done, &guard_lock);
  int run = !g[0];
  if (run) g[1] = 1;
  pthread_mutex_unlock(&guard_lock);
  return run;
}

void bionic___cxa_guard_release(uint64_t* guard) EXPORT(__cxa_guard_release);
void bionic___cxa_guard_release(uint64_t* guard) {
  volatile uint8_t* g = (volatile uint8_t*)guard;
  pthread_mutex_lock(&guard_lock);
  g[1] = 0;
  __atomic_store_n(&g[0], 1, __ATOMIC_RELEASE);
  pthread_cond_broadcast(&guard_done);
  pthread_mutex_unlock(&guard_lock);
}

void bionic___cxa_guard_abort(uint64_t* guard) EXPORT(__cxa_guard_abort);
void bionic___cxa_guard_abort(uint64_t* guard) {
  volatile uint8_t* g = (volatile uint8_t*)guard;
  pthread_mutex_lock(&guard_lock);
  g[1] = 0;
  pthread_cond_broadcast(&guard_done);
  pthread_mutex_unlock(&guard_lock);
}

/*
 * glibc binds an import with no version to a symbol's oldest one, and for these that is an older
 * implementation than the one a glibc program gets: pthread_cond_* at GLIBC_2.2.5 are the
 * LinuxThreads-compatible ones, which reject a condattr with a clock (CLOCK_MONOTONIC, as WebRTC
 * and Abseil set); realpath at GLIBC_2.2.5 rejects a NULL buffer; pthread_kill at GLIBC_2.2.5
 * predates its ESRCH handling. Each forwards to the current version (dlsym's).
 */
int bionic_pthread_cond_init(pthread_cond_t* c, const pthread_condattr_t* a) EXPORT(pthread_cond_init);
int bionic_pthread_cond_init(pthread_cond_t* c, const pthread_condattr_t* a) {
  return HOST(int (*)(pthread_cond_t*, const pthread_condattr_t*), pthread_cond_init)(c, a);
}

int bionic_pthread_cond_destroy(pthread_cond_t* c) EXPORT(pthread_cond_destroy);
int bionic_pthread_cond_destroy(pthread_cond_t* c) {
  return HOST(int (*)(pthread_cond_t*), pthread_cond_destroy)(c);
}

int bionic_pthread_cond_signal(pthread_cond_t* c) EXPORT(pthread_cond_signal);
int bionic_pthread_cond_signal(pthread_cond_t* c) {
  return HOST(int (*)(pthread_cond_t*), pthread_cond_signal)(c);
}

int bionic_pthread_cond_broadcast(pthread_cond_t* c) EXPORT(pthread_cond_broadcast);
int bionic_pthread_cond_broadcast(pthread_cond_t* c) {
  return HOST(int (*)(pthread_cond_t*), pthread_cond_broadcast)(c);
}

int bionic_pthread_cond_wait(pthread_cond_t* c, pthread_mutex_t* m) EXPORT(pthread_cond_wait);
int bionic_pthread_cond_wait(pthread_cond_t* c, pthread_mutex_t* m) {
  return HOST(int (*)(pthread_cond_t*, pthread_mutex_t*), pthread_cond_wait)(c, m);
}

int bionic_pthread_cond_timedwait(pthread_cond_t* c, pthread_mutex_t* m, const struct timespec* t)
    EXPORT(pthread_cond_timedwait);
int bionic_pthread_cond_timedwait(pthread_cond_t* c, pthread_mutex_t* m, const struct timespec* t) {
  typedef int (*fn)(pthread_cond_t*, pthread_mutex_t*, const struct timespec*);
  return HOST(fn, pthread_cond_timedwait)(c, m, t);
}

int bionic_pthread_kill(pthread_t t, int s) EXPORT(pthread_kill);
int bionic_pthread_kill(pthread_t t, int s) { return HOST(int (*)(pthread_t, int), pthread_kill)(t, s); }

char* bionic_realpath(const char* path, char* resolved) EXPORT(realpath);
char* bionic_realpath(const char* path, char* resolved) {
  return HOST(char* (*)(const char*, char*), realpath)(path, resolved);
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

/*
 * Fault signals the JVM raises itself and must see first, as ART's do on Android through its
 * sigchain: HotSpot's safepoint polls, implicit null checks and stack banging fault on purpose, in
 * its JIT code, interpreter and stubs. An app's crash handler (Unity installs one for SIGSEGV)
 * would otherwise replace HotSpot's and take a safepoint poll on any thread running Java code for
 * a crash. So the first time an app sets one of these, the JVM's handler stays installed behind a
 * trampoline that sends a fault in the JVM's code (anonymous JIT code, or a library under the
 * JDK's lib directory) to the JVM and every other one to the app's handler, and the app sees and
 * replaces only its own registration. Its first "previous" action is the JVM's, so an app handler
 * that forwards a crash it has reported still ends in the JVM's error report.
 */
static int jvm_fault_signal(int s) { return s == SIGSEGV || s == SIGBUS || s == SIGILL || s == SIGFPE; }

static struct sigaction jvm_action[NSIG];
static volatile int chained[NSIG];

/*
 * The app's registration for each chained signal, read by the trampoline without a lock: each one
 * is written once into a slot of its own and then published by pointer, so a reader copying it
 * never sees half of one registration and half of another. Slots come from a ring per signal
 * rather than malloc, which a handler's own sigaction must not call. A signal's published slot is
 * always the newest in its own ring, so no registration overwrites it, and an older one is reused
 * only after 31 newer registrations of the same signal, long after a reader has copied it.
 */
enum { SLOTS = 32 };
static struct sigaction action_slots[4][SLOTS];
static unsigned next_slot[4];
static struct sigaction* app_actions[NSIG];
static struct sigaction default_action; /* SIG_DFL, no flags, empty mask */

static int fault_index(int s) { return s == SIGSEGV ? 0 : s == SIGBUS ? 1 : s == SIGILL ? 2 : 3; }

static const struct sigaction* app_action(int s) { return __atomic_load_n(&app_actions[s], __ATOMIC_ACQUIRE); }

/* Publishes a copy of a as the app's registration for s, one of jvm_fault_signal's. Under chain_lock. */
static void set_app_action(int s, const struct sigaction* a) {
  int i = fault_index(s);
  struct sigaction* slot = &action_slots[i][next_slot[i]++ % SLOTS];
  *slot = *a;
  __atomic_store_n(&app_actions[s], slot, __ATOMIC_RELEASE);
}

/*
 * glibc's sigaction and pthread_sigmask, resolved before any handler needs them: host() calls
 * dlsym, which takes the loader's lock, and in this library a plain call reaches the bionic
 * wrapper (RTLD_DEEPBIND binds it here), which calls host().
 */
typedef int (*sigaction_fn)(int, const struct sigaction*, struct sigaction*);
typedef int (*mask_fn)(int, const sigset_t*, sigset_t*);
static sigaction_fn host_sigaction;
static mask_fn host_sigmask;

static void resolve_signal_hosts(void) {
  if (!__atomic_load_n(&host_sigmask, __ATOMIC_ACQUIRE)) {
    __atomic_store_n(&host_sigaction, HOST(sigaction_fn, sigaction), __ATOMIC_RELEASE);
    __atomic_store_n(&host_sigmask, HOST(mask_fn, pthread_sigmask), __ATOMIC_RELEASE);
  }
}
static char jdk_lib[PATH_MAX];
static size_t jdk_lib_len;

static int handler_is(const struct sigaction* a, void (*f)(int)) { return a->sa_handler == f; }


/*
 * Where a fault was, found without the loader's lock: dladdr takes it, and a fault on a thread
 * that another thread inside dlopen waits for would then never be handled. glibc's
 * _dl_find_object (2.35 and later) is lock-free and async-signal-safe; it is looked up when the
 * chain is installed, and dladdr stands in only on an older glibc. Its result is laid out here,
 * rather than taken from <dlfcn.h>, with room for the fields later versions add. The main program
 * (no name) is the java launcher, so its code counts as the JVM's.
 */
struct found_object {
  unsigned long long flags;
  void* map_start;
  void* map_end;
  struct link_map* link_map;
  void* rest[16];
};
typedef int (*find_object_fn)(void*, struct found_object*);
static find_object_fn find_object;

/*
 * What chain() needs from the loader, looked up before chain_lock is taken: dlsym and dladdr take
 * the loader's lock, and a library constructor (which holds it) may be waiting for chain_lock in
 * its own sigaction call. Each caller looks up its own copy; chain() keeps the first.
 */
struct loader_facts {
  char jdk_lib[PATH_MAX];
  size_t jdk_lib_len;
  find_object_fn find_object;
};

static void look_up_loader(struct loader_facts* facts) {
  facts->jdk_lib_len = 0;
  facts->find_object = (find_object_fn)dlsym(RTLD_DEFAULT, "_dl_find_object");
  Dl_info info;
  void* jvm = dlsym(RTLD_DEFAULT, "JNI_CreateJavaVM");
  if (!jvm || !dladdr(jvm, &info) || !info.dli_fname) return;
  const char* lib = strstr(info.dli_fname, "/lib/");
  for (const char* next = lib; next; next = strstr(next + 1, "/lib/")) lib = next;
  if (!lib || (size_t)(lib - info.dli_fname) + 5 >= sizeof facts->jdk_lib) return;
  facts->jdk_lib_len = (size_t)(lib - info.dli_fname) + 5;
  memcpy(facts->jdk_lib, info.dli_fname, facts->jdk_lib_len);
}

static int jvm_code(const void* pc) {
  const char* name;
  if (find_object) {
    struct found_object found;
    if (find_object((void*)pc, &found) != 0 || !found.link_map) return 1;
    name = found.link_map->l_name;
  } else {
    Dl_info info;
    if (!dladdr(pc, &info)) return 1;
    name = info.dli_fname;
  }
  if (!name || !name[0]) return 1;
  return jdk_lib_len && strncmp(name, jdk_lib, jdk_lib_len) == 0;
}

static void call_action(const struct sigaction* a, int s, siginfo_t* info, void* uc) {
  if (a->sa_flags & SA_SIGINFO) {
    a->sa_sigaction(s, info, uc);
  } else {
    a->sa_handler(s);
  }
}

static void fault_trampoline(int s, siginfo_t* info, void* uc) {
  const void* pc = (const void*)((ucontext_t*)uc)->uc_mcontext.gregs[REG_RIP];
  struct sigaction* app = (struct sigaction*)app_action(s);
  /*
   * A signal something sent (kill, tgkill, sigqueue: si_code <= 0) faulted nowhere, wherever it
   * interrupted the thread, so it is the app's, as ART's fault manager leaves it to the app too.
   */
  int sent = info && info->si_code <= 0;
  if (sent && handler_is(app, SIG_IGN)) return;
  if (sent && handler_is(app, SIG_DFL)) {
    /*
     * The default action, as the kernel would take it: the signal is blocked in here, so sent again
     * it is delivered as the handler returns, to the default (which ends the process).
     */
    struct sigaction dfl;
    memset(&dfl, 0, sizeof dfl);
    dfl.sa_handler = SIG_DFL;
    host_sigaction(s, &dfl, NULL);
    syscall(SYS_tgkill, getpid(), syscall(SYS_gettid), s);
    return;
  }
  if ((!sent && jvm_code(pc)) || handler_is(app, SIG_DFL) || handler_is(app, SIG_IGN)) {
    call_action(&jvm_action[s], s, info, uc);
    return;
  }
  struct sigaction run = *app;
  if (run.sa_flags & SA_RESETHAND) {
    /* One shot, as the kernel would: the app's registration goes back to the default, once. */
    __atomic_compare_exchange_n(&app_actions[s], &app, &default_action, 0, __ATOMIC_ACQ_REL,
                                __ATOMIC_ACQUIRE);
  }
  /*
   * The interrupted thread's mask, with the app's added, as the kernel builds a handler's: by the
   * word, since in this library sigaddset and friends are bionic's.
   */
  sigset_t saved;
  sigset_t mask = ((ucontext_t*)uc)->uc_sigmask;
  for (size_t i = 0; i < sizeof mask.__val / sizeof mask.__val[0]; i++) mask.__val[i] |= run.sa_mask.__val[i];
  if (!(run.sa_flags & SA_NODEFER)) mask.__val[(s - 1) / (8 * sizeof(unsigned long))] |= 1UL << ((s - 1) % (8 * sizeof(unsigned long)));
  host_sigmask(SIG_SETMASK, &mask, &saved);
  call_action(&run, s, info, uc);
  host_sigmask(SIG_SETMASK, &saved, NULL);
}

/*
 * Serializes installing the chain and the app's registrations, so two threads setting a first
 * handler at once cannot read the kernel's action after the other has put the trampoline there,
 * and save the trampoline as the JVM's. Every signal is blocked while it is held, so only its own
 * thread can come back for it (from an atfork callback that asks for an action, say), and it lets
 * that thread in again. Its owner is a thread of one process: a child forked while another thread
 * held it has no thread to let it go, so a holder from another process counts as none. A pthread
 * mutex can do neither, and atfork handlers cannot fix it in time for a child's earlier ones.
 */
static unsigned long long chain_owner; /* pid << 32 | thread number, or 0 */
static int chain_depth;
static unsigned thread_count;
static __thread unsigned thread_number;

static void lock_chain(void) {
  if (!thread_number) thread_number = __atomic_add_fetch(&thread_count, 1, __ATOMIC_RELAXED);
  unsigned long long pid = (unsigned long long)(unsigned)getpid();
  unsigned long long mine = pid << 32 | thread_number;
  for (;;) {
    unsigned long long owner = __atomic_load_n(&chain_owner, __ATOMIC_ACQUIRE);
    if (owner == mine) {
      chain_depth++;
      return;
    }
    if ((owner == 0 || owner >> 32 != pid) &&
        __atomic_compare_exchange_n(&chain_owner, &owner, mine, 0, __ATOMIC_ACQUIRE, __ATOMIC_RELAXED)) {
      chain_depth = 1;
      return;
    }
    __builtin_ia32_pause();
  }
}

static void unlock_chain(void) {
  if (--chain_depth == 0) __atomic_store_n(&chain_owner, 0ULL, __ATOMIC_RELEASE);
}

/*
 * (Re)installs the trampoline for s with the JVM's flags, except SA_RESTART, which follows the
 * app's registration while it has a handler: the kernel reads it from the installed action when a
 * signal (one sent, as a fault never interrupts a system call) cuts a blocking call short. Under
 * chain_lock.
 */
static int install_trampoline(int s) {
  const struct sigaction* app = app_action(s);
  struct sigaction trampoline = jvm_action[s];
  trampoline.sa_sigaction = fault_trampoline;
  trampoline.sa_flags = (trampoline.sa_flags | SA_SIGINFO | SA_ONSTACK) & ~SA_RESETHAND;
  if (!handler_is(app, SIG_DFL) && !handler_is(app, SIG_IGN)) {
    trampoline.sa_flags = (trampoline.sa_flags & ~SA_RESTART) | (app->sa_flags & SA_RESTART);
  }
  return host_sigaction(s, &trampoline, NULL);
}

/*
 * Puts the trampoline in front of the JVM's handler for s; 1 if s is (now) chained. Under
 * chain_lock, and so takes nothing from the loader itself: facts were looked up before it.
 */
static int chain(int s, const struct loader_facts* facts) {
  if (chained[s]) return 1;
  struct sigaction current;
  if (host_sigaction(s, NULL, &current) != 0) return 0;
  if (handler_is(&current, SIG_DFL) || handler_is(&current, SIG_IGN)) return 0;
  /* Installed by a holder this process was forked from, after it had saved the JVM's action. */
  if (current.sa_sigaction == fault_trampoline) {
    __atomic_store_n(&chained[s], 1, __ATOMIC_RELEASE);
    return 1;
  }
  if (!jdk_lib_len && facts->jdk_lib_len) {
    memcpy(jdk_lib, facts->jdk_lib, facts->jdk_lib_len);
    jdk_lib_len = facts->jdk_lib_len;
  }
  if (!find_object) find_object = facts->find_object;
  jvm_action[s] = current;
  set_app_action(s, &current);
  if (install_trampoline(s) != 0) return 0;
  __atomic_store_n(&chained[s], 1, __ATOMIC_RELEASE);
  return 1;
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
  int r = 0;
  int fault = s > 0 && s < NSIG && jvm_fault_signal(s);
  /*
   * Every signal is blocked while chain_lock is held, so no handler can run on a thread that holds
   * it: sigaction is async-signal-safe, and a handler's own call would otherwise wait on its
   * interrupted thread forever.
   */
  resolve_signal_hosts();
  static struct loader_facts none;
  struct loader_facts facts;
  int lookup = fault && !__atomic_load_n(&chained[s], __ATOMIC_ACQUIRE);
  if (lookup) look_up_loader(&facts);
  sigset_t all, saved;
  if (fault) {
    memset(&all, 0xff, sizeof all);
    host_sigmask(SIG_SETMASK, &all, &saved);
    lock_chain();
  }
  if (fault && chain(s, lookup ? &facts : &none)) {
    out = *app_action(s);
    if (act) {
      set_app_action(s, &in);
      r = install_trampoline(s);
    }
  } else {
    r = host_sigaction(s, act ? &in : NULL, old ? &out : NULL);
  }
  if (fault) {
    unlock_chain();
    host_sigmask(SIG_SETMASK, &saved, NULL);
  }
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

/*
 * Semaphores on bionic's 16-byte sem_t: its first word is the count, waited on as a futex. Android
 * has no named semaphores (sem_open fails with ENOSYS there too). A wait that a signal interrupts
 * goes back to waiting, as bionic's does for apps targeting API levels before 24 (Il2CPP's garbage
 * collector signals threads to stop them).
 */
typedef struct {
  unsigned int count;
  int reserved[3];
} bionic_sem;

static long sem_futex(unsigned int* word, int op, unsigned int value, const struct timespec* timeout,
                      unsigned int mask) {
  return syscall(SYS_futex, word, op, value, timeout, NULL, mask);
}

int bionic_sem_init(bionic_sem* sem, int pshared, unsigned int value) EXPORT(sem_init);
int bionic_sem_init(bionic_sem* sem, int pshared, unsigned int value) {
  (void)pshared;
  if (value > INT_MAX) {
    errno = EINVAL;
    return -1;
  }
  __atomic_store_n(&sem->count, value, __ATOMIC_RELEASE);
  return 0;
}

int bionic_sem_destroy(bionic_sem* sem) EXPORT(sem_destroy);
int bionic_sem_destroy(bionic_sem* sem) {
  (void)sem;
  return 0;
}

int bionic_sem_post(bionic_sem* sem) EXPORT(sem_post);
int bionic_sem_post(bionic_sem* sem) {
  __atomic_add_fetch(&sem->count, 1, __ATOMIC_RELEASE);
  sem_futex(&sem->count, FUTEX_WAKE, 1, NULL, 0);
  return 0;
}

int bionic_sem_trywait(bionic_sem* sem) EXPORT(sem_trywait);
int bionic_sem_trywait(bionic_sem* sem) {
  unsigned int count = __atomic_load_n(&sem->count, __ATOMIC_ACQUIRE);
  while (count > 0) {
    if (__atomic_compare_exchange_n(&sem->count, &count, count - 1, 1, __ATOMIC_ACQUIRE,
                                    __ATOMIC_RELAXED))
      return 0;
  }
  errno = EAGAIN;
  return -1;
}

/* Until the count can be taken, or `deadline` (CLOCK_REALTIME, absolute) passes. */
static int sem_take(bionic_sem* sem, const struct timespec* deadline) {
  for (;;) {
    if (bionic_sem_trywait(sem) == 0) return 0;
    long r = deadline ? sem_futex(&sem->count, FUTEX_WAIT_BITSET | FUTEX_CLOCK_REALTIME, 0,
                                  deadline, FUTEX_BITSET_MATCH_ANY)
                      : sem_futex(&sem->count, FUTEX_WAIT, 0, NULL, 0);
    if (r == -1 && errno == ETIMEDOUT) return -1;
    if (r == -1 && errno == EINVAL && deadline) return -1;
  }
}

int bionic_sem_wait(bionic_sem* sem) EXPORT(sem_wait);
int bionic_sem_wait(bionic_sem* sem) { return sem_take(sem, NULL); }

int bionic_sem_timedwait(bionic_sem* sem, const struct timespec* deadline) EXPORT(sem_timedwait);
int bionic_sem_timedwait(bionic_sem* sem, const struct timespec* deadline) {
  if (deadline->tv_nsec < 0 || deadline->tv_nsec >= 1000000000) {
    errno = EINVAL;
    return -1;
  }
  return sem_take(sem, deadline);
}

int bionic_sem_getvalue(bionic_sem* sem, int* value) EXPORT(sem_getvalue);
int bionic_sem_getvalue(bionic_sem* sem, int* value) {
  *value = (int)__atomic_load_n(&sem->count, __ATOMIC_ACQUIRE);
  return 0;
}

void* bionic_sem_open(const char* name, int flags, ...) EXPORT(sem_open);
void* bionic_sem_open(const char* name, int flags, ...) {
  (void)name;
  (void)flags;
  errno = ENOSYS;
  return NULL;
}

/*
 * sigsetjmp/siglongjmp, functions in bionic (glibc's sigsetjmp is a macro over __sigsetjmp). The
 * registers go where _setjmp puts them, as for setjmp; a saved mask goes in the two words of
 * bionic's jmp_buf that glibc's leaves alone, [9] the mask (bionic's sigset_t is 8 bytes, so the
 * kernel's size is used, not glibc's 128) and [10] whether there is one. Il2CPP's garbage collector
 * jumps out of a SIGSEGV handler this way, and the mask must lose SIGSEGV again when it does.
 */
void bionic_save_signal_mask(long* env) EXPORT(android_simulator_save_signal_mask);
void bionic_save_signal_mask(long* env) {
  env[10] = syscall(SYS_rt_sigprocmask, SIG_BLOCK, NULL, &env[9], 8) == 0;
}
__asm__(
    ".globl sigsetjmp\n"
    ".type sigsetjmp, @function\n"
    "sigsetjmp:\n"
    "  movq $0, 80(%rdi)\n"
    "  testl %esi, %esi\n"
    "  jz 1f\n"
    "  pushq %rdi\n"
    "  call android_simulator_save_signal_mask@PLT\n"
    "  popq %rdi\n"
    "1:\n"
    "  jmp _setjmp@PLT\n"
    ".size sigsetjmp, .-sigsetjmp\n");

void bionic_siglongjmp(long* env, int value) EXPORT(siglongjmp);
void bionic_siglongjmp(long* env, int value) {
  if (env[10]) syscall(SYS_rt_sigprocmask, SIG_SETMASK, &env[9], NULL, 8);
  longjmp((struct __jmp_buf_tag*)env, value);
}

/*
 * getaddrinfo(3): bionic's struct addrinfo has ai_canonname before ai_addr; glibc's has them the
 * other way round (same size, both pointers), so a bionic caller of glibc's reads the name where it
 * wants the address (Go's cgo resolver, in gomobile libraries, then dereferences NULL). Each list
 * glibc returns is swapped to bionic's order in place, and swapped back before glibc frees it.
 */
struct bionic_addrinfo {
  int ai_flags;
  int ai_family;
  int ai_socktype;
  int ai_protocol;
  socklen_t ai_addrlen;
  char* ai_canonname;
  struct sockaddr* ai_addr;
  struct bionic_addrinfo* ai_next;
};

_Static_assert(sizeof(struct bionic_addrinfo) == sizeof(struct addrinfo), "addrinfo size");

static void swap_addrinfo(struct addrinfo* list) {
  for (struct addrinfo* ai = list; ai; ai = ai->ai_next) {
    char* name = ai->ai_canonname;
    ai->ai_canonname = (char*)ai->ai_addr;
    ai->ai_addr = (struct sockaddr*)name;
  }
}

int bionic_getaddrinfo(const char* node, const char* service, const struct bionic_addrinfo* hints,
                       struct bionic_addrinfo** res) EXPORT(getaddrinfo);
int bionic_getaddrinfo(const char* node, const char* service, const struct bionic_addrinfo* hints,
                       struct bionic_addrinfo** res) {
  typedef int (*fn)(const char*, const char*, const struct addrinfo*, struct addrinfo**);
  struct addrinfo h, *glibc = NULL;
  if (hints) {
    memset(&h, 0, sizeof h);
    h.ai_flags = hints->ai_flags;
    h.ai_family = hints->ai_family;
    h.ai_socktype = hints->ai_socktype;
    h.ai_protocol = hints->ai_protocol;
  }
  int rc = HOST(fn, getaddrinfo)(node, service, hints ? &h : NULL, &glibc);
  if (rc != 0 && node) report_error("network", "getaddrinfo", "%s: %s", node, gai_strerror(rc));
  swap_addrinfo(glibc);
  *res = (struct bionic_addrinfo*)glibc;
  return rc;
}

void bionic_freeaddrinfo(struct bionic_addrinfo* list) EXPORT(freeaddrinfo);
void bionic_freeaddrinfo(struct bionic_addrinfo* list) {
  if (!list) return;
  swap_addrinfo((struct addrinfo*)list);
  HOST(void (*)(struct addrinfo*), freeaddrinfo)((struct addrinfo*)list);
}
