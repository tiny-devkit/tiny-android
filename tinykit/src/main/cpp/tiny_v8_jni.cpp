#include <jni.h>
#include <android/log.h>

#include <libplatform/libplatform.h>
#include <v8.h>

#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "tiny_v8_common.h"
#include "v8_snapshot_blob.h"

#define TINY_V8_LOG_TAG "TinyV8"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TINY_V8_LOG_TAG, __VA_ARGS__)

namespace tiny_v8 {

namespace {
std::once_flag g_v8InitOnce;
std::unique_ptr<v8::Platform> g_v8Platform;
v8::StartupData g_v8SnapshotBlob{nullptr, 0};
} // namespace

void ensureV8Initialized() {
  std::call_once(g_v8InitOnce, []() {
    if (kV8SnapshotBlobSize > 0) {
      g_v8SnapshotBlob.data = reinterpret_cast<const char *>(kV8SnapshotBlobData);
      g_v8SnapshotBlob.raw_size = static_cast<int>(kV8SnapshotBlobSize);
      v8::V8::SetSnapshotDataBlob(&g_v8SnapshotBlob);
    }
    g_v8Platform = v8::platform::NewDefaultPlatform();
    v8::V8::InitializePlatform(g_v8Platform.get());
    v8::V8::Initialize();
  });
}

// Direct lossless UTF-16 conversion between Java jstring and v8::String (no Modified UTF-8 corruption).
v8::Local<v8::String> jstringToV8String(JNIEnv *env, v8::Isolate *isolate, jstring jstr) {
  if (!jstr) return v8::String::Empty(isolate);
  const jsize len = env->GetStringLength(jstr);
  if (len == 0) return v8::String::Empty(isolate);
  const jchar *chars = env->GetStringChars(jstr, nullptr);
  if (!chars) return v8::String::Empty(isolate);
  v8::Local<v8::String> out =
      v8::String::NewFromTwoByte(
          isolate,
          reinterpret_cast<const uint16_t *>(chars),
          v8::NewStringType::kNormal,
          static_cast<int>(len))
          .FromMaybe(v8::String::Empty(isolate));
  env->ReleaseStringChars(jstr, chars);
  return out;
}

jstring v8StringToJstring(JNIEnv *env, v8::Isolate *isolate, v8::Local<v8::String> str) {
  if (str.IsEmpty()) return env->NewString(nullptr, 0);
  const int len = str->Length();
  if (len <= 0) return env->NewString(nullptr, 0);
  std::vector<uint16_t> buf(static_cast<size_t>(len));
  str->Write(isolate, buf.data(), 0, len, v8::String::NO_NULL_TERMINATION);
  return env->NewString(reinterpret_cast<const jchar *>(buf.data()), static_cast<jsize>(len));
}

std::string formatV8Exception(
    v8::Isolate *isolate,
    v8::Local<v8::Context> context,
    const v8::TryCatch &tryCatch) {
  v8::HandleScope scope(isolate);
  std::string out;
  v8::Local<v8::Value> stackTrace;
  if (tryCatch.StackTrace(context).ToLocal(&stackTrace) && stackTrace->IsString()) {
    v8::String::Utf8Value utf8(isolate, stackTrace);
    if (*utf8) out.assign(*utf8, static_cast<size_t>(utf8.length()));
  }
  if (out.empty()) {
    v8::String::Utf8Value excUtf8(isolate, tryCatch.Exception());
    if (*excUtf8) out.assign(*excUtf8, static_cast<size_t>(excUtf8.length()));
  }
  if (out.empty()) {
    out = "Unknown V8 exception";
  }
  v8::Local<v8::Message> msg = tryCatch.Message();
  if (!msg.IsEmpty()) {
    v8::String::Utf8Value resName(isolate, msg->GetScriptOrigin().ResourceName());
    int line = msg->GetLineNumber(context).FromMaybe(0);
    if (*resName && out.find(*resName) == std::string::npos) {
      out += " (" + std::string(*resName) + ":" + std::to_string(line) + ")";
    }
  }
  return out;
}

} // namespace tiny_v8

