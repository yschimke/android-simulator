// upstream/bionic_common.c, as it is, but for two names it calls:
// - where its dlopen loads a library: simulator.c's simulator_dlopen, which has Java check what the
//   library needs first. dlopen is the file's only caller of elf_load;
// - where its dlsym asks for a function of the system's: simulator.c's simulator_dlsym, which has
//   Go's runtime keep off glibc's memory. The calls are all in symbol(), whose `caller` is the
//   address dlsym was called from.
#include "upstream/elfloader.h"
void *simulator_dlsym(const char *name, const void *caller);
Module *simulator_dlopen(const char *path, char *err, size_t errlen);
#define elf_load simulator_dlopen
#define bionic_lookup(name) simulator_dlsym(name, caller)
#include "upstream/bionic_common.c"
