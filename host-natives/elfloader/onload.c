// upstream's JNI bridge, as it is, but for where it finds a library's JNI_OnLoad: simulator.c's
// simulator_elf_find, which has a failed one fail the load, as on Android.
#define elf_find simulator_elf_find
#ifdef __APPLE__
#include "upstream/jnibridge.c"
#else
#include "upstream/linux/jnibridge_linux.c"
#endif
