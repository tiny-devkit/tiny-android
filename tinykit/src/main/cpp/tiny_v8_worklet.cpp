#include <jni.h>
#include <android/log.h>

#include <v8.h>
#include <v8-locker.h>

#include <cstddef>
#include <cstdint>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>

#include "tiny_v8_common.h"

#define TINY_WORKLET_LOG_TAG "TinyV8Worklet"
#define WLOGE(...) __android_log_print(ANDROID_LOG_ERROR, TINY_WORKLET_LOG_TAG, __VA_ARGS__)

namespace {

constexpr int32_t kSkylineOk = 0;
constexpr int32_t kSkylineErrInvalidArg = -1;
constexpr int32_t kSkylineErrDecode = -4;
constexpr int32_t kSkylineErrLock = -5;

using AllocZeroedFn = uint8_t *(*)(size_t);

// Identical closure & evaluation semantics to iOS `SkylineWorkletJSCoreEngine.swift`,
// plus code-matched caching so `workletHash == 0` or updated sources never collide.
const char *kWorkletBootstrapJs = R"JS(
globalThis._WORKLET = true;
globalThis.global = globalThis;
globalThis._getCurrentTime = function() { return Date.now(); };
if (typeof globalThis.console !== 'object' || globalThis.console === null) {
  globalThis.console = { log: function(){}, info: function(){}, warn: function(){}, error: function(){}, debug: function(){} };
}
globalThis.__tinyWorkletCache = Object.create(null);
globalThis.__tinyWrapClosure = function(obj, updates) {
  if (!obj || typeof obj !== 'object') return obj;
  if (typeof obj.__tinySharedId === 'number') {
    var sid = obj.__tinySharedId;
    var current = obj.value;
    var proxy = { __tinySharedId: sid };
    Object.defineProperty(proxy, 'value', {
      enumerable: true,
      get: function() { return current; },
      set: function(next) { current = next; updates[String(sid)] = next; }
    });
    return proxy;
  }
  if (Array.isArray(obj)) {
    return obj.map(function(item) { return globalThis.__tinyWrapClosure(item, updates); });
  }
  var out = {};
  var keys = Object.keys(obj);
  for (var i = 0; i < keys.length; i++) {
    out[keys[i]] = globalThis.__tinyWrapClosure(obj[keys[i]], updates);
  }
  return out;
};
globalThis.__tinyEvalWorklet = function(hash, code, closureJson) {
  var cacheKey = (hash && hash !== '0') ? hash : code;
  var entry = globalThis.__tinyWorkletCache[cacheKey];
  if (!entry || entry.code !== code) {
    var fn = new Function('jsThis', 'evt', 'return (' + code + ').call(jsThis, evt);');
    entry = { code: code, fn: fn };
    globalThis.__tinyWorkletCache[cacheKey] = entry;
  }
  var parsed = closureJson ? JSON.parse(closureJson) : {};
  var updates = {};
  if (parsed && typeof parsed === 'object' && 'event' in parsed && 'closure' in parsed) {
    var wrapped = globalThis.__tinyWrapClosure(parsed.closure, updates);
    var evtArg = Object.assign({ detail: parsed.event }, parsed.event);
    var res = entry.fn({ _closure: wrapped }, evtArg);
    if (Object.keys(updates).length > 0) {
      return JSON.stringify({ sharedUpdates: updates });
    }
    return res && typeof res === 'object' ? JSON.stringify(res) : '';
  }
  var result = entry.fn({ _closure: globalThis.__tinyWrapClosure(parsed, updates) }, undefined);
  if (Object.keys(updates).length > 0 && (!result || typeof result !== 'object')) {
    return JSON.stringify({ sharedUpdates: updates });
  }
  return result && typeof result === 'object' ? JSON.stringify(result) : '';
};
)JS";

/**
 * Independent V8 Isolate dedicated to executing compiled `'worklet'` functions
 * synchronously on the Flutter UI thread (`1.ui`) with zero JNI round-trips on the
 * hot path (ADR-0036 Phase 3).
 *
 * Thread safety:
 * - Creation and disposal happen on the Android main thread (`SkylineWindowSession`).
 * - Evaluation runs synchronously on the Flutter UI thread inside Rust
 *   `tiny_skyline_begin_frame` / `tiny_skyline_dispatch_event`.
 * - Every V8 interaction acquires both `mu_` and `v8::Locker`, and `v8::Locker` is
 *   always released before `v8::Isolate::Dispose()`.
 */
struct TinyV8WorkletEngine {
  std::mutex mu;
  bool disposed = false;
  AllocZeroedFn allocZeroed = nullptr;
  std::unique_ptr<v8::ArrayBuffer::Allocator> arrayBufferAllocator;
  v8::Isolate *isolate = nullptr;
  v8::Global<v8::Context> context;
  v8::Global<v8::Function> evalFn;