namespace {

using tiny_v8::ensureV8Initialized;
using tiny_v8::formatV8Exception;
using tiny_v8::jstringToV8String;
using tiny_v8::v8StringToJstring;

jstring v8ValueToJstring(
    JNIEnv *env,
    v8::Isolate *isolate,
    v8::Local<v8::Context> context,
    v8::Local<v8::Value> val) {
  if (val.IsEmpty() || val->IsUndefined() || val->IsNull()) {
    return env->NewString(nullptr, 0);
  }
  if (val->IsString()) {
    return v8StringToJstring(env, isolate, val.As<v8::String>());
  }
  if (val->IsBoolean()) {
    const char *s = val->BooleanValue(isolate) ? "true" : "false";
    return env->NewStringUTF(s);
  }
  if (val->IsNumber()) {
    double d = val->NumberValue(context).FromMaybe(0.0);
    if (static_cast<double>(static_cast<int64_t>(d)) == d) {
      std::string s = std::to_string(static_cast<int64_t>(d));
      return env->NewStringUTF(s.c_str());
    }
  }
  v8::Local<v8::String> str;
  if (val->ToString(context).ToLocal(&str)) {
    return v8StringToJstring(env, isolate, str);
  }
  return env->NewString(nullptr, 0);
}

void throwRuntimeException(JNIEnv *env, const std::string &msg) {
  jclass cls = env->FindClass("java/lang/RuntimeException");
  if (cls) {
    env->ThrowNew(cls, msg.c_str());
    env->DeleteLocalRef(cls);
  }
}

enum class ReturnKind { Void, String, Int };

struct TinyV8Instance;

struct HostFnBinding {
  TinyV8Instance *inst;
  std::string name;
  ReturnKind returnKind;
};

struct TinyV8Instance {
  JavaVM *jvm = nullptr;
  jobject callbackGlobalRef = nullptr;
  jmethodID onHostCallMethod = nullptr;
  jmethodID onBinaryCallMethod = nullptr;
  jclass stringClass = nullptr;

  std::unique_ptr<v8::ArrayBuffer::Allocator> arrayBufferAllocator;
  v8::Isolate *isolate = nullptr;
  v8::Global<v8::Context> context;
  v8::Global<v8::Function> receiveFrameFn;
  v8::Global<v8::Function> fireTimerFn;
  std::vector<std::unique_ptr<HostFnBinding>> bindings;

