// What Android's libc has and upstream's shim for Linux lacks, for libraries that need it to run at
// all: simulator_lookup (simulator.c) asks linux_lookup. x86_64, as this build of the loader is.
#include <errno.h>
#include <math.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/time.h>
#include <time.h>
#include <unistd.h>
#include <unwind.h>

#include "signals.h"
#include "upstream/elfloader.h"

// ---------------------------------------------------------------- signals
// Upstream only remembers a handler an app sets, as the signals are the JVM's. But a garbage
// collector that stops its threads (the Boehm collector of Unity's IL2CPP and of Mono) does so by a
// signal whose handler waits for another one, and a profiler or a timer runs on one too. So those of
// the JVM's own, and those that report a fault, stay as upstream has them, and these, which HotSpot
// has no use for (OURS, signals.h), are the host's.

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

// The host has one handler for them all, which calls the app's: it tells the thread's wait of upstream's,
// which one should end (s_sigtimedwait). Not in a variable of the thread's, whose first use may ask the
// heap for its place.
static struct { _Atomic int thread, interrupted; } waits[256];
static _Atomic int waiting;
static int start_wait(void) {
  atomic_fetch_add(&waiting, 1);
  for (int i = 0; i < 256; i++) {
    int none = 0;
    if (atomic_load(&waits[i].thread)) continue;
    if (!atomic_compare_exchange_strong(&waits[i].thread, &none, -1)) continue;
    atomic_store(&waits[i].interrupted, 0);
    atomic_store(&waits[i].thread, gettid());
    return i;
  }
  return -1;  // more at once than there is room for: this one's end is not told
}
static int end_wait(int i, int answer) {
  if (i >= 0) atomic_store(&waits[i].thread, 0);
  atomic_fetch_sub(&waiting, 1);
  return answer;
}
static _Atomic(void *) handlers[65];
static _Atomic char with_info[65];
static void run_handler(int s, siginfo_t *info, void *context) {
  if (atomic_load(&waiting)) {
    int self = gettid();
    for (int i = 0; i < 256; i++) {
      if (atomic_load(&waits[i].thread) == self) atomic_store(&waits[i].interrupted, 1);
    }
  }
  void *handler = atomic_load(&handlers[s]);
  if (atomic_load(&with_info[s])) ((void (*)(int, siginfo_t *, void *))handler)(s, info, context);
  else ((void (*)(int))handler)(s);
}

static int s_sigaction(int s, const ASigaction *a, ASigaction *old) {
  if (!ours(s)) return ((int (*)(int, const void *, void *))bionic_lookup("sigaction"))(s, a, old);
  struct sigaction host, was;
  void *handler = atomic_load(&handlers[s]);
  int info = atomic_load(&with_info[s]);
  if (a) {
    int runs_one = a->handler != (void *)SIG_DFL && a->handler != (void *)SIG_IGN;
    memset(&host, 0, sizeof host);
    host.sa_flags = a->flags & ~0x04000000;  // SA_RESTORER, which glibc sets itself
    if (runs_one) host.sa_flags |= SA_SIGINFO;
    host.sa_sigaction = runs_one ? run_handler : (void (*)(int, siginfo_t *, void *))a->handler;
    // Those that the handler must not hold back: a fault in it is the JVM's to report.
    host.sa_mask = host_set(a->mask & OURS);
  }
  if (a && host.sa_sigaction == run_handler) {
    atomic_store(&with_info[s], (a->flags & SA_SIGINFO) != 0);
    atomic_store(&handlers[s], a->handler);
  }
  if (sigaction(s, a ? &host : NULL, old ? &was : NULL)) return bionic_set_errno(errno), -1;
  if (a) atomic_fetch_or(&installed, BIT(s));
  if (old) {
    uint64_t mask;
    memcpy(&mask, &was.sa_mask, sizeof mask);
    int flags = was.sa_flags & ~0x04000000;
    if (was.sa_sigaction != run_handler) handler = (void *)was.sa_sigaction;
    else if (!info) flags &= ~SA_SIGINFO;
    *old = (ASigaction){flags, handler, mask, NULL};
  }
  return 0;
}

