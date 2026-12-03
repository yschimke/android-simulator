// libandroid's HardwareBuffer <-> AHardwareBuffer conversions, for the host (see hardware_buffer.h).
#pragma once
#include <android/hardware_buffer.h>
#include <jni.h>
#ifdef __cplusplus
extern "C" {
#endif
AHardwareBuffer* AHardwareBuffer_fromHardwareBuffer(JNIEnv* env, jobject hardwareBufferObj);
jobject AHardwareBuffer_toHardwareBuffer(JNIEnv* env, AHardwareBuffer* hardwareBuffer);
#ifdef __cplusplus
}
#endif