  JNIEnv *getEnv() const {
    if (!jvm) return nullptr;
    JNIEnv *env = nullptr;
    if (jvm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK) {
      return env;
    }
    return nullptr;
  }
};

void hostFunctionCallback(const v8::FunctionCallbackInfo<v8::Value> &info) {
  v8::Isolate *isolate = info.GetIsolate();
  auto *binding = static_cast<HostFnBinding *>(info.Data().As<v8::External>()->Value());
  if (!binding || !binding->inst) return;
  TinyV8Instance *inst = binding->inst;

  JNIEnv *env = inst->getEnv();
  if (!env || !inst->callbackGlobalRef || !inst->onHostCallMethod) return;

  v8::Local<v8::Context> context = isolate->GetCurrentContext();
  const int argc = info.Length();
  jobjectArray jArgs = env->NewObjectArray(argc, inst->stringClass, nullptr);
  for (int i = 0; i < argc; ++i) {
    jstring jVal = v8ValueToJstring(env, isolate, context, info[i]);
    env->SetObjectArrayElement(jArgs, i, jVal);
    env->DeleteLocalRef(jVal);
  }
  jstring jName = env->NewStringUTF(binding->name.c_str());
  jstring jRes = static_cast<jstring>(
      env->CallObjectMethod(inst->callbackGlobalRef, inst->onHostCallMethod, jName, jArgs));
  env->DeleteLocalRef(jName);
  env->DeleteLocalRef(jArgs);

  if (env->ExceptionCheck()) {
    env->ExceptionDescribe();
    env->ExceptionClear();
    if (jRes) env->DeleteLocalRef(jRes);
    return;
  }

  if (binding->returnKind == ReturnKind::Void) {
    if (jRes) env->DeleteLocalRef(jRes);
    return;
  }

  if (binding->returnKind == ReturnKind::Int) {
    int32_t outInt = 0;
    if (jRes) {
      const char *utf = env->GetStringUTFChars(jRes, nullptr);
      if (utf) {
        try {
          outInt = std::stoi(utf);
        } catch (...) {
          outInt = 0;
        }
        env->ReleaseStringUTFChars(jRes, utf);
      }
      env->DeleteLocalRef(jRes);
    }
    info.GetReturnValue().Set(v8::Integer::New(isolate, outInt));
    return;
  }

  v8::Local<v8::String> retStr = jRes ? jstringToV8String(env, isolate, jRes) : v8::String::Empty(isolate);
  if (jRes) env->DeleteLocalRef(jRes);
  info.GetReturnValue().Set(retStr);
}

void binarySkylineCallback(const v8::FunctionCallbackInfo<v8::Value> &info) {
  if (info.Length() < 2) return;
  v8::Isolate *isolate = info.GetIsolate();
  auto *inst = static_cast<TinyV8Instance *>(info.Data().As<v8::External>()->Value());
  if (!inst) return;
  JNIEnv *env = inst->getEnv();
  if (!env || !inst->callbackGlobalRef || !inst->onBinaryCallMethod) return;

  v8::Local<v8::Context> context = isolate->GetCurrentContext();
  jstring jPageId = v8ValueToJstring(env, isolate, context, info[0]);

  const uint8_t *ptr = nullptr;
  size_t byteOffset = 0;
  size_t byteLen = 0;
  std::shared_ptr<v8::BackingStore> backingStore;

  if (info[1]->IsArrayBufferView()) {
    v8::Local<v8::ArrayBufferView> view = info[1].As<v8::ArrayBufferView>();
    backingStore = view->Buffer()->GetBackingStore();
    if (backingStore && backingStore->Data()) {
      ptr = static_cast<const uint8_t *>(backingStore->Data());
      byteOffset = view->ByteOffset();
      byteLen = view->ByteLength();
    }
  } else if (info[1]->IsArrayBuffer()) {
    v8::Local<v8::ArrayBuffer> ab = info[1].As<v8::ArrayBuffer>();
    backingStore = ab->GetBackingStore();
    if (backingStore && backingStore->Data()) {
      ptr = static_cast<const uint8_t *>(backingStore->Data());
      byteLen = backingStore->ByteLength();
    }
  }

  if (ptr && byteLen > 0) {
    jbyteArray jBytes = env->NewByteArray(static_cast<jsize>(byteLen));
    env->SetByteArrayRegion(
        jBytes, 0, static_cast<jsize>(byteLen),
        reinterpret_cast<const jbyte *>(ptr + byteOffset));
    env->CallVoidMethod(inst->callbackGlobalRef, inst->onBinaryCallMethod, jPageId, jBytes);
    env->DeleteLocalRef(jBytes);
    env->DeleteLocalRef(jPageId);
    if (env->ExceptionCheck()) {
      env->ExceptionDescribe();
      env->ExceptionClear();
    }
    return;
  }

  // Fallback if caller passed base64 string
  if (info[1]->IsString() && inst->onHostCallMethod) {
    jobjectArray jArgs = env->NewObjectArray(2, inst->stringClass, nullptr);
    jstring jB64 = v8StringToJstring(env, isolate, info[1].As<v8::String>());
    env->SetObjectArrayElement(jArgs, 0, jPageId);
    env->SetObjectArrayElement(jArgs, 1, jB64);
    jstring jName = env->NewStringUTF("__tinySkylineApplyOpsBinaryB64");
    jstring jRes = static_cast<jstring>(
        env->CallObjectMethod(inst->callbackGlobalRef, inst->onHostCallMethod, jName, jArgs));
    if (jRes) env->DeleteLocalRef(jRes);
    env->DeleteLocalRef(jName);
    env->DeleteLocalRef(jB64);
    env->DeleteLocalRef(jArgs);
    if (env->ExceptionCheck()) {
      env->ExceptionDescribe();
      env->ExceptionClear();
    }
  }
  env->DeleteLocalRef(jPageId);
}

void installHostFunction(
    TinyV8Instance *inst,
    v8::Isolate *isolate,
    v8::Local<v8::ObjectTemplate> globalTpl,
    const char *name,
    ReturnKind returnKind) {
  auto binding = std::make_unique<HostFnBinding>(HostFnBinding{inst, name, returnKind});
  HostFnBinding *rawPtr = binding.get();
  inst->bindings.push_back(std::move(binding));

  v8::Local<v8::FunctionTemplate> fnTpl = v8::FunctionTemplate::New(
      isolate,
      hostFunctionCallback,
      v8::External::New(isolate, rawPtr));
  globalTpl->Set(
      v8::String::NewFromUtf8(isolate, name, v8::NewStringType::kInternalized).ToLocalChecked(),
      fnTpl);
}

} // namespace

