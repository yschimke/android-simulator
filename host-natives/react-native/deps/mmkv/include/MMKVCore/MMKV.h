// react-native-mmkv's cpp/MMKVTypes.hpp takes its Android branch only with __ANDROID__, which the
// host build does not define; its other branch includes <MMKVCore/MMKV.h> and expects MMKV's types
// in namespace mmkv, as on iOS. This header is that branch's include for the host: MMKV's POSIX
// core (its types in the global namespace, as on Android), brought into mmkv:: exactly as the
// Android branch does.
#pragma once
#include <MMKV/MMKV.h>

// On Android, bring global namespace types into mmkv namespace for consistency
namespace mmkv {
using MMKV = ::MMKV;
using MMKVMode = ::MMKVMode;
using MMKVLogLevel = ::MMKVLogLevel;

// Constants - bring into mmkv namespace
constexpr auto MMKVLogDebug = ::MMKVLogDebug;
constexpr auto MMKVLogInfo = ::MMKVLogInfo;
constexpr auto MMKVLogWarning = ::MMKVLogWarning;
constexpr auto MMKVLogError = ::MMKVLogError;
constexpr auto MMKVLogNone = ::MMKVLogNone;

constexpr auto MMKV_SINGLE_PROCESS = ::MMKV_SINGLE_PROCESS;
constexpr auto MMKV_MULTI_PROCESS = ::MMKV_MULTI_PROCESS;
constexpr auto MMKV_READ_ONLY = ::MMKVMode::MMKV_READ_ONLY;
} // namespace mmkv

