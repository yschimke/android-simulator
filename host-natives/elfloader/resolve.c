// upstream/elfloader.c, as it is, but for two things:
// - where it looks for an import that no library of the APK's has: simulator.c's simulator_lookup,
//   which knows what upstream's table lacks;
// - which of Android's libraries there are: those the stand-ins serve as well (simulator.c).
#include "upstream/elfloader.h"
void *simulator_lookup(const char *name);
int simulator_platform_library(const char *basename);
#define bionic_lookup simulator_lookup
#define elf_system_lib upstream_system_lib
#include "upstream/elfloader.c"
#undef elf_system_lib

int elf_system_lib(const char *basename) {
  return simulator_platform_library(basename) ? ELF_SYSTEM : upstream_system_lib(basename);
}