extern "C" JNIEXPORT jint JNICALL
Java_com_tinydevkit_tinykit_service_V8Native_nativeCachedDataVersionTag(
    JNIEnv *,
    jclass) {
  ensureV8Initialized();
  return static_cast<jint>(v8::ScriptCompiler::CachedDataVersionTag());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_tinydevkit_tinykit_service_V8Native_nativeCreate(
    JNIEnv *env,
    jclass,
    jobject callbackObj,
    jboolean enableSyncHostCall,
    jboolean enableSkylineBridge) {
  ensureV8Initialized();

  auto inst = std::make_unique<TinyV8Instance>();
  if (env->GetJavaVM(&inst->jvm) != JNI_OK) {
    throwRuntimeException(env, "Failed to obtain JavaVM");
    return 0;
  }
  inst->callbackGlobalRef = env->NewGlobalRef(callbackObj);
  jclass cbClass = env->GetObjectClass(callbackObj);
  inst->onHostCallMethod = env->GetMethodID(
      cbClass, "onHostCall", "(Ljava/lang/String;[Ljava/lang/String;)Ljava/lang/String;");
  inst->onBinaryCallMethod = env->GetMethodID(
      cbClass, "onBinaryCall", "(Ljava/lang/String;[B)V");
  env->DeleteLocalRef(cbClass);

  jclass localStrClass = env->FindClass("java/lang/String");
  inst->stringClass = static_cast<jclass>(env->NewGlobalRef(localStrClass));
  env->DeleteLocalRef(localStrClass);

  if (!inst->onHostCallMethod || !inst->onBinaryCallMethod) {
    env->DeleteGlobalRef(inst->callbackGlobalRef);
    env->DeleteGlobalRef(inst->stringClass);
    throwRuntimeException(env, "Failed to resolve V8NativeCallback methods");
    return 0;
  }

  inst->arrayBufferAllocator.reset(v8::ArrayBuffer::Allocator::NewDefaultAllocator());
  v8::Isolate::CreateParams params;
  params.array_buffer_allocator = inst->arrayBufferAllocator.get();
  inst->isolate = v8::Isolate::New(params);
  if (!inst->isolate) {
    env->DeleteGlobalRef(inst->callbackGlobalRef);
    env->DeleteGlobalRef(inst->stringClass);
    throwRuntimeException(env, "v8::Isolate::New returned null");
    return 0;
  }

  {
    v8::Isolate *isolate = inst->isolate;
    v8::Isolate::Scope isolateScope(isolate);
    v8::HandleScope handleScope(isolate);

    v8::Local<v8::ObjectTemplate> globalTpl = v8::ObjectTemplate::New(isolate);

    installHostFunction(inst.get(), isolate, globalTpl, "__tinySend", ReturnKind::Void);
    installHostFunction(inst.get(), isolate, globalTpl, "__tinyLog", ReturnKind::Void);
    installHostFunction(inst.get(), isolate, globalTpl, "__tinyError", ReturnKind::Void);
    installHostFunction(inst.get(), isolate, globalTpl, "__tinyServiceStarted", ReturnKind::Void);
    installHostFunction(inst.get(), isolate, globalTpl, "__tinySchedule", ReturnKind::Void);
    installHostFunction(inst.get(), isolate, globalTpl, "__tinyCancelTimer", ReturnKind::Void);
    installHostFunction(inst.get(), isolate, globalTpl, "__tinyCanvasSend", ReturnKind::Void);
    installHostFunction(inst.get(), isolate, globalTpl, "__tinyCanvasMeasureText", ReturnKind::String);

    if (enableSyncHostCall) {
      installHostFunction(inst.get(), isolate, globalTpl, "__tinySyncHostCall", ReturnKind::String);
    }

    if (enableSkylineBridge) {
      installHostFunction(inst.get(), isolate, globalTpl, "__tinySkylineClearStyles", ReturnKind::Void);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinySkylineAppendStyle", ReturnKind::Void);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinySkylineApplyOpsBinaryB64", ReturnKind::Void);
      globalTpl->Set(
          v8::String::NewFromUtf8(isolate, "__tinySkylineApplyOpsBinary", v8::NewStringType::kInternalized)
              .ToLocalChecked(),
          v8::FunctionTemplate::New(isolate, binarySkylineCallback, v8::External::New(isolate, inst.get())));
      installHostFunction(inst.get(), isolate, globalTpl, "__tinySkylineFlush", ReturnKind::Void);

      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletCreateShared", ReturnKind::Int);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletGetShared", ReturnKind::String);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletSetShared", ReturnKind::Void);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletStartAnim", ReturnKind::Void);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletCancelAnim", ReturnKind::Void);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletRegisterMapper", ReturnKind::Int);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletUnregisterMapper", ReturnKind::Void);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletRegisterEventBinding", ReturnKind::Void);
      installHostFunction(inst.get(), isolate, globalTpl, "__tinyWorkletUnregisterEventBinding", ReturnKind::Void);
    }

    v8::Local<v8::Context> ctx = v8::Context::New(isolate, nullptr, globalTpl);
    inst->context.Reset(isolate, ctx);
  }

  return reinterpret_cast<jlong>(inst.release());
}

