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


if __name__ == "__main__":
    unittest.main()
