/*
 * libOpenSLES.so for an APK's own (bionic) libraries: OpenSL ES with no audio device. A library
 * that links it for sound (a game engine's mixer: Unity's FMOD, Cocos2d-x's, SDL's) loads, and
 * slCreateEngine answers SL_RESULT_FEATURE_UNSUPPORTED, as on a device without audio output, so
 * the mixer goes on without one (FMOD falls back to its no-sound output and keeps mixing on time).
 *
 * The interface IDs are data a library imports by name: each is a distinct, constant 16-byte value
 * (none is compared with a device's own), so a library's reference to one resolves at load.
 */
#define _GNU_SOURCE
#include <stddef.h>
#include <stdint.h>

#include "report.h"

#define EXPORT __attribute__((visibility("default")))

typedef uint32_t SLresult;
typedef uint32_t SLuint32;
typedef uint32_t SLboolean;
typedef const struct SLInterfaceID_ {
  uint32_t time_low;
  uint16_t time_mid;
  uint16_t time_hi_and_version;
  uint16_t clock_seq;
  uint8_t node[6];
} * SLInterfaceID;
typedef const void* const* SLObjectItf;
typedef struct SLEngineOption_ {
  SLuint32 feature;
  SLuint32 data;
} SLEngineOption;

#define SL_RESULT_PARAMETER_INVALID 0x00000002
#define SL_RESULT_FEATURE_UNSUPPORTED 0x0000000C

#define IID(name, n)                                                                   \
  static const struct SLInterfaceID_ name##_value = {0x5e1a0000u + n, 0x5e1a, 0, 0, \
                                                     {'s', 'i', 'm', 0, 0, n}};      \
  EXPORT const SLInterfaceID name = &name##_value;

IID(SL_IID_NULL, 0)
IID(SL_IID_OBJECT, 1)
IID(SL_IID_AUDIODECODERCAPABILITIES, 2)
IID(SL_IID_AUDIOENCODERCAPABILITIES, 3)
IID(SL_IID_AUDIOENCODER, 4)
IID(SL_IID_AUDIOIODEVICECAPABILITIES, 5)
IID(SL_IID_BASSBOOST, 6)
IID(SL_IID_BUFFERQUEUE, 7)
IID(SL_IID_DEVICEVOLUME, 8)
IID(SL_IID_DYNAMICINTERFACEMANAGEMENT, 9)
IID(SL_IID_DYNAMICSOURCE, 10)
IID(SL_IID_EFFECTSEND, 11)
IID(SL_IID_ENGINE, 12)
IID(SL_IID_ENGINECAPABILITIES, 13)
IID(SL_IID_ENVIRONMENTALREVERB, 14)
IID(SL_IID_EQUALIZER, 15)
IID(SL_IID_LED, 16)
IID(SL_IID_METADATAEXTRACTION, 17)
IID(SL_IID_METADATATRAVERSAL, 18)
IID(SL_IID_MIDIMESSAGE, 19)
IID(SL_IID_MIDIMUTESOLO, 20)
IID(SL_IID_MIDITEMPO, 21)
IID(SL_IID_MIDITIME, 22)
IID(SL_IID_MUTESOLO, 23)
IID(SL_IID_OUTPUTMIX, 24)
IID(SL_IID_PITCH, 25)
IID(SL_IID_PLAY, 26)
IID(SL_IID_PLAYBACKRATE, 27)
IID(SL_IID_PREFETCHSTATUS, 28)
IID(SL_IID_PRESETREVERB, 29)
IID(SL_IID_RATEPITCH, 30)
IID(SL_IID_RECORD, 31)
IID(SL_IID_SEEK, 32)
IID(SL_IID_THREADSYNC, 33)
IID(SL_IID_VIBRA, 34)
IID(SL_IID_VIRTUALIZER, 35)
IID(SL_IID_VISUALIZATION, 36)
IID(SL_IID_VOLUME, 37)
IID(SL_IID_3DCOMMIT, 38)
IID(SL_IID_3DDOPPLER, 39)
IID(SL_IID_3DGROUPING, 40)
IID(SL_IID_3DLOCATION, 41)
IID(SL_IID_3DMACROSCOPIC, 42)
IID(SL_IID_3DSOURCE, 43)
IID(SL_IID_ANDROIDEFFECT, 44)
IID(SL_IID_ANDROIDEFFECTSEND, 45)
IID(SL_IID_ANDROIDEFFECTCAPABILITIES, 46)
IID(SL_IID_ANDROIDCONFIGURATION, 47)
IID(SL_IID_ANDROIDSIMPLEBUFFERQUEUE, 48)
IID(SL_IID_ANDROIDBUFFERQUEUESOURCE, 49)
IID(SL_IID_ANDROIDACOUSTICECHOCANCELLATION, 50)
IID(SL_IID_ANDROIDAUTOMATICGAINCONTROL, 51)
IID(SL_IID_ANDROIDNOISESUPPRESSION, 52)

EXPORT SLresult slCreateEngine(SLObjectItf* engine, SLuint32 numOptions,
                               const SLEngineOption* options, SLuint32 numInterfaces,
                               const SLInterfaceID* interfaceIds,
                               const SLboolean* interfaceRequired) {
  (void)numOptions;
  (void)options;
  (void)numInterfaces;
  (void)interfaceIds;
  (void)interfaceRequired;
  if (engine == NULL) return SL_RESULT_PARAMETER_INVALID;
  *engine = NULL;
  report_error("simulator", "audio",
               "OpenSL ES has no output here: slCreateEngine answered "
               "SL_RESULT_FEATURE_UNSUPPORTED (AAudio, libaaudio.so, plays)");
  return SL_RESULT_FEATURE_UNSUPPORTED;
}

EXPORT SLresult slQueryNumSupportedEngineInterfaces(SLuint32* count) {
  if (count == NULL) return SL_RESULT_PARAMETER_INVALID;
  *count = 0;
  return 0;
}

EXPORT SLresult slQuerySupportedEngineInterfaces(SLuint32 index, SLInterfaceID* id) {
  (void)index;
  if (id == NULL) return SL_RESULT_PARAMETER_INVALID;
  *id = NULL;
  return SL_RESULT_PARAMETER_INVALID;
}