  static std::unique_ptr<TinyV8WorkletEngine> create(AllocZeroedFn allocFn) {
    tiny_v8::ensureV8Initialized();

    auto engine = std::make_unique<TinyV8WorkletEngine>();
    engine->allocZeroed = allocFn;
    engine->arrayBufferAllocator.reset(v8::ArrayBuffer::Allocator::NewDefaultAllocator());

    v8::Isolate::CreateParams params;
    params.array_buffer_allocator = engine->arrayBufferAllocator.get();
    engine->isolate = v8::Isolate::New(params);
    if (!engine->isolate) {
      WLOGE("v8::Isolate::New returned null for worklet engine");
      return nullptr;
    }

    {
      v8::Locker locker(engine->isolate);
      v8::Isolate::Scope isolateScope(engine->isolate);
      v8::HandleScope handleScope(engine->isolate);

      v8::Local<v8::Context> ctx = v8::Context::New(engine->isolate);
      v8::Context::Scope contextScope(ctx);
      v8::TryCatch tryCatch(engine->isolate);

      v8::Local<v8::String> src =
          v8::String::NewFromUtf8(engine->isolate, kWorkletBootstrapJs, v8::NewStringType::kNormal)
              .ToLocalChecked();
      v8::ScriptOrigin origin(
          engine->isolate,
          v8::String::NewFromUtf8Literal(engine->isolate, "tiny-worklet-bootstrap.js"));
      v8::Local<v8::Script> script;
      if (!v8::Script::Compile(ctx, src, &origin).ToLocal(&script) || script->Run(ctx).IsEmpty()) {
        WLOGE("worklet bootstrap exception: %s",
              tiny_v8::formatV8Exception(engine->isolate, ctx, tryCatch).c_str());
        return nullptr;
      }

      v8::Local<v8::String> fnName =
          v8::String::NewFromUtf8Literal(engine->isolate, "__tinyEvalWorklet");
      v8::Local<v8::Value> fnVal;
      if (!ctx->Global()->Get(ctx, fnName).ToLocal(&fnVal) || !fnVal->IsFunction()) {
        WLOGE("worklet bootstrap missing __tinyEvalWorklet function");
        return nullptr;
      }

      engine->context.Reset(engine->isolate, ctx);
      engine->evalFn.Reset(engine->isolate, fnVal.As<v8::Function>());
    }

    return engine;
  }

  bool evaluate(
      uint64_t hash,
      const char *codePtr,
      size_t codeLen,
      const char *closurePtr,
      size_t closureLen,
      std::string *outJson) {
    std::lock_guard<std::mutex> guard(mu);
    if (disposed || !isolate || context.IsEmpty() || evalFn.IsEmpty()) {
      return false;
    }

    v8::Locker locker(isolate);
    v8::Isolate::Scope isolateScope(isolate);
    v8::HandleScope handleScope(isolate);
    v8::Local<v8::Context> ctx = context.Get(isolate);
    v8::Context::Scope contextScope(ctx);
    v8::TryCatch tryCatch(isolate);

    std::string hashStr = std::to_string(hash);
    v8::Local<v8::String> v8Hash =
        v8::String::NewFromUtf8(
            isolate, hashStr.c_str(), v8::NewStringType::kNormal, static_cast<int>(hashStr.size()))
            .FromMaybe(v8::String::Empty(isolate));
    v8::Local<v8::String> v8Code =
        (codePtr && codeLen > 0)
            ? v8::String::NewFromUtf8(
                  isolate, codePtr, v8::NewStringType::kNormal, static_cast<int>(codeLen))
                  .FromMaybe(v8::String::Empty(isolate))
            : v8::String::Empty(isolate);
    v8::Local<v8::String> v8Closure =
        (closurePtr && closureLen > 0)
            ? v8::String::NewFromUtf8(
                  isolate, closurePtr, v8::NewStringType::kNormal, static_cast<int>(closureLen))
                  .FromMaybe(v8::String::NewFromUtf8Literal(isolate, "{}"))
            : v8::String::NewFromUtf8Literal(isolate, "{}");

    v8::Local<v8::Value> args[3] = {v8Hash, v8Code, v8Closure};
    v8::Local<v8::Function> fn = evalFn.Get(isolate);
    v8::Local<v8::Value> res;
    if (!fn->Call(ctx, ctx->Global(), 3, args).ToLocal(&res)) {
      WLOGE("worklet eval exception (hash=%llu): %s",
            static_cast<unsigned long long>(hash),
            tiny_v8::formatV8Exception(isolate, ctx, tryCatch).c_str());
      return false;
    }

    if (res.IsEmpty() || !res->IsString()) {
      return false;
    }

    v8::String::Utf8Value utf8(isolate, res);
    if (!*utf8 || utf8.length() <= 0) {
      return false;
    }
    outJson->assign(*utf8, static_cast<size_t>(utf8.length()));
    return true;
  }