static void *s_signal(int s, void *handler) {
  if (!ours(s)) return ((void *(*)(int, void *))bionic_lookup("signal"))(s, handler);
  ASigaction a = {SA_RESTART, handler, 0, NULL}, old;
  return s_sigaction(s, &a, &old) ? (void *)SIG_ERR : old.handler;
}

// The thread's mask of them is the host's, which also has what a running handler holds back, and is
// what the answer says of them. Upstream keeps the rest.
static void mask_ours(int how, const uint64_t *set) {
  if (!set || how < 0 || how > 2) return;
  sigset_t given = host_set(how == SIG_SETMASK ? (host_mask() & ~OURS) | (*set & OURS) : *set & OURS);
  pthread_sigmask(how, &given, NULL);
}
static int s_pthread_sigmask(int how, const uint64_t *set, uint64_t *old) {
  uint64_t given = set ? *set : 0, was = host_mask();  // `old` may be the same one as `set`
  int r = ((int (*)(int, const uint64_t *, uint64_t *))bionic_lookup("pthread_sigmask"))(how, set, old);
  if (!r && set) mask_ours(how, &given);
  if (!r && old) *old = (*old & ~OURS) | (was & OURS);
  return r;
}
static int s_sigprocmask(int how, const uint64_t *set, uint64_t *old) {
  uint64_t given = set ? *set : 0, was = host_mask();
  int r = ((int (*)(int, const uint64_t *, uint64_t *))bionic_lookup("sigprocmask"))(how, set, old);
  if (!r && set) mask_ours(how, &given);
  if (!r && old) *old = (*old & ~OURS) | (was & OURS);
  return r;
}
static int s_sigsuspend(const uint64_t *mask) {
  sigset_t set = host_set((host_mask() & ~OURS) | (*mask & OURS));
  sigsuspend(&set);
  bionic_set_errno(EINTR);
  return -1;
}

// Sent for real once there is an action to meet. Without one, upstream's: what waits for the signal
// (sigwait, signalfd) is told of it there. With one, a wait asks the host as well (s_sigtimedwait); a
// signalfd is not told of it.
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
static int s_kill(int process, int s) {
  if (meets(s) && process == getpid()) return kill(process, s);
  return ((int (*)(int, int))bionic_lookup("kill"))(process, s);
}
static int s_sigqueue(int process, int s, uint64_t value) {
  if (meets(s) && process == getpid()) return sigqueue(process, s, (union sigval){.sival_ptr = (void *)value});
  return ((int (*)(int, int, uint64_t))bionic_lookup("sigqueue"))(process, s, value);
}
static int s_pthread_sigqueue(pthread_t thread, int s, uint64_t value) {
  if (meets(s)) return pthread_sigqueue(thread, s, (union sigval){.sival_ptr = (void *)value});
  return ((int (*)(pthread_t, int, uint64_t))bionic_lookup("pthread_sigqueue"))(thread, s, value);
}

// setjmp keeps the mask on Android, and a handler left by longjmp needs it back, or its signal stays
// blocked. glibc's _setjmp fills 68 bytes of the 88 that Android's jmp_buf has: the mask has the tenth
// word, and the last says that it is there. Assembly, as setjmp must be jumped to with its caller's stack.
enum { JUMP_MASK = 9, JUMP_HAS_MASK = 10 };
__attribute__((used)) static void keep_mask(uint64_t *jump, int keep) {
  jump[JUMP_HAS_MASK] = keep != 0;
  if (keep) s_sigprocmask(SIG_BLOCK, NULL, &jump[JUMP_MASK]);
}
int s_setjmp(void *), s_sigsetjmp(void *, int), s_plain_setjmp(void *);
__asm__(
    ".text\n"
    ".hidden s_setjmp\n.hidden s_sigsetjmp\n.hidden s_plain_setjmp\n"
    ".globl s_setjmp\n.globl s_sigsetjmp\n.globl s_plain_setjmp\n"
    ".type s_setjmp, @function\n.type s_sigsetjmp, @function\n.type s_plain_setjmp, @function\n"
    "s_plain_setjmp:\n  xorl %esi, %esi\n  jmp s_sigsetjmp\n"
    "s_setjmp:\n  movl $1, %esi\n"
    "s_sigsetjmp:\n"
    "  pushq %rdi\n"
    "  call keep_mask\n"
    "  popq %rdi\n"
    "  jmp _setjmp@PLT\n");
