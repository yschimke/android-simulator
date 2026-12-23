// What Android's libc has and glibc has not, or not as Android's: a signal's handler that waits for
// another, as a garbage collector stops a thread; and the unwinder, with cleanups on its way.
#define _GNU_SOURCE
#include <dlfcn.h>
#include <errno.h>
#include <glob.h>
#include <jni.h>
#include <pthread.h>
#include <semaphore.h>
#include <setjmp.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>
#include <unwind.h>

static atomic_int turns, running = 1, resumed;
static sem_t started, stopped;

static void resume(int signal) { atomic_store(&resumed, signal); }

static void stop(int signal, siginfo_t* info, void* context) {
  int saved = errno;
  sigset_t others;
  sigfillset(&others);
  sigdelset(&others, SIGXCPU);
  sem_post(&stopped);
  while (!atomic_load(&resumed)) sigsuspend(&others);
  errno = info->si_signo == signal && context ? saved : EINVAL;
}

static void* turn(void* arg) {
  sem_post(&started);
  while (atomic_load(&running)) {
    atomic_fetch_add(&turns, 1);
    usleep(100);
  }
  return arg;
}

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_stopsAThread(JNIEnv* env, jclass cls) {
  struct sigaction action = {.sa_sigaction = stop, .sa_flags = SA_SIGINFO | SA_RESTART};
  // The one that ends the wait is held back until then, or it could come before it.
  sigemptyset(&action.sa_mask);
  sigaddset(&action.sa_mask, SIGXCPU);
  struct sigaction resuming = {.sa_handler = resume}, now;
  sigaction(SIGPWR, &action, NULL);
  sigaction(SIGXCPU, &resuming, NULL);
  sigaction(SIGPWR, NULL, &now);
  sem_init(&started, 0, 0);
  sem_init(&stopped, 0, 0);
  pthread_t thread;
  pthread_create(&thread, NULL, turn, NULL);
  sem_wait(&started);
  pthread_kill(thread, SIGPWR);
  sem_wait(&stopped);
  int before = atomic_load(&turns);
  usleep(30000);
  int still = atomic_load(&turns) == before;
  pthread_kill(thread, SIGXCPU);
  for (int i = 0; i < 5000 && atomic_load(&turns) == before; i++) usleep(1000);
  int again = atomic_load(&turns) > before;
  atomic_store(&running, 0);
  pthread_join(thread, NULL);
  signal(SIGPWR, SIG_DFL);
  signal(SIGXCPU, SIG_DFL);
  char text[100];
  snprintf(text, sizeof text, "%s, %s, %s", now.sa_sigaction == stop ? "set" : "lost",
           still ? "stopped" : "went on", again ? "resumed" : "stuck");
  return (*env)->NewStringUTF(env, text);
}

// A signal with a handler that is blocked and waited for instead, alone and with one that has none.
JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_waitsForSignals(JNIEnv* env, jclass cls) {
  struct timespec soon = {2, 0};
  sigset_t set, before, pending;
  siginfo_t info;
  signal(SIGPWR, resume);
  sigemptyset(&set);
  sigaddset(&set, SIGPWR);
  pthread_sigmask(SIG_BLOCK, &set, &before);
  pthread_kill(pthread_self(), SIGPWR);
  sigpending(&pending);
  int is_pending = sigismember(&pending, SIGPWR);
  int alone = sigtimedwait(&set, &info, &soon), number = info.si_signo, by_wait = 0;
  pthread_kill(pthread_self(), SIGPWR);
  sigwait(&set, &by_wait);
  sigaddset(&set, SIGUSR2);
  pthread_sigmask(SIG_BLOCK, &set, NULL);
  pthread_kill(pthread_self(), SIGUSR2);
  int other = sigtimedwait(&set, NULL, &soon);
  pthread_kill(pthread_self(), SIGPWR);
  int both = sigtimedwait(&set, NULL, &soon);
  soon = (struct timespec){0, 20000000};
  int none = sigtimedwait(&set, NULL, &soon), why = errno;
  pthread_sigmask(SIG_SETMASK, &before, NULL);
  signal(SIGPWR, SIG_DFL);
  char text[100];
  snprintf(text, sizeof text, "%d %d %d %d %d %d %s", is_pending, alone, number, by_wait, other, both,
           none == -1 && why == EAGAIN ? "none" : "more");
  return (*env)->NewStringUTF(env, text);
}

