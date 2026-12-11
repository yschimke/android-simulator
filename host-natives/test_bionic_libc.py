#!/usr/bin/env python3
"""Tests for the bionic libc stand-in (host-natives/bionic/libc.c), built with build.sh and called
as an APK's own library calls it: with bionic's struct layouts. Skipped without clang (Linux CI
has it)."""

from __future__ import annotations

import os
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent

# getaddrinfo(3) through the stand-in, as gomobile's Go resolver calls it (AI_CANONNAME, no
# service): every entry it returns must have its address where bionic's struct addrinfo has it.
# With glibc's layout handed over as is, the address is read from glibc's ai_canonname: the name
# on the first entry, NULL on the rest (status-go then dereferenced NULL).
CALLER = r"""
#include <dlfcn.h>
#include <netdb.h>
#include <stdio.h>
#include <string.h>
#include <sys/socket.h>

struct bionic_addrinfo {
  int ai_flags, ai_family, ai_socktype, ai_protocol;
  socklen_t ai_addrlen;
  char* ai_canonname;
  struct sockaddr* ai_addr;
  struct bionic_addrinfo* ai_next;
};

int main(int argc, char** argv) {
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!libc) { printf("dlopen: %s\n", dlerror()); return 2; }
  int (*gai)(const char*, const char*, const struct bionic_addrinfo*, struct bionic_addrinfo**) =
      dlsym(libc, "getaddrinfo");
  void (*fai)(struct bionic_addrinfo*) = dlsym(libc, "freeaddrinfo");
  struct bionic_addrinfo hints;
  memset(&hints, 0, sizeof hints);
  hints.ai_flags = AI_CANONNAME | AI_NUMERICHOST;
  struct bionic_addrinfo* list = NULL;
  int rc = gai("127.0.0.1", NULL, &hints, &list);
  if (rc != 0) { printf("getaddrinfo: %d\n", rc); return 3; }
  int n = 0;
  for (struct bionic_addrinfo* ai = list; ai; ai = ai->ai_next, n++) {
    if (!ai->ai_addr || ai->ai_addr->sa_family != ai->ai_family) {
      printf("entry %d: ai_addr %p is not its address\n", n, (void*)ai->ai_addr);
      return 4;
    }
  }
  printf("canonname=%s entries=%d\n", list->ai_canonname ? list->ai_canonname : "(null)", n);
  fai(list);
  return 0;
}
"""

# A library that, like an APK's own (react-native-reanimated's libreanimated.so), takes the
# unwinder's _Unwind_Resume from libc.so, loaded with every symbol bound up front by a process that
# has not loaded libgcc_s (a JVM with its C++ runtime linked in statically, such as Temurin's).
UNWIND_USER = r"""
extern void _Unwind_Resume(void*);
void* unwind_resume(void) { return (void*)&_Unwind_Resume; }
"""

LOADER = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>

int main(int argc, char** argv) {
  void* lib = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!lib) { printf("dlopen: %s\n", dlerror()); return 2; }
  void* (*resume)(void) = (void* (*)(void))dlsym(lib, "unwind_resume");
  Dl_info info;
  if (!dladdr(resume(), &info)) { printf("dladdr failed\n"); return 3; }
  printf("from=%s\n", info.dli_fname);
  return 0;
}
"""

APP_LIBRARY = r"""
void crash(void) { *(volatile int*)0 = 1; }
"""

# A crash handler an APK installs for SIGSEGV (Unity's), through the stand-in's sigaction, in a
# process whose runtime already handles SIGSEGV itself (HotSpot: safepoint polls and implicit null
# checks fault on purpose in its JIT code). As ART's sigchain does on Android, a fault in the
# runtime's code (here anonymous executable memory, as JIT code is) must still reach the runtime's
# handler, and only a fault in other code the app's. The app's first "previous" action is the
# runtime's, and setting that back hands the app its own. The app's code is a library of its own
# (APP_LIBRARY): the main program is the runtime's (the java launcher). A one-shot (SA_RESETHAND) app handler
# runs once and leaves the app's registration at the default, as the kernel's would, and a handler
# runs with the signals the faulting thread had blocked still blocked.
SIGNAL_CHAIN = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static sigjmp_buf jb;
static int runtime_hits, app_hits;
static void runtime(int s, siginfo_t* i, void* uc) { runtime_hits++; siglongjmp(jb, 1); }
static int usr1_blocked = -1;
static void app(int s, siginfo_t* i, void* uc) {
  sigset_t now;
  pthread_sigmask(SIG_SETMASK, NULL, &now);
  if (usr1_blocked < 0) usr1_blocked = sigismember(&now, SIGUSR1);
  app_hits++;
  siglongjmp(jb, 1);
}

int main(int argc, char** argv) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &a, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!libc) { printf("dlopen: %s\n", dlerror()); return 2; }
  int (*bionic_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*) =
      dlsym(libc, "sigaction");
  void* app_library = dlopen(argv[2], RTLD_NOW | RTLD_LOCAL);
  if (!app_library) { printf("dlopen: %s\n", dlerror()); return 2; }
  void (*crash)(void) = (void (*)(void))dlsym(app_library, "crash");
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0}, previous, back;
  bionic_sigaction(SIGSEGV, &mine, &previous);
  static const unsigned char load_null[] = {0x48, 0x8b, 0x04, 0x25, 0, 0, 0, 0, 0xc3};
  void* jit = mmap(NULL, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  memcpy(jit, load_null, sizeof load_null);
  if (!sigsetjmp(jb, 1)) ((void (*)(void))jit)();
  sigset_t usr1;
  sigemptyset(&usr1);
  sigaddset(&usr1, SIGUSR1);
  pthread_sigmask(SIG_BLOCK, &usr1, NULL);
  if (!sigsetjmp(jb, 1)) crash();
  pthread_sigmask(SIG_UNBLOCK, &usr1, NULL);
  bionic_sigaction(SIGSEGV, &previous, &back);
  struct bionic_sigaction once = {4 | 0x80000000 /* SA_SIGINFO | SA_RESETHAND */, (void*)app, 0, 0}, after;
  bionic_sigaction(SIGSEGV, &once, NULL);
  if (!sigsetjmp(jb, 1)) crash();
  bionic_sigaction(SIGSEGV, &previous, &after);
  printf("previous=%s runtime=%d app=%d back=%s reset=%s usr1=%s\n", previous.handler == (void*)runtime ? "runtime" : "other",
         runtime_hits, app_hits, back.handler == (void*)app ? "app" : "other",
         after.handler == (void*)0 /* SIG_DFL */ ? "default" : "kept", usr1_blocked == 1 ? "blocked" : "unblocked");
  return 0;
}
"""

