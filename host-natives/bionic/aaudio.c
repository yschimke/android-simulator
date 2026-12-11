/*
 * libaaudio.so for an APK's own (bionic) libraries: AAudio with no audio device, whose output
 * streams still play on time. A mixer that finds AAudio (Wwise, Oboe, a game engine's own) opens a
 * stream, and its data callback is called from a thread of the stream's own once per burst, at the
 * stream's sample rate on CLOCK_MONOTONIC, with the frames it fills thrown away; a stream without a
 * callback takes AAudioStream_write at the same pace. Its frame position and timestamps follow the
 * frames played, so a game timed by its music (an intro synced to the soundtrack) runs in real
 * time, where with no output at all such a clock never moves. Input streams fail to open, as on a
 * device with no microphone.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#include "report.h"

#define EXPORT __attribute__((visibility("default")))

typedef int32_t aaudio_result_t;
typedef int32_t aaudio_stream_state_t;
typedef int32_t aaudio_format_t;

enum {
  AAUDIO_OK = 0,
  AAUDIO_ERROR_ILLEGAL_ARGUMENT = -898,
  AAUDIO_ERROR_INVALID_STATE = -895,
  AAUDIO_ERROR_TIMEOUT = -885,
  AAUDIO_ERROR_NO_MEMORY = -887,
  AAUDIO_ERROR_UNAVAILABLE = -889,
};
enum { AAUDIO_DIRECTION_OUTPUT = 0, AAUDIO_DIRECTION_INPUT = 1 };
enum { AAUDIO_FORMAT_UNSPECIFIED = 0, AAUDIO_FORMAT_PCM_I16 = 1, AAUDIO_FORMAT_PCM_FLOAT = 2 };
enum {
  AAUDIO_STREAM_STATE_UNINITIALIZED = 0,
  AAUDIO_STREAM_STATE_OPEN = 2,
  AAUDIO_STREAM_STATE_STARTING = 3,
  AAUDIO_STREAM_STATE_STARTED = 4,
  AAUDIO_STREAM_STATE_PAUSING = 5,
  AAUDIO_STREAM_STATE_PAUSED = 6,
  AAUDIO_STREAM_STATE_FLUSHING = 7,
  AAUDIO_STREAM_STATE_FLUSHED = 8,
  AAUDIO_STREAM_STATE_STOPPING = 9,
  AAUDIO_STREAM_STATE_STOPPED = 10,
  AAUDIO_STREAM_STATE_CLOSING = 11,
  AAUDIO_STREAM_STATE_CLOSED = 12,
};
enum { AAUDIO_CALLBACK_RESULT_CONTINUE = 0 };

#define DEFAULT_RATE 48000
#define DEFAULT_CHANNELS 2
#define BURST 192 /* frames: 4 ms at 48 kHz, as a device's low-latency path */
#define CAPACITY (16 * BURST)

typedef struct AAudioStreamStruct AAudioStream;
typedef int32_t (*DataCallback)(AAudioStream*, void* user, void* audio, int32_t frames);
typedef void (*ErrorCallback)(AAudioStream*, void* user, aaudio_result_t error);

typedef struct AAudioStreamBuilderStruct {
  int32_t deviceId, sampleRate, channelCount, direction, sharingMode, performanceMode;
  int32_t usage, contentType, inputPreset, capacity, framesPerCallback, sessionId;
  aaudio_format_t format;
  DataCallback data;
  void* dataUser;
  ErrorCallback error;
  void* errorUser;
} AAudioStreamBuilder;

struct AAudioStreamStruct {
  AAudioStreamBuilder config;
  int32_t bufferSize;
  pthread_mutex_t lock;
  pthread_cond_t changed;
  aaudio_stream_state_t state;
  pthread_t thread;
  int threadRunning;
  int64_t framesPlayed; /* frames the "device" has consumed */
  int64_t framesWritten; /* by write(), or by the callback */
  int64_t startNanos, startFrames; /* the clock frames are counted from since the last start */
  int32_t xruns; /* times a blocking stream's device ran out of written frames */
};

