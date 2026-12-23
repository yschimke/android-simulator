// The signals that linux.c gives to the app for real: those that HotSpot has no use for, and that
// garbage collectors, timers and profilers do.
#include <signal.h>
#define BIT(s) (1ull << ((s) - 1))
#define OURS (BIT(SIGALRM) | BIT(SIGXCPU) | BIT(SIGVTALRM) | BIT(SIGPROF) | BIT(SIGPWR) | ~0ull << 41)