static void s_longjmp(uint64_t *jump, int value) {
  if (jump[JUMP_HAS_MASK]) s_sigprocmask(SIG_SETMASK, &jump[JUMP_MASK], NULL);
  _longjmp((struct __jmp_buf_tag *)jump, value);
}

static int s_sigtimedwait(const uint64_t *set, void *info, const struct timespec *timeout) {
  int (*others)(const uint64_t *, void *, const struct timespec *) = bionic_lookup("sigtimedwait");
  // The host has those of OURS that have an action, and a timer's always.
  uint64_t hosts = *set & OURS, only_hosts = hosts & atomic_load(&installed);
  if (!hosts && !atomic_load(&installed)) return others(set, info, timeout);
  if (timeout && (timeout->tv_sec < 0 || timeout->tv_nsec < 0 || timeout->tv_nsec >= 1000000000)) {
    return bionic_set_errno(EINVAL), -1;
  }
  sigset_t host = host_set(hosts);
  // One sent before its action was set waits with the others.
  int early = others(set, info, &(struct timespec){0, 0});
  if (early > 0) return early;
  if (only_hosts == *set) {
    int s = timeout ? sigtimedwait(&host, info, timeout) : sigwaitinfo(&host, info);
    return s < 0 ? bionic_set_errno(errno), -1 : s;
  }
  // Others too: in turns, 10 ms at a time. The host's wait ends for a handler, and so does this one.
  struct timespec now, end;
  clock_gettime(CLOCK_MONOTONIC, &end);
  if (timeout) end.tv_sec += timeout->tv_sec > 1000000000 ? 1000000000 : timeout->tv_sec, end.tv_nsec += timeout->tv_nsec;
  if (end.tv_nsec >= 1000000000) end.tv_sec++, end.tv_nsec -= 1000000000;
  int wait = start_wait();
  for (;;) {
    int s = hosts ? sigtimedwait(&host, info, &(struct timespec){0, 0}) : 0;
    if (s > 0) return end_wait(wait, s);
    uint64_t rest = *set & ~only_hosts;
    clock_gettime(CLOCK_MONOTONIC, &now);
    int64_t left = timeout ? (end.tv_sec - now.tv_sec) * 1000000000LL + end.tv_nsec - now.tv_nsec : INT64_MAX;
    int over = left <= 0;
    s = others(&rest, info, &(struct timespec){0, over ? 0 : left < 10000000 ? left : 10000000});
    if (s > 0 || over) return end_wait(wait, s);
    if (wait >= 0 && atomic_load(&waits[wait].interrupted)) return bionic_set_errno(EINTR), end_wait(wait, -1);
  }
}
static int s_sigwaitinfo(const uint64_t *set, void *info) {
  return s_sigtimedwait(set, info, NULL);
}
static int s_sigwait(const uint64_t *set, int *s) {
  if (!(*set & OURS) && !atomic_load(&installed)) {
    return ((int (*)(const uint64_t *, int *))bionic_lookup("sigwait"))(set, s);
  }
  int taken;
  do taken = s_sigtimedwait(set, NULL, NULL);
  while (taken < 0 && errno == EINTR);
  if (taken < 0) return errno;
  *s = taken;
  return 0;
}
static int s_sigpending(uint64_t *set) {
  int r = ((int (*)(uint64_t *))bionic_lookup("sigpending"))(set);
  sigset_t host;
  uint64_t word;
  if (r || sigpending(&host)) return r;
  memcpy(&word, &host, sizeof word);
  *set |= word & OURS;
  return 0;
}