static int64_t nowNanos(void) {
  struct timespec t;
  clock_gettime(CLOCK_MONOTONIC, &t);
  return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
}

static void sleepUntil(int64_t nanos) {
  struct timespec t = {nanos / 1000000000LL, nanos % 1000000000LL};
  while (clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &t, NULL) == EINTR) {
  }
}

static int32_t frameBytes(const AAudioStream* s) {
  return s->config.channelCount * (s->config.format == AAUDIO_FORMAT_PCM_I16 ? 2 : 4);
}

/*
 * Frames the device has played by `now`, since the stream last started. With the lock held. The
 * device cannot play what was never written: when it runs dry, that is an underrun, and its clock
 * restarts from the last frame written, so the time it spent starved is not banked as room to write
 * ahead into.
 */
static int64_t playedBy(AAudioStream* s, int64_t now) {
  if (s->state != AAUDIO_STREAM_STATE_STARTED) return s->framesPlayed;
  int64_t played = s->startFrames + (now - s->startNanos) * s->config.sampleRate / 1000000000LL;
  if (played > s->framesWritten) {
    if (s->startFrames < s->framesWritten) s->xruns++; /* it had frames, and ran out */
    s->startNanos = now;
    s->startFrames = s->framesWritten;
    played = s->framesWritten;
  }
  return played;
}

static void setState(AAudioStream* s, aaudio_stream_state_t state) {
  s->state = state;
  pthread_cond_broadcast(&s->changed);
}

/* The callback stream's "device": one burst per period, the frames it gets thrown away. */
static void* play(void* arg) {
  AAudioStream* s = arg;
  int32_t frames = s->config.framesPerCallback > 0 ? s->config.framesPerCallback : BURST;
  void* buffer = calloc((size_t)frames, (size_t)frameBytes(s));
  int64_t period = (int64_t)frames * 1000000000LL / s->config.sampleRate;
  int64_t next = nowNanos();
  for (;;) {
    pthread_mutex_lock(&s->lock);
    int running = s->state == AAUDIO_STREAM_STATE_STARTED;
    pthread_mutex_unlock(&s->lock);
    if (!running || !buffer) break;
    int32_t result = s->config.data(s, s->config.dataUser, buffer, frames);
    pthread_mutex_lock(&s->lock);
    s->framesWritten += frames;
    s->framesPlayed = s->framesWritten;
    if (result != AAUDIO_CALLBACK_RESULT_CONTINUE && s->state == AAUDIO_STREAM_STATE_STARTED) {
      setState(s, AAUDIO_STREAM_STATE_STOPPED);
    }
    pthread_mutex_unlock(&s->lock);
    next += period;
    int64_t now = nowNanos();
    if (next < now - 10 * period) next = now; /* fell far behind (a debugger, say): don't burst */
    sleepUntil(next);
  }
  free(buffer);
  return NULL;
}

EXPORT aaudio_result_t AAudio_createStreamBuilder(AAudioStreamBuilder** builder) {
  if (!builder) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  AAudioStreamBuilder* b = calloc(1, sizeof *b);
  if (!b) return AAUDIO_ERROR_NO_MEMORY;
  b->direction = AAUDIO_DIRECTION_OUTPUT;
  *builder = b;
  return AAUDIO_OK;
}

#define SETTER(name, field)                                                            \
  EXPORT void AAudioStreamBuilder_set##name(AAudioStreamBuilder* b, int32_t value) { \
    if (b) b->field = value;                                                         \
  }