# Many threads setting a first handler for the same signal at once. The trampoline must never
# become its own downstream handler: afterwards a fault in anonymous code (an undefined
# instruction, SIGILL) still reaches the runtime's handler. Each race runs in a fresh child.
SIGNAL_CHAIN_RACE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/wait.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static int (*bionic_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*);
static sigjmp_buf jb;
static volatile int runtime_hits;
static pthread_barrier_t start;
static void runtime(int s, siginfo_t* i, void* uc) { runtime_hits++; siglongjmp(jb, 1); }
static void app(int s, siginfo_t* i, void* uc) { _exit(3); }
static void* registrar(void* unused) {
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0};
  pthread_barrier_wait(&start);
  bionic_sigaction(SIGILL, &mine, NULL);
  return NULL;
}

static int race(const char* path) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGILL, &a, NULL);
  void* libc = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  if (!libc) return 2;
  bionic_sigaction = dlsym(libc, "sigaction");
  enum { THREADS = 32 };
  pthread_t threads[THREADS];
  pthread_barrier_init(&start, NULL, THREADS);
  for (int i = 0; i < THREADS; i++) pthread_create(&threads[i], NULL, registrar, NULL);
  for (int i = 0; i < THREADS; i++) pthread_join(threads[i], NULL);
  static const unsigned char ud2[] = {0x0f, 0x0b};
  void* jit = mmap(NULL, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  memcpy(jit, ud2, sizeof ud2);
  if (!sigsetjmp(jb, 1)) ((void (*)(void))jit)();
  return runtime_hits == 1 ? 0 : 4;
}

int main(int argc, char** argv) {
  int failed = 0;
  for (int i = 0; i < 40; i++) {
    pid_t child = fork();
    if (child == 0) _exit(race(argv[1]));
    int status;
    waitpid(child, &status, 0);
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) failed++;
  }
  printf("failed=%d\n", failed);
  return 0;
}
"""

# Faults in anonymous code and in an app library while another thread is inside dlopen, running a
# constructor that waits for the faulting thread: anything that takes the loader's lock (dladdr,
# dlsym) would block until the constructor gave up (here after 5 seconds); both faults must be
# handled at once. The shim is loaded with RTLD_DEEPBIND, as bionicloader.c loads it.
SLOW_CONSTRUCTOR = r"""
#include <poll.h>
#include <stdlib.h>
#include <unistd.h>
__attribute__((constructor)) static void wait_for_main(void) {
  struct pollfd p = {atoi(getenv("RELEASE_FD")), POLLIN, 0};
  poll(&p, 1, 5000);
}
"""

SIGNAL_CHAIN_LOADER_LOCK = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static sigjmp_buf jb;
static int runtime_hits, app_hits;
static void runtime(int s, siginfo_t* i, void* uc) { runtime_hits++; siglongjmp(jb, 1); }
static void app(int s, siginfo_t* i, void* uc) { app_hits++; siglongjmp(jb, 1); }
static void* load(void* path) { return dlopen(path, RTLD_NOW | RTLD_LOCAL); }
static double now(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec + t.tv_nsec / 1e9;
}

int main(int argc, char** argv) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &a, NULL);
  /* As bionicloader.c loads it. */
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
  if (!libc) { printf("dlopen: %s\n", dlerror()); return 2; }
  int (*bionic_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*) =
      dlsym(libc, "sigaction");
  void (*crash)(void) = (void (*)(void))dlsym(dlopen(argv[3], RTLD_NOW | RTLD_LOCAL), "crash");
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0};
  bionic_sigaction(SIGSEGV, &mine, NULL);
  int release[2];
  pipe(release);
  char fd[16];
  snprintf(fd, sizeof fd, "%d", release[0]);
  setenv("RELEASE_FD", fd, 1);
  pthread_t loader;
  pthread_create(&loader, NULL, load, argv[2]);
  usleep(300 * 1000);
  static const unsigned char load_null[] = {0x48, 0x8b, 0x04, 0x25, 0, 0, 0, 0, 0xc3};
  void* jit = mmap(NULL, 4096, PROT_READ | PROT_WRITE | PROT_EXEC, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
  memcpy(jit, load_null, sizeof load_null);
  double before = now();
  if (!sigsetjmp(jb, 1)) ((void (*)(void))jit)();
  if (!sigsetjmp(jb, 1)) crash();
  double handled = now() - before;
  write(release[1], "x", 1);
  pthread_join(loader, NULL);
  printf("runtime=%d app=%d prompt=%s\n", runtime_hits, app_hits, handled < 2.0 ? "yes" : "no");
  return 0;
}
"""