// Each way to send one, taken by a wait: those that were not are left as letters. One for the process
// may go to another thread of the JVM's instead, where the handler runs, as on a device.
static atomic_int elsewhere;

static void took(int signal, siginfo_t* info, void* context) { atomic_store(&elsewhere, 1 + info->si_value.sival_int); }

static int take(const sigset_t* set, int value) {
  const struct timespec soon = {0, 20000000};
  siginfo_t info = {0};
  for (int i = 0; i < 100; i++) {
    int s = sigtimedwait(set, &info, &soon), other = atomic_exchange(&elsewhere, 0);
    if (s == SIGPROF || other) return !value || value == (other ? other - 1 : info.si_value.sival_int);
  }
  return 0;
}

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_takesWhatIsSent(JNIEnv* env, jclass cls) {
  const union sigval value = {.sival_int = 7};
  struct sigaction action = {.sa_sigaction = took, .sa_flags = SA_SIGINFO | SA_RESTART};
  const struct timespec soon = {2, 0};
  sigset_t set;
  char text[] = "epqtksr", *next = text;
  sigemptyset(&set);
  sigaddset(&set, SIGPROF);
  pthread_sigmask(SIG_BLOCK, &set, NULL);
  kill(getpid(), SIGPROF);  // before there is a handler
  sigaction(SIGPROF, &action, NULL);
#define TAKES(value) (*next = take(&set, value) ? '+' : *next, next++)
  TAKES(0);
  kill(getpid(), SIGPROF);
  TAKES(0);
  sigqueue(getpid(), SIGPROF, value);
  TAKES(7);
  pthread_sigqueue(pthread_self(), SIGPROF, value);
  TAKES(7);
  syscall(SYS_tgkill, getpid(), gettid(), SIGPROF);
  TAKES(0);
  raise(SIGPROF);
  TAKES(0);
  raise(SIGPROF);
  *next = syscall(SYS_rt_sigtimedwait, &set, NULL, &soon, 8) == SIGPROF ? '+' : *next;
  pthread_sigmask(SIG_UNBLOCK, &set, NULL);
  signal(SIGPROF, SIG_DFL);
  return (*env)->NewStringUTF(env, text);
}

// A wait ends for the handler of another signal, whichever it waits for: each answers with its errno.
static void* interrupts(void* waiting) {
  usleep(30000);
  pthread_kill(*(pthread_t*)waiting, SIGALRM);
  return NULL;
}

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_waitsAreInterrupted(JNIEnv* env, jclass cls) {
  const int sets[3][2] = {{SIGVTALRM, SIGVTALRM}, {SIGVTALRM, SIGUSR2}, {SIGUSR2, SIGUSR2}};
  struct sigaction action = {.sa_handler = resume}, now;  // not restarted, as such a wait never is
  pthread_t self = pthread_self(), other;
  sigset_t set, before;
  char text[100] = "";
  sigaction(SIGALRM, &action, NULL);
  sigaction(SIGALRM, NULL, &now);
  signal(SIGVTALRM, resume);
  for (int i = 0; i < 3; i++) {
    sigemptyset(&set);
    sigaddset(&set, sets[i][0]);
    sigaddset(&set, sets[i][1]);
    pthread_sigmask(SIG_BLOCK, &set, &before);
    pthread_create(&other, NULL, interrupts, &self);
    int s = sigtimedwait(&set, NULL, &(struct timespec){2, 0});
    strcat(text, s == -1 && errno == EINTR ? "interrupted " : s == -1 && errno == EAGAIN ? "late " : "other ");
    pthread_join(other, NULL);
    pthread_sigmask(SIG_SETMASK, &before, NULL);
  }
  // One that nothing ends takes the time it was given: 20 of 1 ms.
  struct timespec start, end;
  pthread_sigmask(SIG_BLOCK, &set, &before);
  clock_gettime(CLOCK_MONOTONIC, &start);
  for (int i = 0; i < 20; i++) sigtimedwait(&set, NULL, &(struct timespec){0, 1000000});
  clock_gettime(CLOCK_MONOTONIC, &end);
  pthread_sigmask(SIG_SETMASK, &before, NULL);
  long ms = (end.tv_sec - start.tv_sec) * 1000 + (end.tv_nsec - start.tv_nsec) / 1000000;
  strcat(text, ms < 19 ? "early " : ms < 150 ? "on time " : "slow ");
  strcat(text, now.sa_handler == resume && !(now.sa_flags & SA_SIGINFO) ? "same" : "changed");
  signal(SIGALRM, SIG_DFL);
  signal(SIGVTALRM, SIG_DFL);
  atomic_store(&resumed, 0);
  return (*env)->NewStringUTF(env, text);
}