SETTER(DeviceId, deviceId)
SETTER(SampleRate, sampleRate)
SETTER(ChannelCount, channelCount)
SETTER(SamplesPerFrame, channelCount)
SETTER(Format, format)
SETTER(SharingMode, sharingMode)
SETTER(Direction, direction)
SETTER(BufferCapacityInFrames, capacity)
SETTER(PerformanceMode, performanceMode)
SETTER(Usage, usage)
SETTER(ContentType, contentType)
SETTER(InputPreset, inputPreset)
SETTER(FramesPerDataCallback, framesPerCallback)
SETTER(SessionId, sessionId)
EXPORT void AAudioStreamBuilder_setAllowedCapturePolicy(AAudioStreamBuilder* b, int32_t v) {
  (void)b, (void)v;
}
EXPORT void AAudioStreamBuilder_setPrivacySensitive(AAudioStreamBuilder* b, int v) {
  (void)b, (void)v;
}
EXPORT void AAudioStreamBuilder_setChannelMask(AAudioStreamBuilder* b, uint32_t mask) {
  if (b) b->channelCount = __builtin_popcount(mask);
}
EXPORT void AAudioStreamBuilder_setAttributionTag(AAudioStreamBuilder* b, const char* tag) {
  (void)b, (void)tag;
}
EXPORT void AAudioStreamBuilder_setPackageName(AAudioStreamBuilder* b, const char* name) {
  (void)b, (void)name;
}
EXPORT void AAudioStreamBuilder_setDataCallback(AAudioStreamBuilder* b, DataCallback cb, void* user) {
  if (b) b->data = cb, b->dataUser = user;
}
EXPORT void AAudioStreamBuilder_setErrorCallback(AAudioStreamBuilder* b, ErrorCallback cb, void* user) {
  if (b) b->error = cb, b->errorUser = user;
}

EXPORT aaudio_result_t AAudioStreamBuilder_openStream(AAudioStreamBuilder* b, AAudioStream** out) {
  if (!b || !out) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  if (b->direction != AAUDIO_DIRECTION_OUTPUT) {
    report_error("simulator", "audio",
                 "AAudio has no input here: openStream answered AAUDIO_ERROR_UNAVAILABLE");
    return AAUDIO_ERROR_UNAVAILABLE;
  }
  AAudioStream* s = calloc(1, sizeof *s);
  if (!s) return AAUDIO_ERROR_NO_MEMORY;
  s->config = *b;
  if (s->config.sampleRate <= 0) s->config.sampleRate = DEFAULT_RATE;
  if (s->config.channelCount <= 0) s->config.channelCount = DEFAULT_CHANNELS;
  if (s->config.format == AAUDIO_FORMAT_UNSPECIFIED) s->config.format = AAUDIO_FORMAT_PCM_FLOAT;
  if (s->config.capacity < CAPACITY) s->config.capacity = CAPACITY;
  s->bufferSize = 2 * BURST;
  pthread_mutex_init(&s->lock, NULL);
  /* Timed waits count on the monotonic clock, like the deadlines given to them. */
  pthread_condattr_t attr;
  pthread_condattr_init(&attr);
  pthread_condattr_setclock(&attr, CLOCK_MONOTONIC);
  pthread_cond_init(&s->changed, &attr);
  pthread_condattr_destroy(&attr);
  s->state = AAUDIO_STREAM_STATE_OPEN;
  *out = s;
  return AAUDIO_OK;
}

EXPORT aaudio_result_t AAudioStreamBuilder_delete(AAudioStreamBuilder* b) {
  free(b);
  return AAUDIO_OK;
}

static void joinPlayer(AAudioStream* s) {
  if (s->threadRunning && !pthread_equal(s->thread, pthread_self())) {
    pthread_join(s->thread, NULL);
    s->threadRunning = 0;
  }
}

