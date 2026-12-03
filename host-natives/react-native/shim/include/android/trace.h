// libandroid's ATrace (systrace sections), for the host: tracing is off, so every call is a no-op
// (androidshim.cpp).
#pragma once
#include <stdbool.h>
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif
bool ATrace_isEnabled(void);
void ATrace_beginSection(const char* sectionName);
void ATrace_endSection(void);
void ATrace_beginAsyncSection(const char* sectionName, int32_t cookie);
void ATrace_endAsyncSection(const char* sectionName, int32_t cookie);
void ATrace_setCounter(const char* counterName, int64_t counterValue);
#ifdef __cplusplus
}
#endif