// The system calls of these, by syscall(): upstream's, which asks its own functions (signals.c), but
// for what is the host's. 0: not one of them, and the kernel answers.
int upstream_signal_syscall(long n, long a, long b, long c, long d, long *answer);
int signal_syscall(long n, long a, long b, long c, long d, long *answer) {
  int r;
  switch (n) {
    case SYS_tkill:
    case SYS_rt_sigqueueinfo:
      if (meets((int)b)) return 0;
      break;
    case SYS_tgkill:
    case SYS_rt_tgsigqueueinfo:
      if (meets((int)c)) return 0;
      break;
    case SYS_rt_sigprocmask:
      if (d != 8 || (b && ((int)a < 0 || (int)a > 2))) return 0;
      r = s_sigprocmask((int)a, (const uint64_t *)b, (uint64_t *)c);
      return *answer = r < 0 ? -errno : r, 1;
    case SYS_rt_sigtimedwait:
      if (d != 8) return 0;
      r = s_sigtimedwait((const uint64_t *)a, (void *)b, (const struct timespec *)c);
      return *answer = r < 0 ? -errno : r, 1;
    case SYS_rt_sigpending:
      if (b != 8) return 0;
      r = s_sigpending((uint64_t *)a);
      return *answer = r < 0 ? -errno : r, 1;
  }
  return upstream_signal_syscall(n, a, b, c, d, answer);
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
// It goes back to where the thread began. glibc's own unwinds the stack to get there, and runs the C++
// destructors and handlers on the way if it can read the APK's frames (know_modules), with a context that
// their runtime cannot read. Android's runs none.
typedef struct { void *(*fn)(void *); void *arg; } Start;
static __thread jmp_buf *beginning;
static __thread void *exit_value;
static void *begin_thread(void *p) {
  Start start = *(Start *)p;
  free(p);
  jmp_buf here;
  if (_setjmp(here)) return exit_value;
  beginning = &here;
  void *value = start.fn(start.arg);
  beginning = NULL;  // the keys' destructors run after this frame
  return value;
}
static int s_pthread_create(pthread_t *thread, void *attributes, void *(*fn)(void *), void *arg) {
  Start *start = malloc(sizeof *start);
  if (!start) return EAGAIN;
  *start = (Start){fn, arg};
  int r = ((int (*)(pthread_t *, void *, void *(*)(void *), void *))bionic_lookup("pthread_create"))(
      thread, attributes, begin_thread, start);
  if (r) free(start);
  return r;
}
static void s_pthread_exit(void *value) {
  while (cleanups) {
    Cleanup *c = cleanups;
    cleanups = c->prev;
    c->routine(c->arg);
  }
  if (beginning) {
    jmp_buf *there = beginning;
    beginning = NULL;
    exit_value = value;
    _longjmp(*there, 1);
  }
  pthread_exit(value);  // a thread that is not the APK's own
}
// C11's, over these two. thrd_join takes the low half of the value.
static int s_thrd_create(pthread_t *thread, int (*fn)(void *), void *arg) {
  int r = s_pthread_create(thread, NULL, (void *(*)(void *))fn, arg);
  return !r ? 0 : r == ENOMEM ? 3 : 2;  // thrd_success, thrd_nomem, thrd_error
}
static void s_thrd_exit(int value) { s_pthread_exit((void *)(uintptr_t)value); }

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

// Those that this unwinder raised on this thread, the newest last: a cleanup may raise one of its own
// while another is on its way. The oldest is forgotten when there are more.
// One that was caught may be gone, and its place another's, so its kind is compared too.
enum { RAISED = 16 };
typedef struct { struct _Unwind_Exception *exception; uint64_t kind; void *cleanup; } Raised;
static __thread Raised raised[RAISED];
static __thread int raised_count;

static void raises(struct _Unwind_Exception *exception) {
  int n = 0;
  for (int i = 0; i < raised_count; i++) if (raised[i].exception != exception) raised[n++] = raised[i];
  if (n == RAISED) memmove(raised, raised + 1, (size_t)--n * sizeof raised[0]);
  raised[n] = (Raised){exception, exception->exception_class, (void *)exception->exception_cleanup};
  raised_count = n + 1;
}
static void s_delete_exception(struct _Unwind_Exception *exception) {
  int n = 0;
  for (int i = 0; i < raised_count; i++) if (raised[i].exception != exception) raised[n++] = raised[i];
  raised_count = n;
  _Unwind_DeleteException(exception);
}

// Whether the records from [at] on end as libgcc needs, with an empty one, within the library.
static int is_terminated(const Module *m, uintptr_t at) {
  uintptr_t end = m->base + m->size;
  uint32_t length;
  for (; at >= m->base && at + 4 <= end; at += 4 + (uint64_t)length) {
    memcpy(&length, (const void *)at, sizeof length);
    if (!length) return 1;
    if (length == 0xffffffff) return 0;  // a record of 4 GB or more
  }
  return 0;
}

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
      // libgcc's struct object, 48 bytes; kept.
      void *object = length && is_terminated(m, (uintptr_t)frames) ? calloc(1, 64) : NULL;
      if (object) __register_frame_info(frames, object);
    }
  }
  __atomic_store_n(&newest, first, __ATOMIC_RELEASE);
  pthread_mutex_unlock(&lock);
}