EXPORT aaudio_result_t AAudioStream_requestStart(AAudioStream* s) {
  if (!s) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  pthread_mutex_lock(&s->lock);
  if (s->state == AAUDIO_STREAM_STATE_STARTED) {
    pthread_mutex_unlock(&s->lock);
    return AAUDIO_OK;
  }
  if (s->state == AAUDIO_STREAM_STATE_CLOSED) {
    pthread_mutex_unlock(&s->lock);
    return AAUDIO_ERROR_INVALID_STATE;
  }
  pthread_mutex_unlock(&s->lock);
  joinPlayer(s); /* a player that stopped (paused, or its callback said stop) */
  pthread_mutex_lock(&s->lock);
  s->startNanos = nowNanos();
  s->startFrames = s->framesPlayed;
  setState(s, AAUDIO_STREAM_STATE_STARTED);
  pthread_mutex_unlock(&s->lock);
  if (s->config.data) {
    if (pthread_create(&s->thread, NULL, play, s) != 0) return AAUDIO_ERROR_NO_MEMORY;
    s->threadRunning = 1;
  }
  return AAUDIO_OK;
}

static aaudio_result_t halt(AAudioStream* s, aaudio_stream_state_t to) {
  if (!s) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  pthread_mutex_lock(&s->lock);
  if (s->state == AAUDIO_STREAM_STATE_CLOSED) {
    pthread_mutex_unlock(&s->lock);
    return AAUDIO_ERROR_INVALID_STATE;
  }
  s->framesPlayed = playedBy(s, nowNanos());
  if (s->config.data) s->framesPlayed = s->framesWritten;
  setState(s, to);
  pthread_mutex_unlock(&s->lock);
  joinPlayer(s);
  return AAUDIO_OK;
}

EXPORT aaudio_result_t AAudioStream_requestPause(AAudioStream* s) {
  return halt(s, AAUDIO_STREAM_STATE_PAUSED);
}
EXPORT aaudio_result_t AAudioStream_requestStop(AAudioStream* s) {
  return halt(s, AAUDIO_STREAM_STATE_STOPPED);
}
EXPORT aaudio_result_t AAudioStream_requestFlush(AAudioStream* s) {
  if (!s) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  pthread_mutex_lock(&s->lock);
  aaudio_result_t r = AAUDIO_OK;
  if (s->state == AAUDIO_STREAM_STATE_PAUSED || s->state == AAUDIO_STREAM_STATE_OPEN ||
      s->state == AAUDIO_STREAM_STATE_STOPPED || s->state == AAUDIO_STREAM_STATE_FLUSHED) {
    /* Queued frames are dropped by reading past them: both counters only ever move forward. */
    s->framesPlayed = s->framesWritten;
    setState(s, AAUDIO_STREAM_STATE_FLUSHED);
  } else {
    r = AAUDIO_ERROR_INVALID_STATE;
  }
  pthread_mutex_unlock(&s->lock);
  return r;
}

EXPORT aaudio_result_t AAudioStream_release(AAudioStream* s) {
  return halt(s, AAUDIO_STREAM_STATE_CLOSING);
}

EXPORT aaudio_result_t AAudioStream_close(AAudioStream* s) {
  if (!s) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  halt(s, AAUDIO_STREAM_STATE_CLOSED);
  pthread_cond_destroy(&s->changed);
  pthread_mutex_destroy(&s->lock);
  free(s);
  return AAUDIO_OK;
}

EXPORT aaudio_stream_state_t AAudioStream_getState(AAudioStream* s) {
  if (!s) return AAUDIO_STREAM_STATE_UNINITIALIZED;
  pthread_mutex_lock(&s->lock);
  aaudio_stream_state_t state = s->state;
  pthread_mutex_unlock(&s->lock);
  return state;
}

EXPORT aaudio_result_t AAudioStream_waitForStateChange(AAudioStream* s, aaudio_stream_state_t from,
                                                        aaudio_stream_state_t* next, int64_t timeout) {
  if (!s) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  int64_t deadline = nowNanos() + (timeout > 0 ? timeout : 0);
  struct timespec until = {deadline / 1000000000LL, deadline % 1000000000LL};
  pthread_mutex_lock(&s->lock);
  aaudio_result_t r = AAUDIO_OK;
  while (s->state == from) {
    if (timeout <= 0 || pthread_cond_timedwait(&s->changed, &s->lock, &until) == ETIMEDOUT) {
      if (s->state == from) r = AAUDIO_ERROR_TIMEOUT;
      break;
    }
  }
  if (next) *next = s->state;
  pthread_mutex_unlock(&s->lock);
  return r;
}

