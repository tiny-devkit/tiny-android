#pragma once

#include <jni.h>
#include <libplatform/libplatform.h>
#include <v8.h>

#include <cstdint>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

namespace tiny_v8 {

// Process-wide V8 platform + embedded snapshot initialization shared by both
// `V8ServiceEngine` (service thread) and `SkylineWorkletV8Engine` (UI thread).
void ensureV8Initialized();

v8::Local<v8::String> jstringToV8String(JNIEnv *env, v8::Isolate *isolate, jstring jstr);
jstring v8StringToJstring(JNIEnv *env, v8::Isolate *isolate, v8::Local<v8::String> str);
std::string formatV8Exception(
    v8::Isolate *isolate,
    v8::Local<v8::Context> context,
    const v8::TryCatch &tryCatch);

} // namespace tiny_v8