// A frame's personality asks about it by these, also for an exception of an unwinder that a library has
// to itself, LLVM's, whose context is an object of its own: its first word is its class's table, in that
// library. libgcc's has the place of a register there, on the stack. Of LLVM's nothing can be said, and
// with no data for the frame a personality passes it by.
static int is_foreign(struct _Unwind_Context *context) { return elf_module_for(*(void **)context) != NULL; }
#define ASKS(result, name) \
  static result s_##name(struct _Unwind_Context *c) { return is_foreign(c) ? (result)0 : _Unwind_##name(c); }
ASKS(_Unwind_Word, GetCFA)
ASKS(_Unwind_Ptr, GetIP)
ASKS(void *, GetLanguageSpecificData)
ASKS(_Unwind_Ptr, GetRegionStart)
ASKS(_Unwind_Ptr, GetDataRelBase)
ASKS(_Unwind_Ptr, GetTextRelBase)
static _Unwind_Ptr s_GetIPInfo(struct _Unwind_Context *c, int *before) {
  return is_foreign(c) ? (*before = 0) : _Unwind_GetIPInfo(c, before);
}
static _Unwind_Word s_GetGR(struct _Unwind_Context *c, int i) { return is_foreign(c) ? 0 : _Unwind_GetGR(c, i); }
static void s_SetGR(struct _Unwind_Context *c, int i, _Unwind_Word value) {
  if (!is_foreign(c)) _Unwind_SetGR(c, i, value);
}
static void s_SetIP(struct _Unwind_Context *c, _Unwind_Ptr value) {
  if (!is_foreign(c)) _Unwind_SetIP(c, value);
}

static _Unwind_Reason_Code s_raise_exception(struct _Unwind_Exception *exception) {
  know_modules();
  raises(exception);
  return _Unwind_RaiseException(exception);
}
static _Unwind_Reason_Code s_resume_or_rethrow(struct _Unwind_Exception *exception) {
  know_modules();
  raises(exception);
  return _Unwind_Resume_or_Rethrow(exception);
}
static _Unwind_Reason_Code s_backtrace(_Unwind_Trace_Fn trace, void *arg) {
  know_modules();
  return _Unwind_Backtrace(trace, arg);
}
static _Unwind_Reason_Code s_forced_unwind(struct _Unwind_Exception *exception, _Unwind_Stop_Fn stop, void *arg) {
  know_modules();
  raises(exception);
  return _Unwind_ForcedUnwind(exception, stop, arg);
}
static void *s_find_enclosing_function(void *pc) {
  know_modules();
  return _Unwind_FindEnclosingFunction(pc);
}