  void dispose() {
    v8::Isolate *toDispose = nullptr;
    {
      std::lock_guard<std::mutex> guard(mu);
      if (disposed) return;
      disposed = true;
      toDispose = isolate;
      isolate = nullptr;
      if (toDispose) {
        // Release persistent handles while holding v8::Locker; release Locker before Dispose().
        v8::Locker locker(toDispose);
        v8::Isolate::Scope isolateScope(toDispose);
        evalFn.Reset();
        context.Reset();
      }
    }
    if (toDispose) {
      toDispose->Dispose();
    }
    arrayBufferAllocator.reset();
  }

  ~TinyV8WorkletEngine() {
    dispose();
  }
};

/**
 * Pure C ABI trampoline passed to `tiny_skyline_worklet_register_eval_callback`.
 * Executes synchronously on Flutter's UI thread (`1.ui`) with zero JVM/JNI overhead.
 */
extern "C" int32_t tiny_v8_worklet_eval_trampoline(
    uint64_t worklet_hash,
    const uint8_t *code_ptr,
    size_t code_len,
    const uint8_t *closure_ptr,
    size_t closure_len,
    uint8_t **out_ptr,
    size_t *out_len,
    void *user_data) {
  if (!user_data || !out_ptr || !out_len) {
    return kSkylineErrInvalidArg;
  }
  *out_ptr = nullptr;
  *out_len = 0;

  auto *engine = static_cast<TinyV8WorkletEngine *>(user_data);
  if (!engine->allocZeroed) {
    return kSkylineErrInvalidArg;
  }

  std::string resultJson;
  const char *code = reinterpret_cast<const char *>(code_ptr);
  const char *closure = reinterpret_cast<const char *>(closure_ptr);
  if (!engine->evaluate(worklet_hash, code, code_len, closure, closure_len, &resultJson)
      || resultJson.empty()) {
    return kSkylineErrDecode;
  }

  uint8_t *nativeBuf = engine->allocZeroed(resultJson.size());
  if (!nativeBuf) {
    return kSkylineErrLock;
  }
  std::memcpy(nativeBuf, resultJson.data(), resultJson.size());
  *out_ptr = nativeBuf;
  *out_len = resultJson.size();
  return kSkylineOk;
}

} // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_tinydevkit_tinykit_skyline_V8WorkletNative_nativeCreate(
    JNIEnv *,
    jclass,
    jlong allocZeroedAddress) {
  auto allocFn = reinterpret_cast<AllocZeroedFn>(static_cast<uintptr_t>(allocZeroedAddress));
  auto engine = TinyV8WorkletEngine::create(allocFn);
  if (!engine) return 0;
  return reinterpret_cast<jlong>(engine.release());
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_tinydevkit_tinykit_skyline_V8WorkletNative_nativeTrampolineAddress(
    JNIEnv *,
    jclass) {
  return static_cast<jlong>(reinterpret_cast<uintptr_t>(&tiny_v8_worklet_eval_trampoline));
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_tinydevkit_tinykit_skyline_V8WorkletNative_nativeEvaluate(
    JNIEnv *env,
    jclass,
    jlong handle,
    jlong hash,
    jstring jCode,
    jstring jClosureJson) {
  auto *engine = reinterpret_cast<TinyV8WorkletEngine *>(static_cast<uintptr_t>(handle));
  if (!engine) return nullptr;

  std::string code;
  if (jCode) {
    const char *utf = env->GetStringUTFChars(jCode, nullptr);
    if (utf) {
      code.assign(utf);
      env->ReleaseStringUTFChars(jCode, utf);
    }
  }
  std::string closure = "{}";
  if (jClosureJson) {
    const char *utf = env->GetStringUTFChars(jClosureJson, nullptr);
    if (utf) {
      closure.assign(utf);
      env->ReleaseStringUTFChars(jClosureJson, utf);
    }
  }

  std::string outJson;
  if (!engine->evaluate(
          static_cast<uint64_t>(hash),
          code.data(),
          code.size(),
          closure.data(),
          closure.size(),
          &outJson)) {
    return nullptr;
  }
  return env->NewStringUTF(outJson.c_str());
}

extern "C" JNIEXPORT void JNICALL
Java_com_tinydevkit_tinykit_skyline_V8WorkletNative_nativeDestroy(
    JNIEnv *,
    jclass,
    jlong handle) {
  auto *engine = reinterpret_cast<TinyV8WorkletEngine *>(static_cast<uintptr_t>(handle));
  if (!engine) return;
  delete engine;
}