# A library constructor (holding the loader's lock) asking for a fault signal's action while
# another thread is installing the chain: the installer must not hold chain_lock while it asks the
# loader anything, or each waits on the other forever.
REGISTERING_CONSTRUCTOR = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <signal.h>
#include <stdlib.h>
#include <unistd.h>
struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
__attribute__((constructor)) static void register_while_loading(void) {
  int (**shim)(int, const struct bionic_sigaction*, struct bionic_sigaction*) =
      dlsym(RTLD_DEFAULT, "shim_sigaction");
  write(atoi(getenv("STARTED_FD")), "x", 1);
  usleep(300 * 1000);
  struct bionic_sigaction old;
  (*shim)(SIGBUS, NULL, &old);
}
"""

SIGNAL_CHAIN_CONSTRUCTOR = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
int (*shim_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*);
static void runtime(int s, siginfo_t* i, void* uc) {}
static void app(int s, siginfo_t* i, void* uc) {}
static void* load(void* path) { return dlopen(path, RTLD_NOW | RTLD_LOCAL); }

int main(int argc, char** argv) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGBUS, &a, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
  if (!libc) { printf("dlopen: %s\n", dlerror()); return 2; }
  shim_sigaction = dlsym(libc, "sigaction");
  /* A first, unchained call, so the shim's own host functions are already resolved. */
  struct bionic_sigaction old;
  shim_sigaction(SIGUSR2, NULL, &old);
  int started[2];
  pipe(started);
  char fd[16];
  snprintf(fd, sizeof fd, "%d", started[1]);
  setenv("STARTED_FD", fd, 1);
  pthread_t loader;
  pthread_create(&loader, NULL, load, argv[2]);
  char c;
  read(started[0], &c, 1);
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0};
  shim_sigaction(SIGBUS, &mine, NULL);
  pthread_join(loader, NULL);
  printf("registered\n");
  return 0;
}
"""

# A fault signal sent to a thread blocked in read(): whether the read restarts is the app
# registration's SA_RESTART, not the runtime's, in both directions.
SIGNAL_CHAIN_RESTART = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static void runtime(int s, siginfo_t* i, void* uc) {}
static void app(int s, siginfo_t* i, void* uc) {}
static int fds[2];
static void* reader(void* result) {
  char c;
  ssize_t n = read(fds[0], &c, 1);
  ((int*)result)[0] = (int)n;
  ((int*)result)[1] = n < 0 ? errno : 0;
  return NULL;
}

/* In a child of its own, since the chain is installed once per process. */
static const char* attempt(const char* shim, int runtime_flags, int app_flags) {
  int out[2];
  pipe(out);
  if (fork() == 0) {
    struct sigaction a;
    memset(&a, 0, sizeof a);
    a.sa_sigaction = runtime;
    a.sa_flags = SA_SIGINFO | runtime_flags;
    sigaction(SIGSEGV, &a, NULL);
    void* libc = dlopen(shim, RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
    int (*bionic_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*) =
        dlsym(libc, "sigaction");
    struct bionic_sigaction mine = {4 /* SA_SIGINFO */ | app_flags, (void*)app, 0, 0};
    bionic_sigaction(SIGSEGV, &mine, NULL);
    pipe(fds);
    int result[2] = {0, 0};
    pthread_t t;
    pthread_create(&t, NULL, reader, result);
    usleep(200 * 1000);
    pthread_kill(t, SIGSEGV);
    usleep(300 * 1000);
    write(fds[1], "x", 1);
    pthread_join(t, NULL);
    const char* r = result[0] == 1 ? "restarted" : result[1] == EINTR ? "interrupted" : "other";
    write(out[1], r, strlen(r));
    _exit(0);
  }
  close(out[1]);
  static char buf[2][32];
  static int which;
  char* b = buf[which++ % 2];
  ssize_t n = read(out[0], b, 31);
  b[n > 0 ? n : 0] = 0;
  wait(NULL);
  return b;
}

int main(int argc, char** argv) {
  const char* a = attempt(argv[1], SA_RESTART, 0);
  const char* b = attempt(argv[1], 0, SA_RESTART);
  printf("app-without=%s app-with=%s\n", a, b);
  return 0;
}
"""

# Forks while another thread keeps asking for a chained action (and so keeps taking the chain's
# lock): each child must be able to ask too, rather than wait on a lock no thread of it holds.
SIGNAL_CHAIN_FORK = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static int (*shim)(int, const struct bionic_sigaction*, struct bionic_sigaction*);
static volatile int stop;
static void runtime(int s, siginfo_t* i, void* uc) {}
static void app(int s, siginfo_t* i, void* uc) {}
static void* ask(void* unused) {
  struct bionic_sigaction old;
  while (!stop) shim(SIGSEGV, NULL, &old);
  return NULL;
}

int main(int argc, char** argv) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &a, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
  shim = dlsym(libc, "sigaction");
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0};
  shim(SIGSEGV, &mine, NULL);
  pthread_t t;
  pthread_create(&t, NULL, ask, NULL);
  int hung = 0;
  for (int i = 0; i < 200; i++) {
    pid_t child = fork();
    if (child == 0) {
      struct bionic_sigaction old;
      shim(SIGSEGV, NULL, &old);
      _exit(0);
    }
    int status, done = 0;
    for (int waited = 0; waited < 200 && !done; waited++) {
      if (waitpid(child, &status, WNOHANG) == child) done = 1;
      else usleep(10 * 1000);
    }
    if (!done) {
      hung++;
      kill(child, SIGKILL);
      waitpid(child, &status, 0);
    }
  }
  stop = 1;
  pthread_join(t, NULL);
  printf("hung=%d\n", hung);
  return 0;
}
"""

# atfork callbacks, registered before the shim was loaded, that ask for a chained action in the
# parent before and after fork and in the child, while another thread keeps asking too.
SIGNAL_CHAIN_ATFORK = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static int (*shim)(int, const struct bionic_sigaction*, struct bionic_sigaction*);
static volatile int stop;
static void runtime(int s, siginfo_t* i, void* uc) {}
static void app(int s, siginfo_t* i, void* uc) {}
static void query(void) {
  struct bionic_sigaction old;
  if (shim) shim(SIGSEGV, NULL, &old);
}
static void* ask(void* unused) {
  while (!stop) query();
  return NULL;
}

int main(int argc, char** argv) {
  pthread_atfork(query, query, query);
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &a, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
  shim = dlsym(libc, "sigaction");
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0};
  shim(SIGSEGV, &mine, NULL);
  pthread_t t;
  pthread_create(&t, NULL, ask, NULL);
  int failed = 0;
  for (int i = 0; i < 100; i++) {
    pid_t child = fork();
    if (child == 0) {
      query();
      _exit(0);
    }
    int status;
    waitpid(child, &status, 0);
    if (!WIFEXITED(status) || WEXITSTATUS(status) != 0) failed++;
  }
  stop = 1;
  pthread_join(t, NULL);
  printf("forks=100 failed=%d\n", failed);
  return 0;
}
"""

# A fault signal sent (tgkill) while the thread runs the runtime's code (here the main program,
# as the java launcher is) faulted nowhere: it goes to the app's handler, not the runtime's.
SIGNAL_CHAIN_SENT = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static volatile int runtime_hits, app_hits;
static void runtime(int s, siginfo_t* i, void* uc) { runtime_hits++; }
static void app(int s, siginfo_t* i, void* uc) { app_hits++; }

int main(int argc, char** argv) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &a, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
  int (*shim)(int, const struct bionic_sigaction*, struct bionic_sigaction*) = dlsym(libc, "sigaction");
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0};
  shim(SIGSEGV, &mine, NULL);
  long pid = getpid(), tid = syscall(SYS_gettid), ret;
  /* The syscall instruction is in this program, so the signal interrupts it here. */
  __asm__ volatile("syscall"
                   : "=a"(ret)
                   : "a"((long)SYS_tgkill), "D"(pid), "S"(tid), "d"((long)SIGSEGV)
                   : "rcx", "r11", "memory");
  printf("runtime=%d app=%d\n", runtime_hits, app_hits);
  return 0;
}
"""