// _Unwind_Resume's: whether [exception] is one that this unwinder raised, and so has to go on with.
// Another one is of an unwinder that a library has to itself (simulator.c).
// Those raised after it are over by then.
int linux_raised(const void *resumed) {
  const struct _Unwind_Exception *exception = resumed;
  for (int i = raised_count; i-- > 0;) {
    if (raised[i].exception != exception) continue;
    if (raised[i].kind != exception->exception_class || raised[i].cleanup != (void *)exception->exception_cleanup) return 0;
    return raised_count = i + 1;
  }
  return 0;
}

// ---------------------------------------------------------------- the rest

// frexpl and ldexpl: Android's long double is an IEEE quad on x86_64, and the host's is the x87's.
static uintptr_t stack_chk_guard = 0x2a5f8c3e91d7b604ul;  // x86_64 code reads the thread's own instead

void *linux_lookup(const char *name) {
  static const struct { const char *name; void *function; } table[] = {
#define F(name, function) {name, (void *)function}
      F("sigaction", s_sigaction), F("sigaction64", s_sigaction), F("signal", s_signal), F("bsd_signal", s_signal),
      F("pthread_sigmask", s_pthread_sigmask), F("pthread_sigmask64", s_pthread_sigmask),
      F("sigprocmask", s_sigprocmask), F("sigprocmask64", s_sigprocmask),
      F("setjmp", s_setjmp), F("sigsetjmp", s_sigsetjmp), F("_setjmp", s_plain_setjmp),
      F("longjmp", s_longjmp), F("siglongjmp", s_longjmp), F("_longjmp", s_longjmp),
      F("sigsuspend", s_sigsuspend), F("sigsuspend64", s_sigsuspend),
      F("sigtimedwait", s_sigtimedwait), F("sigtimedwait64", s_sigtimedwait),
      F("sigwaitinfo", s_sigwaitinfo), F("sigwaitinfo64", s_sigwaitinfo),
      F("sigwait", s_sigwait), F("sigwait64", s_sigwait),
      F("sigpending", s_sigpending), F("sigpending64", s_sigpending),
      F("pthread_kill", s_pthread_kill), F("raise", s_raise), F("tgkill", s_tgkill),
      F("kill", s_kill), F("sigqueue", s_sigqueue), F("pthread_sigqueue", s_pthread_sigqueue),
      F("alarm", alarm), F("setitimer", setitimer), F("getitimer", getitimer),
      F("__pthread_cleanup_push", s_cleanup_push), F("__pthread_cleanup_pop", s_cleanup_pop),
      F("pthread_create", s_pthread_create), F("pthread_exit", s_pthread_exit),
      F("thrd_create", s_thrd_create), F("thrd_exit", s_thrd_exit), F("pthread_gettid_np", s_pthread_gettid_np),
      F("_Unwind_RaiseException", s_raise_exception), F("_Unwind_Resume_or_Rethrow", s_resume_or_rethrow),
      F("_Unwind_Backtrace", s_backtrace), F("_Unwind_ForcedUnwind", s_forced_unwind),
      F("_Unwind_FindEnclosingFunction", s_find_enclosing_function),
      F("_Unwind_DeleteException", s_delete_exception), F("_Unwind_GetCFA", s_GetCFA),
      F("_Unwind_GetDataRelBase", s_GetDataRelBase), F("_Unwind_GetTextRelBase", s_GetTextRelBase),
      F("_Unwind_GetGR", s_GetGR), F("_Unwind_SetGR", s_SetGR),
      F("_Unwind_GetIP", s_GetIP), F("_Unwind_GetIPInfo", s_GetIPInfo), F("_Unwind_SetIP", s_SetIP),
      F("_Unwind_GetLanguageSpecificData", s_GetLanguageSpecificData),
      F("_Unwind_GetRegionStart", s_GetRegionStart),
      F("frexpl", frexpf128), F("ldexpl", ldexpf128), F("__stack_chk_guard", &stack_chk_guard),
#undef F
  };
  for (size_t i = 0; i < sizeof table / sizeof table[0]; i++) {
    if (!strcmp(table[i].name, name)) return table[i].function;
  }
  return NULL;
}
