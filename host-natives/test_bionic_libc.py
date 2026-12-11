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

# A crash handler an APK installs for SIGSEGV (Unity's), through the stand-in's sigaction, in a
# process whose runtime already handles SIGSEGV itself (HotSpot: safepoint polls and implicit null
# checks fault on purpose in its JIT code). As ART's sigchain does on Android, a fault in the
# runtime's code (here anonymous executable memory, as JIT code is) must still reach the runtime's
# handler, and only a fault in other code the app's. The app's first "previous" action is the
# runtime's, and setting that back hands the app its own. A one-shot (SA_RESETHAND) app handler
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
  if (!sigsetjmp(jb, 1)) *(volatile int*)0 = 1;
  pthread_sigmask(SIG_UNBLOCK, &usr1, NULL);
  bionic_sigaction(SIGSEGV, &previous, &back);
  struct bionic_sigaction once = {4 | 0x80000000 /* SA_SIGINFO | SA_RESETHAND */, (void*)app, 0, 0}, after;
  bionic_sigaction(SIGSEGV, &once, NULL);
  if (!sigsetjmp(jb, 1)) *(volatile int*)0 = 1;
  bionic_sigaction(SIGSEGV, &previous, &after);
  printf("previous=%s runtime=%d app=%d back=%s reset=%s usr1=%s\n", previous.handler == (void*)runtime ? "runtime" : "other",
         runtime_hits, app_hits, back.handler == (void*)app ? "app" : "other",
         after.handler == (void*)0 /* SIG_DFL */ ? "default" : "kept", usr1_blocked == 1 ? "blocked" : "unblocked");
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
        src = self.out / "chain.c"
        src.write_text(SIGNAL_CHAIN)
        exe = self.out / "chain"
        subprocess.run(["clang", "-O0", "-o", str(exe), str(src), "-ldl"], check=True)
        run = subprocess.run(
            [str(exe), str(self.out / "lib" / "libc.so")], capture_output=True, text=True
        )
        self.assertEqual(run.returncode, 0, run.stdout + run.stderr)
        self.assertIn("previous=runtime runtime=1 app=2 back=app reset=default usr1=blocked", run.stdout)


if __name__ == "__main__":
    unittest.main()