// The signal of a thread's own timer can be waited for without a handler, and so can one that is sent.
JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_waitsForATimer(JNIEnv* env, jclass cls) {
  enum { TIMERS = 50 };  // a signal that no other test sets an action for
  struct sigevent event = {.sigev_signo = TIMERS, .sigev_notify = SIGEV_THREAD_ID};
  const struct itimerspec soon = {.it_value = {0, 20000000}};
  int waited = 0, timer = 0;
  char text[60];
  sigset_t set, before;
  event.sigev_notify_thread_id = gettid();
  sigemptyset(&set);
  sigaddset(&set, TIMERS);
  pthread_sigmask(SIG_BLOCK, &set, &before);
  long made = syscall(SYS_timer_create, CLOCK_MONOTONIC, &event, &timer);
  syscall(SYS_timer_settime, timer, 0, &soon, NULL);
  int timed = sigtimedwait(&set, NULL, &(struct timespec){2, 0});
  syscall(SYS_timer_settime, timer, 0, &soon, NULL);
  if (timed > 0) sigwait(&set, &waited);
  raise(TIMERS);
  int sent = sigtimedwait(&set, NULL, &(struct timespec){2, 0});
  syscall(SYS_timer_delete, timer);
  pthread_sigmask(SIG_SETMASK, &before, NULL);
  snprintf(text, sizeof text, "%ld, %d %d %d", made, timed, waited, sent);
  return (*env)->NewStringUTF(env, text);
}

// A handler that jumps out, whose signal is held back while it runs: the jump gives the mask back if it
// was kept. How often it ran of three, by each kind of buffer.
static struct { sigjmp_buf buffer; long after; } jump = {.after = 77};
static int jumps;

static void jumps_out(int signal) {
  jumps++;
  siglongjmp(jump.buffer, 5);
}

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_jumpsOutOfAHandler(JNIEnv* env, jclass cls) {
  volatile int values = 0, ran[3];
  sigset_t set;
  char text[60];
  signal(SIGVTALRM, jumps_out);
#define JUMPS(kind, set_jump)            \
  jumps = 0;                             \
  for (volatile int i = 0; i < 3; i++) { \
    int value = set_jump;                \
    if (value) values += value;          \
    else raise(SIGVTALRM);               \
  }                                      \
  ran[kind] = jumps;                     \
  sigemptyset(&set);                     \
  sigaddset(&set, SIGVTALRM);            \
  signal(SIGVTALRM, SIG_IGN);            \
  sigprocmask(SIG_UNBLOCK, &set, NULL);  \
  signal(SIGVTALRM, jumps_out);
  JUMPS(0, sigsetjmp(jump.buffer, 1))
  JUMPS(1, setjmp(*(jmp_buf*)&jump.buffer))
  JUMPS(2, sigsetjmp(jump.buffer, 0))
  signal(SIGVTALRM, SIG_DFL);
  snprintf(text, sizeof text, "%d %d %d, %d %ld", ran[0], ran[1], ran[2], values, jump.after);
  return (*env)->NewStringUTF(env, text);
}

// A handler that asks for the mask and changes it, while what it interrupts does the same.
static atomic_int alarms, wrong;

static void on_alarm(int signal) {
  sigset_t old, others, after;
  sigemptyset(&others);
  sigaddset(&others, SIGUSR2);
  sigaddset(&others, SIGPROF);
  sigprocmask(SIG_BLOCK, &others, &old);
  if (!sigismember(&old, signal) || !sigismember(&old, SIGPWR) || sigismember(&old, SIGPROF)) wrong++;
  sigprocmask(SIG_SETMASK, &old, NULL);
  sigprocmask(SIG_BLOCK, NULL, &after);
  if (memcmp(&after, &old, sizeof old)) wrong++;
  alarms++;
}

