// upstream/bionic_signals.c for Linux, as it is, but for its lock. No handler of an app's runs there;
// here some do (linux.c), at any moment, and may ask for the thread's mask or send a signal, which
// takes that lock. One that interrupted its holder would wait for ever, and so would all others if
// it stopped the thread, as a garbage collector does. So the host holds those signals back for as
// long as a thread has the lock, and nothing under it asks the heap for memory, whose lock a handler
// may have interrupted too.
#include <errno.h>
#include <fcntl.h>
#include <linux/futex.h>
#include <poll.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stddef.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <time.h>
#include <unistd.h>

#include "signals.h"
#include "upstream/elfloader.h"

static sigset_t before;  // the lock's holder's, to go back to: only the holder reads or writes it

static void hold(sigset_t *was) {
  uint64_t ours = OURS;  // the first word of glibc's sigset_t is the kernel's
  sigset_t set;
  sigemptyset(&set);
  memcpy(&set, &ours, sizeof ours);
  pthread_sigmask(SIG_BLOCK, &set, was);
}

static int held_lock(pthread_mutex_t *lock) {
  sigset_t was;
  hold(&was);
  int r = pthread_mutex_lock(lock);
  before = was;
  return r;
}
static int held_unlock(pthread_mutex_t *lock) {
  sigset_t was = before;
  int r = pthread_mutex_unlock(lock);
  pthread_sigmask(SIG_SETMASK, &was, NULL);
  return r;
}
static int held_once(pthread_once_t *once, void (*init)(void)) {
  sigset_t was;
  hold(&was);
  int r = pthread_once(once, init);
  pthread_sigmask(SIG_SETMASK, &was, NULL);
  return r;
}

// The condition: a count of its broadcasts, as a wait of glibc's has moments with the lock of its own.
// It wakes early for a handler too, which its callers allow for.
static _Atomic uint32_t arrivals;
static void tell(void) {
  atomic_fetch_add(&arrivals, 1);
  syscall(SYS_futex, &arrivals, FUTEX_WAKE_PRIVATE, INT32_MAX, NULL, NULL, 0);
}
static void doze(pthread_mutex_t *lock, const struct timespec *end) {
  uint32_t seen = atomic_load(&arrivals);
  held_unlock(lock);
  syscall(SYS_futex, &arrivals, FUTEX_WAIT_BITSET_PRIVATE, seen, end, NULL, FUTEX_BITSET_MATCH_ANY);
  held_lock(lock);
}

// Threads' states and pending signals, while there is room; the heap's beyond that.
enum { SLOTS = 2048, SLOT = 160 };
static _Alignas(16) char slots[SLOTS][SLOT];
static _Atomic char taken[SLOTS];
static void *slot(size_t size) {
  for (int i = 0; size <= SLOT && i < SLOTS; i++) {
    if (!atomic_load(&taken[i]) && !atomic_exchange(&taken[i], 1)) return memset(slots[i], 0, SLOT);
  }
  return calloc(1, size);
}
static void unslot(void *p) {
  if ((char *)p < slots[0] || (char *)p >= slots[SLOTS]) free(p);
  else atomic_store(&taken[((char *)p - slots[0]) / SLOT], 0);
}

#define pthread_mutex_lock held_lock
#define pthread_mutex_unlock held_unlock
#define pthread_once held_once
#define pthread_cond_broadcast(condition) ((void)(condition), tell())
#define pthread_cond_wait(condition, lock) ((void)(condition), doze(lock, NULL))
#define pthread_cond_clockwait(condition, lock, clock, end) ((void)(condition), doze(lock, end))
#define calloc(n, size) slot((n) * (size))
#define malloc slot
#define free unslot
#define signals_new_thread upstream_signals_new_thread
#define signals_begin upstream_signals_begin
#define signal_syscall upstream_signal_syscall  // linux.c's asks it
#include "upstream/bionic_signals.c"
#undef signals_new_thread
#undef signals_begin
#undef signal_syscall

_Static_assert(sizeof(Thread) <= SLOT && sizeof(Queued) <= SLOT, "a slot's size");

// A thread is made with the lock held, and so with those signals held back: it is told its maker's own mask.
void *signals_new_thread(void) {
  Thread *t = upstream_signals_new_thread();
  uint64_t makers;
  memcpy(&makers, &before, sizeof makers);
  t->mask = (t->mask & ~OURS) | (makers & OURS);
  return t;
}
void signals_begin(void *state) {
  upstream_signals_begin(state);
  sigset_t now;
  uint64_t word;
  pthread_sigmask(SIG_SETMASK, NULL, &now);
  memcpy(&word, &now, sizeof word);
  word = (word & ~OURS) | (((Thread *)state)->mask & OURS);
  memcpy(&now, &word, sizeof word);
  pthread_sigmask(SIG_SETMASK, &now, NULL);
}

// What a first call sets up for good is there before a handler can be the one to call.
__attribute__((constructor)) static void ready(void) {
  enter();
  own();
  release();
}