extern "C" JNIEXPORT void JNICALL
Java_com_tinydevkit_tinykit_service_V8Native_nativeSetJsonGlobal(
    JNIEnv *env,
    jclass,
    jlong handle,
    jstring jName,
    jstring jJson) {
  auto *inst = reinterpret_cast<TinyV8Instance *>(handle);
  if (!inst || !inst->isolate) return;

  v8::Isolate *isolate = inst->isolate;
  v8::Isolate::Scope isolateScope(isolate);
  v8::HandleScope handleScope(isolate);
  v8::Local<v8::Context> context = inst->context.Get(isolate);
  v8::Context::Scope contextScope(context);
  v8::TryCatch tryCatch(isolate);

  v8::Local<v8::String> nameStr = jstringToV8String(env, isolate, jName);
  v8::Local<v8::String> jsonStr = jstringToV8String(env, isolate, jJson);

  v8::Local<v8::Value> parsed;
  if (!v8::JSON::Parse(context, jsonStr).ToLocal(&parsed)) {
    throwRuntimeException(env, formatV8Exception(isolate, context, tryCatch));
    return;
  }

  if (context->Global()->Set(context, nameStr, parsed).IsNothing()) {
    throwRuntimeException(env, formatV8Exception(isolate, context, tryCatch));
  }
}

extern "C" JNIEXPORT jbyteArray JNICALL
Java_com_tinydevkit_tinykit_service_V8Native_nativeEvaluate(
    JNIEnv *env,
    jclass,
    jlong handle,
    jstring jSource,
    jstring jSourceUrl,
    jbyteArray jCachedData,
    jboolean produceCodeCache) {
  auto *inst = reinterpret_cast<TinyV8Instance *>(handle);
  if (!inst || !inst->isolate) return nullptr;

  v8::Isolate *isolate = inst->isolate;
  v8::Isolate::Scope isolateScope(isolate);
  v8::HandleScope handleScope(isolate);
  v8::Local<v8::Context> context = inst->context.Get(isolate);
  v8::Context::Scope contextScope(context);
  v8::TryCatch tryCatch(isolate);

  v8::Local<v8::String> sourceStr = jstringToV8String(env, isolate, jSource);
  v8::Local<v8::String> urlStr = jstringToV8String(env, isolate, jSourceUrl);
  v8::ScriptOrigin origin(isolate, urlStr);

  v8::ScriptCompiler::CachedData *cachedData = nullptr;
  v8::ScriptCompiler::CompileOptions compileOptions = v8::ScriptCompiler::kNoCompileOptions;
  if (jCachedData) {
    const jsize len = env->GetArrayLength(jCachedData);
    if (len > 0) {
      auto *buf = new uint8_t[static_cast<size_t>(len)];
      env->GetByteArrayRegion(jCachedData, 0, len, reinterpret_cast<jbyte *>(buf));
      cachedData = new v8::ScriptCompiler::CachedData(
          buf, static_cast<int>(len), v8::ScriptCompiler::CachedData::BufferOwned);
      compileOptions = v8::ScriptCompiler::kConsumeCodeCache;
    }
  }

  v8::ScriptCompiler::Source scriptSource(sourceStr, origin, cachedData);
  v8::Local<v8::UnboundScript> unboundScript;
  if (!v8::ScriptCompiler::CompileUnboundScript(isolate, &scriptSource, compileOptions)
           .ToLocal(&unboundScript)) {
    throwRuntimeException(env, formatV8Exception(isolate, context, tryCatch));
    return nullptr;
  }

  const bool cacheHit = (cachedData != nullptr && !scriptSource.GetCachedData()->rejected);

  v8::Local<v8::Script> script = unboundScript->BindToCurrentContext();
  if (script->Run(context).IsEmpty()) {
    throwRuntimeException(env, formatV8Exception(isolate, context, tryCatch));
    return nullptr;
  }
  isolate->PerformMicrotaskCheckpoint();

  if (produceCodeCache && !cacheHit) {
    std::unique_ptr<v8::ScriptCompiler::CachedData> produced(
        v8::ScriptCompiler::CreateCodeCache(unboundScript));
    if (produced && produced->data && produced->length > 0) {
      jbyteArray out = env->NewByteArray(static_cast<jsize>(produced->length));
      env->SetByteArrayRegion(
          out, 0, static_cast<jsize>(produced->length),
          reinterpret_cast<const jbyte *>(produced->data));
      return out;
    }
  }
  return nullptr;
}

