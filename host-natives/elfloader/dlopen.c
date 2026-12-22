// upstream/bionic_common.c, as it is, but for where its dlopen loads a library: simulator.c's
// simulator_dlopen, which has Java check what the library needs first. dlopen is the file's only
// caller of elf_load.
#define elf_load simulator_dlopen
#include "upstream/bionic_common.c"