/*
 * A blocking write takes as long as playing the frames would: what has not yet played may fill the
 * buffer up to its size, and the rest waits for the device to make room.
 */
EXPORT aaudio_result_t AAudioStream_write(AAudioStream* s, const void* buffer, int32_t frames,
                                          int64_t timeout) {
  (void)buffer;
  if (!s || frames < 0) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  if (s->config.data) return AAUDIO_ERROR_INVALID_STATE;
  int64_t deadline = nowNanos() + (timeout > 0 ? timeout : 0);
  int32_t done = 0;
  while (done < frames) {
    pthread_mutex_lock(&s->lock);
    int64_t now = nowNanos();
    int64_t played = playedBy(s, now);
    int64_t room = s->bufferSize - (s->framesWritten - played);
    int started = s->state == AAUDIO_STREAM_STATE_STARTED;
    if (room > 0) {
      int32_t take = (int32_t)(room < frames - done ? room : frames - done);
      s->framesWritten += take;
      done += take;
      pthread_mutex_unlock(&s->lock);
      continue;
    }
    pthread_mutex_unlock(&s->lock);
    if (!started || timeout <= 0 || now >= deadline) break;
    /* Until a burst has played, or the deadline. */
    int64_t wake = now + (int64_t)BURST * 1000000000LL / s->config.sampleRate;
    sleepUntil(wake < deadline ? wake : deadline);
  }
  return done;
}

EXPORT aaudio_result_t AAudioStream_read(AAudioStream* s, void* buffer, int32_t frames, int64_t timeout) {
  (void)s, (void)buffer, (void)frames, (void)timeout;
  return AAUDIO_ERROR_INVALID_STATE;
}

EXPORT aaudio_result_t AAudioStream_setBufferSizeInFrames(AAudioStream* s, int32_t frames) {
  if (!s) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  if (frames < BURST) frames = BURST;
  if (frames > s->config.capacity) frames = s->config.capacity;
  pthread_mutex_lock(&s->lock);
  s->bufferSize = frames;
  pthread_mutex_unlock(&s->lock);
  return frames;
}

EXPORT int32_t AAudioStream_getBufferSizeInFrames(AAudioStream* s) { return s ? s->bufferSize : 0; }
EXPORT int32_t AAudioStream_getFramesPerBurst(AAudioStream* s) { return s ? BURST : 0; }
EXPORT int32_t AAudioStream_getBufferCapacityInFrames(AAudioStream* s) {
  return s ? s->config.capacity : 0;
}
EXPORT int32_t AAudioStream_getFramesPerDataCallback(AAudioStream* s) {
  return s && s->config.framesPerCallback > 0 ? s->config.framesPerCallback : 0;
}
EXPORT int32_t AAudioStream_getXRunCount(AAudioStream* s) {
  if (!s) return 0;
  pthread_mutex_lock(&s->lock);
  int32_t xruns = s->xruns;
  pthread_mutex_unlock(&s->lock);
  return xruns;
}
EXPORT int32_t AAudioStream_getSampleRate(AAudioStream* s) { return s ? s->config.sampleRate : 0; }
EXPORT int32_t AAudioStream_getChannelCount(AAudioStream* s) { return s ? s->config.channelCount : 0; }
EXPORT int32_t AAudioStream_getSamplesPerFrame(AAudioStream* s) { return s ? s->config.channelCount : 0; }
EXPORT int32_t AAudioStream_getDeviceId(AAudioStream* s) { return s ? 1 : 0; }
EXPORT aaudio_format_t AAudioStream_getFormat(AAudioStream* s) { return s ? s->config.format : 0; }
EXPORT int32_t AAudioStream_getSharingMode(AAudioStream* s) { return s ? s->config.sharingMode : 0; }
EXPORT int32_t AAudioStream_getPerformanceMode(AAudioStream* s) {
  return s ? s->config.performanceMode : 0;
}
EXPORT int32_t AAudioStream_getDirection(AAudioStream* s) { return s ? s->config.direction : 0; }
EXPORT int32_t AAudioStream_getUsage(AAudioStream* s) { return s ? s->config.usage : 0; }
EXPORT int32_t AAudioStream_getContentType(AAudioStream* s) { return s ? s->config.contentType : 0; }
EXPORT int32_t AAudioStream_getInputPreset(AAudioStream* s) { return s ? s->config.inputPreset : 0; }
EXPORT int32_t AAudioStream_getSessionId(AAudioStream* s) { return s ? s->config.sessionId : 0; }
EXPORT int32_t AAudioStream_getAllowedCapturePolicy(AAudioStream* s) { return 0 * !!s; }
EXPORT int AAudioStream_isPrivacySensitive(AAudioStream* s) { return 0 * !!s; }
EXPORT uint32_t AAudioStream_getChannelMask(AAudioStream* s) {
  return s ? (1u << s->config.channelCount) - 1 : 0;
}