# A fault signal sent while the app's disposition is SIG_IGN is ignored, and while it is SIG_DFL
# takes the default action (the process ends by that signal); the runtime's handler sees neither.
SIGNAL_CHAIN_SENT_DISPOSITIONS = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/wait.h>
#include <unistd.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static void runtime(int s, siginfo_t* i, void* uc) { _exit(3); }

static const char* attempt(const char* shim_path, void* disposition) {
  pid_t child = fork();
  if (child == 0) {
    struct sigaction a;
    memset(&a, 0, sizeof a);
    a.sa_sigaction = runtime;
    a.sa_flags = SA_SIGINFO;
    sigaction(SIGSEGV, &a, NULL);
    void* libc = dlopen(shim_path, RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
    int (*shim)(int, const struct bionic_sigaction*, struct bionic_sigaction*) =
        dlsym(libc, "sigaction");
    struct bionic_sigaction mine = {0, disposition, 0, 0};
    shim(SIGSEGV, &mine, NULL);
    raise(SIGSEGV);
    _exit(0);
  }
  int status;
  waitpid(child, &status, 0);
  if (WIFEXITED(status)) return WEXITSTATUS(status) == 0 ? "ignored" : "runtime";
  return WIFSIGNALED(status) && WTERMSIG(status) == SIGSEGV ? "default" : "other";
}

int main(int argc, char** argv) {
  const char* ign = attempt(argv[1], (void*)SIG_IGN);
  const char* dfl = attempt(argv[1], (void*)SIG_DFL);
  printf("ign=%s dfl=%s\n", ign, dfl);
  return 0;
}
"""

# dlopen as bionic takes it: RTLD_LOCAL alone (0, no binding mode), which glibc refuses as invalid.
DLOPEN_MODES = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>

int main(int argc, char** argv) {
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
  void* (*bionic_dlopen)(const char*, int) = dlsym(libc, "dlopen");
  void* host = dlopen(argv[2], 0);
  void* shim = bionic_dlopen(argv[2], 0);
  printf("host=%s shim=%s crash=%s\n", host ? "opened" : "refused", shim ? "opened" : "refused",
         shim && dlsym(shim, "crash") ? "found" : "missing");
  return 0;
}
"""

# libaaudio.so's output streams keep time with no device: a callback stream's data callback asks
# for the stream's rate in frames per second, and a blocking write takes as long as its frames play.
AAUDIO_PACING = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>

typedef struct S S;
typedef struct B B;
static atomic_long frames;
static int32_t fill(S* s, void* user, void* data, int32_t n) {
  (void)s, (void)user, (void)data;
  atomic_fetch_add(&frames, n);
  return 0;
}
static double now(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return t.tv_sec + t.tv_nsec / 1e9;
}

int main(int argc, char** argv) {
  void* lib = dlopen(argv[1], RTLD_NOW);
  int32_t (*create)(B**) = dlsym(lib, "AAudio_createStreamBuilder");
  void (*callback)(B*, void*, void*) = dlsym(lib, "AAudioStreamBuilder_setDataCallback");
  void (*rate)(B*, int32_t) = dlsym(lib, "AAudioStreamBuilder_setSampleRate");
  int32_t (*open)(B*, S**) = dlsym(lib, "AAudioStreamBuilder_openStream");
  int32_t (*start)(S*) = dlsym(lib, "AAudioStream_requestStart");
  int32_t (*stop)(S*) = dlsym(lib, "AAudioStream_requestStop");
  int32_t (*close)(S*) = dlsym(lib, "AAudioStream_close");
  int32_t (*write)(S*, const void*, int32_t, int64_t) = dlsym(lib, "AAudioStream_write");
  int32_t (*state)(S*) = dlsym(lib, "AAudioStream_getState");
  int32_t (*pause)(S*) = dlsym(lib, "AAudioStream_requestPause");
  int32_t (*flush)(S*) = dlsym(lib, "AAudioStream_requestFlush");
  int64_t (*writtenCount)(S*) = dlsym(lib, "AAudioStream_getFramesWritten");
  int64_t (*readCount)(S*) = dlsym(lib, "AAudioStream_getFramesRead");
  int32_t (*xrunCount)(S*) = dlsym(lib, "AAudioStream_getXRunCount");
  int32_t (*waitFor)(S*, int32_t, int32_t*, int64_t) = dlsym(lib, "AAudioStream_waitForStateChange");

  B* b;
  S* s;
  create(&b);
  callback(b, (void*)fill, NULL);
  rate(b, 48000);
  open(b, &s);
  double t0 = now();
  start(s);
  usleep(400 * 1000);
  stop(s);
  double elapsed = now() - t0;
  long expected = (long)(48000 * elapsed);
  long got = atomic_load(&frames);
  int callbackOk = got > expected * 8 / 10 && got < expected * 12 / 10;
  int stopped = state(s) == 10;
  close(s);

  create(&b);
  rate(b, 48000);
  open(b, &s);
  start(s);
  static float silence[2 * 24000];
  t0 = now();
  int32_t written = write(s, silence, 24000, 2000000000LL);
  double took = now() - t0;
  int writeOk = written == 24000 && took > 0.4 && took < 0.7;

  /* Starved for a second, the device does not bank that time as room to write ahead into. */
  usleep(1100 * 1000);
  t0 = now();
  written = write(s, silence, 24000, 2000000000LL);
  double afterUnderrun = now() - t0;
  int underrunOk = written == 24000 && afterUnderrun > 0.4 && afterUnderrun < 0.7;
  int xruns = xrunCount(s) > 0;

  /* A timed wait for a state the stream stays out of lasts its timeout. */
  int32_t next;
  t0 = now();
  int32_t timedOut = waitFor(s, 4 /* STARTED */, &next, 200000000LL);
  double waited = now() - t0;
  int waitOk = timedOut == -885 /* AAUDIO_ERROR_TIMEOUT */ && waited > 0.15 && waited < 0.5;
  close(s);

  /* A flush, from open, paused, stopped or flushed, drops queued frames by reading past them. */
  create(&b);
  open(b, &s);
  write(s, silence, 384, 0);
  int flushOk = flush(s) == 0 && writtenCount(s) == 384 && readCount(s) == 384;
  flushOk = flushOk && flush(s) == 0;
  start(s);
  write(s, silence, 384, 0);
  pause(s);
  flushOk = flushOk && flush(s) == 0 && writtenCount(s) == 768 && readCount(s) == 768;
  start(s);
  write(s, silence, 384, 0);
  stop(s);
  flushOk = flushOk && flush(s) == 0 && writtenCount(s) == 1152 && readCount(s) == 1152;
  close(s);
  printf("flush=%s ", flushOk ? "ok" : "off");
  printf("callback=%s stopped=%s write=%s underrun=%s xrun=%s wait=%s "
         "(%ld of %ld frames; write %.3f s; after underrun %.3f s; wait %.3f s)\n",
         callbackOk ? "ok" : "off", stopped ? "yes" : "no", writeOk ? "ok" : "off",
         underrunOk ? "ok" : "off", xruns ? "counted" : "missed", waitOk ? "ok" : "off", got,
         expected, took, afterUnderrun, waited);
  return 0;
}
"""

# A signal handler that itself asks for a chained action (as sigaction may be called from one),
# interrupting a thread that is asking too: it must not wait on a lock its own thread holds.
SIGNAL_CHAIN_REENTRY = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <sys/time.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static int (*bionic_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*);
static volatile int ticks;
static void runtime(int s, siginfo_t* i, void* uc) {}
static void app(int s, siginfo_t* i, void* uc) {}
static void tick(int s) {
  struct bionic_sigaction current;
  bionic_sigaction(SIGSEGV, NULL, &current);
  ticks++;
}

int main(int argc, char** argv) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &a, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!libc) { printf("dlopen: %s\n", dlerror()); return 2; }
  bionic_sigaction = dlsym(libc, "sigaction");
  struct bionic_sigaction mine = {4 /* SA_SIGINFO */, (void*)app, 0, 0}, current;
  bionic_sigaction(SIGSEGV, &mine, NULL);
  signal(SIGALRM, tick);
  struct itimerval every = {{0, 50}, {0, 50}};
  setitimer(ITIMER_REAL, &every, NULL);
  for (long i = 0; i < 2000000 && ticks < 200; i++) bionic_sigaction(SIGSEGV, NULL, &current);
  printf("ticks=%d\n", ticks);
  return 0;
}
"""

# One thread swapping the app's handler between two registrations with different masks while
# another faults in an app library over and over: every handler must run with its own
# registration's mask, never one registration's handler with the other's mask.
SIGNAL_CHAIN_SNAPSHOT = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static int (*bionic_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*);
static __thread sigjmp_buf jb;
static volatile int done;
static long calls, mismatched;
static int usr1_blocked(void) {
  sigset_t now;
  pthread_sigmask(SIG_SETMASK, NULL, &now);
  return sigismember(&now, SIGUSR1);
}
static void blocking(int s, siginfo_t* i, void* uc) { calls++; if (!usr1_blocked()) mismatched++; siglongjmp(jb, 1); }
static void open_(int s, siginfo_t* i, void* uc) { calls++; if (usr1_blocked()) mismatched++; siglongjmp(jb, 1); }
static void runtime(int s, siginfo_t* i, void* uc) { siglongjmp(jb, 1); }
static void* swapper(void* unused) {
  struct bionic_sigaction a = {4 /* SA_SIGINFO */, (void*)blocking, 1UL << (SIGUSR1 - 1), 0};
  struct bionic_sigaction b = {4 /* SA_SIGINFO */, (void*)open_, 0, 0};
  while (!done) {
    bionic_sigaction(SIGSEGV, &a, NULL);
    bionic_sigaction(SIGSEGV, &b, NULL);
  }
  return NULL;
}

int main(int argc, char** argv) {
  struct sigaction r;
  memset(&r, 0, sizeof r);
  r.sa_sigaction = runtime;
  r.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &r, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL | RTLD_DEEPBIND);
  if (!libc) { printf("dlopen: %s\n", dlerror()); return 2; }
  bionic_sigaction = dlsym(libc, "sigaction");
  void (*crash)(void) = (void (*)(void))dlsym(dlopen(argv[2], RTLD_NOW | RTLD_LOCAL), "crash");
  struct bionic_sigaction b = {4, (void*)open_, 0, 0};
  bionic_sigaction(SIGSEGV, &b, NULL);
  pthread_t t;
  pthread_create(&t, NULL, swapper, NULL);
  for (int i = 0; i < 100000; i++) {
    if (!sigsetjmp(jb, 1)) crash();
  }
  done = 1;
  pthread_join(t, NULL);
  printf("calls=%ld mismatched=%ld\n", calls, mismatched);
  return 0;
}
"""

# Many registrations of one chained signal must leave another's alone.
SIGNAL_CHAIN_SEPARATE = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>

struct bionic_sigaction { int flags; void* handler; unsigned long mask; void* restorer; };
static void runtime(int s, siginfo_t* i, void* uc) {}
static void segv(int s, siginfo_t* i, void* uc) {}
static void bus(int s, siginfo_t* i, void* uc) {}

int main(int argc, char** argv) {
  struct sigaction a;
  memset(&a, 0, sizeof a);
  a.sa_sigaction = runtime;
  a.sa_flags = SA_SIGINFO;
  sigaction(SIGSEGV, &a, NULL);
  sigaction(SIGBUS, &a, NULL);
  void* libc = dlopen(argv[1], RTLD_NOW | RTLD_LOCAL);
  if (!libc) { printf("dlopen: %s\n", dlerror()); return 2; }
  int (*bionic_sigaction)(int, const struct bionic_sigaction*, struct bionic_sigaction*) =
      dlsym(libc, "sigaction");
  struct bionic_sigaction s1 = {4, (void*)segv, 0, 0}, b1 = {4, (void*)bus, 0, 0}, now;
  bionic_sigaction(SIGSEGV, &s1, NULL);
  for (int i = 0; i < 1000; i++) bionic_sigaction(SIGBUS, &b1, NULL);
  bionic_sigaction(SIGSEGV, NULL, &now);
  printf("segv=%s\n", now.handler == (void*)segv ? "kept" : "overwritten");
  return 0;
}
"""