static void* masks(void* arg) {
  sigset_t set;
  sigemptyset(&set);
  sigaddset(&set, SIGUSR2);
  while (atomic_load(&alarms) < 2000) {
    pthread_sigmask(SIG_BLOCK, &set, NULL);
    pthread_sigmask(SIG_UNBLOCK, &set, NULL);
    sigpending(&set);
    sigtimedwait(&set, NULL, &(struct timespec){0, 1000});
    sigemptyset(&set);
    sigaddset(&set, SIGUSR2);
  }
  pthread_sigmask(SIG_BLOCK, NULL, &set);
  if (sigismember(&set, SIGALRM) || sigismember(&set, SIGPROF)) wrong++;
  return arg;
}

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_masksInAHandler(JNIEnv* env, jclass cls) {
  struct sigaction action = {.sa_handler = on_alarm, .sa_flags = SA_RESTART};
  sigemptyset(&action.sa_mask);
  sigaddset(&action.sa_mask, SIGPWR);
  sigaction(SIGALRM, &action, NULL);
  pthread_t threads[3];
  for (int i = 0; i < 3; i++) pthread_create(&threads[i], NULL, masks, NULL);
  for (int i = 0; atomic_load(&alarms) < 2000; i++) {
    pthread_kill(threads[i % 3], SIGALRM);
    usleep(20);
  }
  for (int i = 0; i < 3; i++) pthread_join(threads[i], NULL);
  signal(SIGALRM, SIG_DFL);
  return (*env)->NewStringUTF(env, wrong ? "wrong" : "right");
}

// ---------------------------------------------------------------- the unwinder

static int cleaned;
static jmp_buf out;
static struct _Unwind_Exception forced;

static void clean(int* value) { cleaned = cleaned * 10 + *value; }

static _Unwind_Reason_Code until_outer(int version, _Unwind_Action actions, _Unwind_Exception_Class kind,
                                       struct _Unwind_Exception* exception, struct _Unwind_Context* context,
                                       void* frame) {
  if (_Unwind_GetCFA(context) > (uintptr_t)frame) longjmp(out, 1);
  return _URC_NO_REASON;
}

// A cleanup that raises and catches another, of which the first must not be lost track.
static struct _Unwind_Exception nested;
static jmp_buf caught;

static _Unwind_Reason_Code at_once(int version, _Unwind_Action actions, _Unwind_Exception_Class kind,
                                   struct _Unwind_Exception* exception, struct _Unwind_Context* context, void* arg) {
  longjmp(caught, 1);
}

static void clean_with_another(int* value) {
  if (!setjmp(caught)) _Unwind_ForcedUnwind(&nested, at_once, NULL);
  clean(value);
}

__attribute__((noinline)) static void inner(void* frame) {
  int value __attribute__((cleanup(clean_with_another))) = 1;
  _Unwind_ForcedUnwind(&forced, until_outer, frame);
}

__attribute__((noinline)) static void middle(void* frame) {
  int value __attribute__((cleanup(clean))) = 2;
  inner(frame);
}

static _Unwind_Reason_Code count(struct _Unwind_Context* context, void* frames) {
  uintptr_t here = _Unwind_GetIP(context);
  *(int*)frames += here != 0;
  return _URC_NO_REASON;
}

JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_unwinds(JNIEnv* env, jclass cls) {
  int frames = 0;
  _Unwind_Backtrace(count, &frames);
  cleaned = 0;
  if (!setjmp(out)) middle(__builtin_frame_address(0));
  char text[100];
  snprintf(text, sizeof text, "%s, cleaned %d", frames > 0 ? "walked" : "blind", cleaned);
  return (*env)->NewStringUTF(env, text);
}

// ---------------------------------------------------------------- glob

// Looked up now, and not as the library was loaded, for what the loader has learned since.
JNIEXPORT jstring JNICALL Java_ee_schimke_composeai_simulator_ElfFixture_globs(JNIEnv* env, jclass cls) {
  int (*find)(const char*, int, int (*)(const char*, int), glob_t*) = dlsym(RTLD_DEFAULT, "glob");
  void (*let_go)(glob_t*) = dlsym(RTLD_DEFAULT, "globfree");
  if (!find || !let_go) return (*env)->NewStringUTF(env, "not found");
  glob_t found;
  memset(&found, 0, sizeof found);
  int result = find("/etc/pass[w]d", 0, NULL, &found);
  char text[100];
  snprintf(text, sizeof text, "%d %zu %zu %s", result, found.gl_pathc, found.gl_matchc,
           found.gl_pathv ? found.gl_pathv[0] : "nothing");
  if (found.gl_pathv) let_go(&found);
  return (*env)->NewStringUTF(env, text);
}