EXPORT int64_t AAudioStream_getFramesWritten(AAudioStream* s) {
  if (!s) return 0;
  pthread_mutex_lock(&s->lock);
  int64_t frames = s->framesWritten;
  pthread_mutex_unlock(&s->lock);
  return frames;
}

EXPORT int64_t AAudioStream_getFramesRead(AAudioStream* s) {
  if (!s) return 0;
  pthread_mutex_lock(&s->lock);
  int64_t played = s->config.data ? s->framesPlayed : playedBy(s, nowNanos());
  pthread_mutex_unlock(&s->lock);
  return played;
}

/* Where the device is: the frames played by now, at now. */
EXPORT aaudio_result_t AAudioStream_getTimestamp(AAudioStream* s, clockid_t clock, int64_t* position,
                                                 int64_t* nanos) {
  if (!s || !position || !nanos) return AAUDIO_ERROR_ILLEGAL_ARGUMENT;
  pthread_mutex_lock(&s->lock);
  int started = s->state == AAUDIO_STREAM_STATE_STARTED;
  pthread_mutex_unlock(&s->lock);
  if (!started) return AAUDIO_ERROR_INVALID_STATE;
  struct timespec t;
  clock_gettime(clock, &t);
  *nanos = (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
  *position = AAudioStream_getFramesRead(s);
  return AAUDIO_OK;
}

EXPORT const char* AAudio_convertResultToText(aaudio_result_t r) {
  switch (r) {
    case AAUDIO_OK: return "AAUDIO_OK";
    case AAUDIO_ERROR_ILLEGAL_ARGUMENT: return "AAUDIO_ERROR_ILLEGAL_ARGUMENT";
    case AAUDIO_ERROR_INVALID_STATE: return "AAUDIO_ERROR_INVALID_STATE";
    case AAUDIO_ERROR_TIMEOUT: return "AAUDIO_ERROR_TIMEOUT";
    case AAUDIO_ERROR_NO_MEMORY: return "AAUDIO_ERROR_NO_MEMORY";
    case AAUDIO_ERROR_UNAVAILABLE: return "AAUDIO_ERROR_UNAVAILABLE";
    default: return "AAUDIO_ERROR";
  }
}

EXPORT const char* AAudio_convertStreamStateToText(aaudio_stream_state_t state) {
  static const char* names[] = {"UNINITIALIZED", "UNKNOWN",  "OPEN",    "STARTING", "STARTED",
                                "PAUSING",       "PAUSED",   "FLUSHING", "FLUSHED", "STOPPING",
                                "STOPPED",       "CLOSING",  "CLOSED",  "DISCONNECTED"};
  return state >= 0 && state < (int)(sizeof names / sizeof *names) ? names[state] : "UNKNOWN";
}