# The run's error report from native code (report.h, bionicloader.c): libbionicloader.so, loaded
# first and local as the JVM loads it, makes itself global; each stand-in's refusal and each app
# error log is one entry with a count, a simulator error printed once; a dlopen probe
# (RTLD_NOLOAD) and a warning are not errors; a failed dlopen leaves dlerror for the app.
ERROR_REPORT = r"""
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int main(int argc, char** argv) {
  const char* dir = argv[1];
  char path[4096];
  snprintf(path, sizeof path, "%s/libbionicloader.so", dir);
  if (!dlopen(path, RTLD_NOW | RTLD_LOCAL)) { printf("loader: %s\n", dlerror()); return 1; }
  int global = dlsym(RTLD_DEFAULT, "android_simulator_report") != NULL;

  snprintf(path, sizeof path, "%s/libc.so", dir);
  void* libc = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  void* (*shimDlopen)(const char*, int) = dlsym(libc, "dlopen");
  int (*shimGetaddrinfo)(const char*, const char*, const void*, void**) = dlsym(libc, "getaddrinfo");
  void* none = shimDlopen("libnope.so", 0);
  const char* kept = dlerror();
  int dlerrorKept = none == NULL && kept && strstr(kept, "libnope.so");
  shimDlopen("libnope.so", 0);
  shimDlopen("libnope.so", RTLD_NOW | RTLD_NOLOAD); /* a probe, not an error */
  void* res = NULL;
  /* Bionic's addrinfo starts with ai_flags; AI_NUMERICHOST (4) fails a name without any DNS. */
  long long hints[8] = {0};
  *(int*)hints = 4;
  shimGetaddrinfo("no-such-host.invalid", "443", hints, &res);

  snprintf(path, sizeof path, "%s/liblog.so", dir);
  void* liblog = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  if (!liblog) { printf("liblog: %s\n", dlerror()); return 1; }
  int (*logPrint)(int, const char*, const char*, ...) = dlsym(liblog, "__android_log_print");
  logPrint(6, "Probe", "bad thing %d", 7);
  logPrint(6, "Probe", "bad thing %d", 7);
  logPrint(5, "Probe", "only a warning");

  snprintf(path, sizeof path, "%s/libOpenSLES.so", dir);
  void* sl = dlopen(path, RTLD_NOW | RTLD_LOCAL);
  unsigned (*create)(void**, unsigned, const void*, unsigned, const void*, const void*) =
      dlsym(sl, "slCreateEngine");
  void* engine;
  create(&engine, 0, NULL, 0, NULL, NULL);

  char* (*errors)(void) = dlsym(RTLD_DEFAULT, "android_simulator_errors");
  char* text = errors();
  printf("global=%s dlerror=%s\n%s", global ? "yes" : "no", dlerrorKept ? "kept" : "lost", text);
  free(text);

  /* A clear empties the report: the same error again is a first sighting, printed again. */
  void (*clear)(void) = dlsym(RTLD_DEFAULT, "android_simulator_errors_clear");
  clear();
  shimDlopen("libnope.so", 0);
  text = errors();
  printf("after clear:\n%s", text);
  free(text);
  return 0;
}
"""


