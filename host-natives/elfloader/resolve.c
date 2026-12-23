// upstream/elfloader.c, as it is, but for where it looks for an import that no library of the APK's
// has: simulator.c's simulator_lookup, which knows what upstream's table lacks.
#include "upstream/elfloader.h"
void *simulator_lookup(const char *name);
#define bionic_lookup simulator_lookup
#include "upstream/elfloader.c"
