// What Android's libc has and upstream's shim for Linux lacks, for libraries that need it to run at
// all: simulator_lookup (simulator.c) asks linux_lookup. x86_64, as this build of the loader is.
#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include <unwind.h>

#include "upstream/elfloader.h"

// ---------------------------------------------------------------- signals
// Upstream only remembers a handler an app sets, as the signals are the JVM's. But a garbage
// collector that stops its threads (the Boehm collector of Unity's IL2CPP and of Mono) does so by a
// signal whose handler waits for another one, and a profiler or a timer runs on one too. So those of
// the JVM's own, and those that report a fault, stay as upstream has them, and these, which HotSpot
// has no use for, are the host's.
#define BIT(s) (1ull << ((s) - 1))
#define OURS (BIT(SIGALRM) | BIT(SIGXCPU) | BIT(SIGVTALRM) | BIT(SIGPROF) | BIT(SIGPWR) | ~0ull << 41)

typedef struct {
  int flags;
  void *handler;
  uint64_t mask;
  void *restorer;
} ASigaction;

static _Atomic uint64_t installed;  // the signals of OURS that the app has set an action for

static int ours(int s) { return s > 0 && s <= 64 && OURS & BIT(s); }

// The first word of glibc's sigset_t is the kernel's, as bionic's one word is.
static uint64_t host_mask(void) {
  sigset_t now;
  uint64_t word;
  pthread_sigmask(SIG_SETMASK, NULL, &now);
  memcpy(&word, &now, sizeof word);
  return word;
}
static sigset_t host_set(uint64_t word) {
  sigset_t set;
  sigemptyset(&set);
  memcpy(&set, &word, sizeof word);
  return set;
}

static int s_sigaction(int s, const ASigaction *a, ASigaction *old) {
  if (!ours(s)) return ((int (*)(int, const void *, void *))bionic_lookup("sigaction"))(s, a, old);
  struct sigaction host, was;
  if (a) {
    memset(&host, 0, sizeof host);
    host.sa_flags = a->flags & ~0x04000000;  // SA_RESTORER, which glibc sets itself
    host.sa_sigaction = (void (*)(int, siginfo_t *, void *))a->handler;
    // Those that the handler must not hold back: a fault in it is the JVM's to report.
    host.sa_mask = host_set(a->mask & OURS);
  }
  if (sigaction(s, a ? &host : NULL, old ? &was : NULL)) return bionic_set_errno(errno), -1;
  if (a) atomic_fetch_or(&installed, BIT(s));
  if (old) {
    uint64_t mask;
    memcpy(&mask, &was.sa_mask, sizeof mask);
    *old = (ASigaction){was.sa_flags & ~0x04000000, (void *)was.sa_sigaction, mask, NULL};
  }
  return 0;
}

static void *s_signal(int s, void *handler) {
  if (!ours(s)) return ((void *(*)(int, void *))bionic_lookup("signal"))(s, handler);
  ASigaction a = {SA_RESTART, handler, 0, NULL}, old;
  return s_sigaction(s, &a, &old) ? (void *)SIG_ERR : old.handler;
}

// The thread's mask of them is the host's too. Upstream keeps the whole of it, and answers.
static void mask_ours(int how, const uint64_t *set) {
  if (!set || how < 0 || how > 2) return;
  sigset_t given = host_set(how == SIG_SETMASK ? (host_mask() & ~OURS) | (*set & OURS) : *set & OURS);
  pthread_sigmask(how, &given, NULL);
}
static int s_pthread_sigmask(int how, const uint64_t *set, uint64_t *old) {
  uint64_t given = set ? *set : 0;  // `old` may be the same one
  int r = ((int (*)(int, const uint64_t *, uint64_t *))bionic_lookup("pthread_sigmask"))(how, set, old);
  if (!r && set) mask_ours(how, &given);
  return r;
}
static int s_sigprocmask(int how, const uint64_t *set, uint64_t *old) {
  uint64_t given = set ? *set : 0;
  int r = ((int (*)(int, const uint64_t *, uint64_t *))bionic_lookup("sigprocmask"))(how, set, old);
  if (!r && set) mask_ours(how, &given);
  return r;
}
static int s_sigsuspend(const uint64_t *mask) {
  sigset_t set = host_set((host_mask() & ~OURS) | (*mask & OURS));
  sigsuspend(&set);
  bionic_set_errno(EINTR);
  return -1;
}