@unittest.skipUnless(shutil.which("clang") and os.uname().sysname == "Linux", "needs clang on Linux")

class BionicLibcTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        cls.tmp = tempfile.TemporaryDirectory()
        cls.out = Path(cls.tmp.name)
        subprocess.run(
            ["bash", str(HERE / "bionic" / "build.sh"), str(cls.out / "lib")],
            check=True,
            capture_output=True,
        )

    @classmethod
    def tearDownClass(cls) -> None:
        cls.tmp.cleanup()

    def app_library(self) -> Path:
        app = self.out / "libapp.so"
        if not app.exists():
            (self.out / "app.c").write_text(APP_LIBRARY)
            subprocess.run(
                ["clang", "-O0", "-shared", "-fPIC", "-o", str(app), str(self.out / "app.c")],
                check=True,
            )
        return app

    def test_getaddrinfo_returns_bionic_layout(self) -> None:
        src = self.out / "caller.c"
        src.write_text(CALLER)
        exe = self.out / "caller"
        subprocess.run(["clang", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("canonname=127.0.0.1", run.stdout)
        self.assertNotIn("entries=0", run.stdout)

    def test_unwind_resume_resolves_through_libc(self) -> None:
        lib_dir = self.out / "lib"
        (self.out / "unwind.c").write_text(UNWIND_USER)
        user = self.out / "libunwinduser.so"
        subprocess.run(
            ["clang", "-shared", "-fPIC", "-nostdlib", "-o", str(user), str(self.out / "unwind.c"),
             f"-L{lib_dir}", "-l:libc.so", f"-Wl,-rpath,{lib_dir}"],
            check=True,
        )
        (self.out / "loader.c").write_text(LOADER)
        exe = self.out / "loader"
        subprocess.run(["clang", "-o", str(exe), str(self.out / "loader.c"), "-ldl"], check=True)
        run = subprocess.run([str(exe), str(user)], capture_output=True, text=True)
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("libgcc_s.so.1", run.stdout)

    def test_runtime_faults_reach_the_runtime_past_an_app_handler(self) -> None:
        app = self.app_library()
        src = self.out / "chain.c"
        src.write_text(SIGNAL_CHAIN)
        exe = self.out / "chain"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so"), str(app)], capture_output=True, text=True
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("previous=runtime runtime=1 app=2 back=app reset=default usr1=blocked", run.stdout)

    def test_concurrent_first_registrations_keep_the_runtime_downstream(self) -> None:
        src = self.out / "race.c"
        src.write_text(SIGNAL_CHAIN_RACE)
        exe = self.out / "race"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl", "-lpthread"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("failed=0", run.stdout)

    def test_a_fault_during_another_threads_dlopen_is_handled_at_once(self) -> None:
        (self.out / "slow.c").write_text(SLOW_CONSTRUCTOR)
        slow = self.out / "libslow.so"
        subprocess.run(
            ["clang", "-shared", "-fPIC", "-o", str(slow), str(self.out / "slow.c")], check=True
        )
        src = self.out / "loaderlock.c"
        src.write_text(SIGNAL_CHAIN_LOADER_LOCK)
        exe = self.out / "loaderlock"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl", "-lpthread"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so"), str(slow), str(self.app_library())],
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("runtime=1 app=1 prompt=yes", run.stdout)

    def test_a_constructor_registering_during_chain_installation_does_not_deadlock(self) -> None:
        (self.out / "ctor.c").write_text(REGISTERING_CONSTRUCTOR)
        ctor = self.out / "libctor.so"
        subprocess.run(
            ["clang", "-shared", "-fPIC", "-o", str(ctor), str(self.out / "ctor.c"), "-ldl"],
            check=True,
        )
        src = self.out / "ctorchain.c"
        src.write_text(SIGNAL_CHAIN_CONSTRUCTOR)
        exe = self.out / "ctorchain"
        subprocess.run(
            ["clang", "-O0", "-rdynamic", "-o", str(exe), str(src), "-ldl", "-lpthread"], check=True
        )
        try:
            run = subprocess.run(
                [str(exe), str(self.out / "lib" / "libc.so"), str(ctor)],
                capture_output=True,
                text=True,
                timeout=15,
            )
        except subprocess.TimeoutExpired:
            self.fail("deadlocked: chain installation and a loading constructor")
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("registered", run.stdout)

    def test_an_interrupted_call_restarts_as_the_app_registration_asks(self) -> None:
        src = self.out / "restart.c"
        src.write_text(SIGNAL_CHAIN_RESTART)
        exe = self.out / "restart"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl", "-lpthread"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True, timeout=60
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("app-without=interrupted app-with=restarted", run.stdout)

    def test_a_child_forked_mid_registration_can_still_register(self) -> None:
        src = self.out / "forkchain.c"
        src.write_text(SIGNAL_CHAIN_FORK)
        exe = self.out / "forkchain"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl", "-lpthread"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True, timeout=300
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("hung=0", run.stdout)

    def test_atfork_callbacks_can_ask_for_a_chained_action(self) -> None:
        src = self.out / "atfork.c"
        src.write_text(SIGNAL_CHAIN_ATFORK)
        exe = self.out / "atfork"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl", "-lpthread"], check=True)
        try:
            run = subprocess.run(
                [str(exe), str(self.out / "lib" / "libc.so")],
                capture_output=True,
                text=True,
                timeout=60,
            )
        except subprocess.TimeoutExpired:
            self.fail("deadlocked: an atfork callback asking for a chained action")
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("forks=100 failed=0", run.stdout)

    def test_a_sent_fault_signal_reaches_the_app_wherever_it_lands(self) -> None:
        src = self.out / "sent.c"
        src.write_text(SIGNAL_CHAIN_SENT)
        exe = self.out / "sent"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True, timeout=60
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("runtime=0 app=1", run.stdout)

    def test_a_sent_fault_signal_follows_the_apps_ignore_or_default(self) -> None:
        src = self.out / "sentdisp.c"
        src.write_text(SIGNAL_CHAIN_SENT_DISPOSITIONS)
        exe = self.out / "sentdisp"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True, timeout=60
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("ign=ignored dfl=default", run.stdout)

    def test_dlopen_takes_bionics_mode_with_no_binding(self) -> None:
        src = self.out / "dlmodes.c"
        src.write_text(DLOPEN_MODES)
        exe = self.out / "dlmodes"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so"), str(self.app_library())],
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("host=refused shim=opened crash=found", run.stdout)

    def test_native_errors_are_counted_once_each_and_printed_once(self) -> None:
        src = self.out / "errors.c"
        src.write_text(ERROR_REPORT)
        exe = self.out / "errors"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib")], capture_output=True, text=True, timeout=60
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertEqual(
            run.stdout.splitlines(),
            [
                "global=yes dlerror=kept",
                "simulator\tdlopen\t2\tlibnope.so: cannot open shared object file: "
                "No such file or directory",
                "network\tgetaddrinfo\t1\tno-such-host.invalid: Name or service not known",
                "app\tProbe\t2\tbad thing 7",
                "simulator\taudio\t1\tOpenSL ES has no output here: slCreateEngine answered "
                "SL_RESULT_FEATURE_UNSUPPORTED (AAudio, libaaudio.so, plays)",
                "after clear:",
                "simulator\tdlopen\t1\tlibnope.so: cannot open shared object file: "
                "No such file or directory",
            ],
        )
        self.assertEqual(run.stderr.count("android-simulator: dlopen: libnope.so"), 2)
        self.assertEqual(run.stderr.count("E/Probe: bad thing 7"), 2)

    def test_dlopen_trace_prints_each_call_when_asked(self) -> None:
        src = self.out / "trace.c"
        src.write_text(ERROR_REPORT)
        exe = self.out / "trace"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        lib = str(self.out / "lib")
        quiet = subprocess.run([str(exe), lib], capture_output=True, text=True, timeout=60)
        self.assertNotIn("trace:", quiet.stderr)
        env = dict(os.environ, ANDROID_SIMULATOR_TRACE="dlopen")
        run = subprocess.run([str(exe), lib], capture_output=True, text=True, timeout=60, env=env)
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        # The app's calls; the stand-in's own lookups of the host's libc.so.6 are traced too.
        traced = [line for line in run.stderr.splitlines() if "trace: dlopen(libnope" in line]
        self.assertEqual(
            traced,
            [
                "android-simulator: trace: dlopen(libnope.so, 0x0) = failed",
                "android-simulator: trace: dlopen(libnope.so, 0x0) = failed",
                "android-simulator: trace: dlopen(libnope.so, 0x6) = failed",
                # After the probe clears its error report, the same dlopen once more.
                "android-simulator: trace: dlopen(libnope.so, 0x0) = failed",
            ],
        )

    def test_aaudio_streams_play_in_real_time(self) -> None:
        src = self.out / "aaudio.c"
        src.write_text(AAUDIO_PACING)
        exe = self.out / "aaudio"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libaaudio.so")],
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn(
            "flush=ok callback=ok stopped=yes write=ok underrun=ok xrun=counted wait=ok", run.stdout
        )

    def test_a_handler_asking_for_a_chained_action_does_not_wait_on_its_own_thread(self) -> None:
        src = self.out / "reentry.c"
        src.write_text(SIGNAL_CHAIN_REENTRY)
        exe = self.out / "reentry"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True, timeout=60
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("ticks=", run.stdout)

    def test_a_handler_runs_with_its_own_registrations_mask(self) -> None:
        src = self.out / "snapshot.c"
        src.write_text(SIGNAL_CHAIN_SNAPSHOT)
        exe = self.out / "snapshot"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl", "-lpthread"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so"), str(self.app_library())],
            capture_output=True,
            text=True,
            timeout=120,
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("calls=100000 mismatched=0", run.stdout)

    def test_registrations_of_one_signal_leave_anothers_alone(self) -> None:
        src = self.out / "separate.c"
        src.write_text(SIGNAL_CHAIN_SEPARATE)
        exe = self.out / "separate"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("segv=kept", run.stdout)


if __name__ == "__main__":
    unittest.main()
