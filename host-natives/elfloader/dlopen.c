// upstream/bionic_common.c, as it is, but for two names it calls:
// - where its dlopen loads a library: simulator.c's simulator_dlopen, which has Java check what the
//   library needs first. dlopen is the file's only caller of elf_load;
// - where its dlsym asks for a function of the system's: simulator.c's simulator_dlsym, which has
//   Go's runtime keep off glibc's memory. The calls are all in symbol(), whose `caller` is the
//   address dlsym was called from.
//
// And at the end, the three for a caller that is not an Android library: Flutter's host engine, whose
// Dart code opens the APK's (host-natives/flutter/shim finds them by name).
#include "upstream/elfloader.h"
void *simulator_dlsym(const char *name, const void *caller);
Module *simulator_dlopen(const char *path, char *err, size_t errlen);
#define elf_load simulator_dlopen
#define bionic_lookup(name) simulator_dlsym(name, caller)
#include "upstream/bionic_common.c"

#ifdef __linux__
void *simulator_host_dlopen(const char *name) { return s_dlopen(name, 0); }
// [handle] is one of simulator_host_dlopen's, or NULL for every library loaded and the system's.
void *simulator_host_dlsym(void *handle, const char *name) { return symbol(handle, name, NULL); }
const char *simulator_host_dlerror(void) { return s_dlerror(); }
#endif