// Sent for real once there is an action to meet. Without one, upstream's: what waits for the signal
// (sigwait, signalfd) is told of it there.
static int meets(int s) { return ours(s) && atomic_load(&installed) & BIT(s); }
static int s_pthread_kill(pthread_t thread, int s) {
  if (meets(s)) return bionic_errno_to_android(pthread_kill(thread, s));
  return ((int (*)(pthread_t, int))bionic_lookup("pthread_kill"))(thread, s);
}
static int s_raise(int s) {
  if (meets(s)) return raise(s);
  return ((int (*)(int))bionic_lookup("raise"))(s);
}
static int s_tgkill(int process, int thread, int s) {
  if (meets(s) && process == getpid()) {
    int r = tgkill(process, thread, s);
    return r ? bionic_set_errno(errno), -1 : 0;
  }
  return ((int (*)(int, int, int))bionic_lookup("tgkill"))(process, thread, s);
}

// ---------------------------------------------------------------- threads

// pthread_cleanup_push and pop, calls in bionic's <pthread.h>. Android cannot cancel a thread, so a
// handler runs when pop says so, or when the thread ends by pthread_exit with it still pushed.
typedef struct Cleanup {
  struct Cleanup *prev;
  void (*routine)(void *);
  void *arg;
} Cleanup;
static __thread Cleanup *cleanups;

static void s_cleanup_push(Cleanup *c, void (*routine)(void *), void *arg) {
  *c = (Cleanup){cleanups, routine, arg};
  cleanups = c;
}
static void s_cleanup_pop(Cleanup *c, int execute) {
  cleanups = c->prev;
  if (execute) c->routine(c->arg);
}
static void s_pthread_exit(void *value) {
  while (cleanups) {
    Cleanup *c = cleanups;
    cleanups = c->prev;
    c->routine(c->arg);
  }
  ((void (*)(void *))bionic_lookup("pthread_exit"))(value);
}

// The kernel's number of a thread is in the name of its clock (~number << 3, and the clock's kind).
static pid_t s_pthread_gettid_np(pthread_t thread) {
  clockid_t clock;
  return pthread_getcpuclockid(thread, &clock) ? -1 : (pid_t)~(clock >> 3);
}

// ---------------------------------------------------------------- the C++ unwinder
// Android's libc has all of it, and a Rust or C++ library built without its own takes it from there.
// The host's (libgcc) knows of the libraries that glibc loaded, so before it walks the stack it is
// told where each of the APK's describes its frames.
extern void __register_frame_info(const void *frames, void *object);

static __thread struct _Unwind_Exception *raised;  // by this unwinder, on this thread

static void know_modules(void) {
  static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;
  static Module *newest;  // modules are never unloaded, and a new one goes to the front
  Module *first = elf_modules();
  if (first == __atomic_load_n(&newest, __ATOMIC_ACQUIRE)) return;
  pthread_mutex_lock(&lock);
  first = elf_modules();
  for (Module *m = first; m && m != newest; m = m->next) {
    const struct { uint32_t type, flags; uint64_t offset, vaddr, paddr, filesz, memsz, align; } *ph = m->phdr;
    for (int i = 0; ph && i < m->phnum; i++) {
      if (ph[i].type != 0x6474e550) continue;  // PT_GNU_EH_FRAME
      // Version 1, and .eh_frame's place as a distance from the field: what every linker writes.
      const uint8_t *header = (const uint8_t *)(m->base + ph[i].vaddr);
      if (header[0] != 1 || header[1] != 0x1b) continue;
      int32_t distance;
      memcpy(&distance, header + 4, sizeof distance);
      const uint8_t *frames = header + 4 + distance;
      uint32_t length;
      memcpy(&length, frames, sizeof length);
      void *object = length ? calloc(1, 64) : NULL;  // libgcc's struct object, 48 bytes; kept
      if (object) __register_frame_info(frames, object);
    }
  }
  __atomic_store_n(&newest, first, __ATOMIC_RELEASE);
  pthread_mutex_unlock(&lock);
}