extern "C" JNIEXPORT void JNICALL
Java_com_tinydevkit_tinykit_service_V8Native_nativeCallReceiveFrame(
    JNIEnv *env,
    jclass,
    jlong handle,
    jstring jFrameJson) {
  auto *inst = reinterpret_cast<TinyV8Instance *>(handle);
  if (!inst || !inst->isolate) return;

  v8::Isolate *isolate = inst->isolate;
  v8::Isolate::Scope isolateScope(isolate);
  v8::HandleScope handleScope(isolate);
  v8::Local<v8::Context> context = inst->context.Get(isolate);
  v8::Context::Scope contextScope(context);
  v8::TryCatch tryCatch(isolate);

  if (inst->receiveFrameFn.IsEmpty()) {
    v8::Local<v8::String> key =
        v8::String::NewFromUtf8Literal(isolate, "__tinyReceiveFrame");
    v8::Local<v8::Value> fnVal;
    if (context->Global()->Get(context, key).ToLocal(&fnVal) && fnVal->IsFunction()) {
      inst->receiveFrameFn.Reset(isolate, fnVal.As<v8::Function>());
    }
  }
  if (inst->receiveFrameFn.IsEmpty()) return;

  v8::Local<v8::Function> fn = inst->receiveFrameFn.Get(isolate);
  v8::Local<v8::Value> arg = jstringToV8String(env, isolate, jFrameJson);
  if (fn->Call(context, context->Global(), 1, &arg).IsEmpty()) {
    throwRuntimeException(env, formatV8Exception(isolate, context, tryCatch));
    return;
  }
  isolate->PerformMicrotaskCheckpoint();
}

extern "C" JNIEXPORT void JNICALL
Java_com_tinydevkit_tinykit_service_V8Native_nativeCallFireTimer(
    JNIEnv *env,
    jclass,
    jlong handle,
    jint timerId) {
  auto *inst = reinterpret_cast<TinyV8Instance *>(handle);
  if (!inst || !inst->isolate) return;

  v8::Isolate *isolate = inst->isolate;
  v8::Isolate::Scope isolateScope(isolate);
  v8::HandleScope handleScope(isolate);
  v8::Local<v8::Context> context = inst->context.Get(isolate);
  v8::Context::Scope contextScope(context);
  v8::TryCatch tryCatch(isolate);

  if (inst->fireTimerFn.IsEmpty()) {
    v8::Local<v8::String> key =
        v8::String::NewFromUtf8Literal(isolate, "__tinyFireTimer");
    v8::Local<v8::Value> fnVal;
    if (context->Global()->Get(context, key).ToLocal(&fnVal) && fnVal->IsFunction()) {
      inst->fireTimerFn.Reset(isolate, fnVal.As<v8::Function>());
    }
  }
  if (inst->fireTimerFn.IsEmpty()) return;

  v8::Local<v8::Function> fn = inst->fireTimerFn.Get(isolate);
  v8::Local<v8::Value> arg = v8::Integer::New(isolate, static_cast<int32_t>(timerId));
  if (fn->Call(context, context->Global(), 1, &arg).IsEmpty()) {
    throwRuntimeException(env, formatV8Exception(isolate, context, tryCatch));
    return;
  }
  isolate->PerformMicrotaskCheckpoint();
}

extern "C" JNIEXPORT void JNICALL
Java_com_tinydevkit_tinykit_service_V8Native_nativeDestroy(
    JNIEnv *env,
    jclass,
    jlong handle) {
  auto *inst = reinterpret_cast<TinyV8Instance *>(handle);
  if (!inst) return;

  inst->receiveFrameFn.Reset();
  inst->fireTimerFn.Reset();
  inst->context.Reset();
  if (inst->isolate) {
    inst->isolate->Dispose();
    inst->isolate = nullptr;
  }
  inst->arrayBufferAllocator.reset();
  inst->bindings.clear();

  if (inst->callbackGlobalRef) {
    env->DeleteGlobalRef(inst->callbackGlobalRef);
    inst->callbackGlobalRef = nullptr;
  }
  if (inst->stringClass) {
    env->DeleteGlobalRef(inst->stringClass);
    inst->stringClass = nullptr;
  }
  delete inst;
}