static _Unwind_Reason_Code s_raise_exception(struct _Unwind_Exception *exception) {
  know_modules();
  raised = exception;
  return _Unwind_RaiseException(exception);
}
static _Unwind_Reason_Code s_resume_or_rethrow(struct _Unwind_Exception *exception) {
  know_modules();
  raised = exception;
  return _Unwind_Resume_or_Rethrow(exception);
}
static _Unwind_Reason_Code s_backtrace(_Unwind_Trace_Fn trace, void *arg) {
  know_modules();
  return _Unwind_Backtrace(trace, arg);
}
static _Unwind_Reason_Code s_forced_unwind(struct _Unwind_Exception *exception, _Unwind_Stop_Fn stop, void *arg) {
  know_modules();
  raised = exception;
  return _Unwind_ForcedUnwind(exception, stop, arg);
}
static void *s_find_enclosing_function(void *pc) {
  know_modules();
  return _Unwind_FindEnclosingFunction(pc);
}

// _Unwind_Resume's: whether [exception] is one that this unwinder raised, and so has to go on with.
// Another one is of an unwinder that a library has to itself (simulator.c).
int linux_raised(const void *exception) { return exception == raised; }

// ---------------------------------------------------------------- the rest

// frexpl and ldexpl: Android's long double is an IEEE quad on x86_64, and the host's is the x87's.
static uintptr_t stack_chk_guard = 0x2a5f8c3e91d7b604ul;  // x86_64 code reads the thread's own instead

void *linux_lookup(const char *name) {
  static const struct { const char *name; void *function; } table[] = {
#define F(name, function) {name, (void *)function}
      F("sigaction", s_sigaction), F("sigaction64", s_sigaction), F("signal", s_signal), F("bsd_signal", s_signal),
      F("pthread_sigmask", s_pthread_sigmask), F("pthread_sigmask64", s_pthread_sigmask),
      F("sigprocmask", s_sigprocmask), F("sigprocmask64", s_sigprocmask),
      F("sigsuspend", s_sigsuspend), F("sigsuspend64", s_sigsuspend),
      F("pthread_kill", s_pthread_kill), F("raise", s_raise), F("tgkill", s_tgkill),
      F("alarm", alarm), F("setitimer", setitimer), F("getitimer", getitimer),
      F("__pthread_cleanup_push", s_cleanup_push), F("__pthread_cleanup_pop", s_cleanup_pop),
      F("pthread_exit", s_pthread_exit), F("pthread_gettid_np", s_pthread_gettid_np),
      F("_Unwind_RaiseException", s_raise_exception), F("_Unwind_Resume_or_Rethrow", s_resume_or_rethrow),
      F("_Unwind_Backtrace", s_backtrace), F("_Unwind_ForcedUnwind", s_forced_unwind),
      F("_Unwind_FindEnclosingFunction", s_find_enclosing_function),
      F("_Unwind_DeleteException", _Unwind_DeleteException), F("_Unwind_GetCFA", _Unwind_GetCFA),
      F("_Unwind_GetDataRelBase", _Unwind_GetDataRelBase), F("_Unwind_GetTextRelBase", _Unwind_GetTextRelBase),
      F("_Unwind_GetGR", _Unwind_GetGR), F("_Unwind_SetGR", _Unwind_SetGR),
      F("_Unwind_GetIP", _Unwind_GetIP), F("_Unwind_GetIPInfo", _Unwind_GetIPInfo), F("_Unwind_SetIP", _Unwind_SetIP),
      F("_Unwind_GetLanguageSpecificData", _Unwind_GetLanguageSpecificData),
      F("_Unwind_GetRegionStart", _Unwind_GetRegionStart),
      F("frexpl", frexpf128), F("ldexpl", ldexpf128), F("__stack_chk_guard", &stack_chk_guard),
#undef F
  };
  for (size_t i = 0; i < sizeof table / sizeof table[0]; i++) {
    if (!strcmp(table[i].name, name)) return table[i].function;
  }
  return NULL;
}
