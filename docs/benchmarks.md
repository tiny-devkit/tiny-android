# Tiny Android 真机实测数据（Benchmarks）

本文件留档 `tiny-android`（Tiny Explorer）在物理 Android 真机上的体积与性能实测基线，完整记录了从 QuickJS → Hermes V1 → **Google V8 11.0（JIT + V8 Code Cache）** 的演进数据，用于后续迭代回归对照。

## 测试环境

| 项目 | 配置 |
| --- | --- |
| 测试机型 | OPPO R11s（Snapdragon 660, 60Hz, `arm64-v8a`） |
| 系统与 WebView | Android 8.1.0（API 27），系统 WebView Chrome 62.0.3202.84 |
| 目标小程序 | `parity-demo`（61 页，WebView / Skyline 双渲染对拍基准） |
| 当前原生构建基线 | Flutter Skyline Release AOT + Rust `tiny-host-core-ffi`（stripped）+ **Google V8 11.0**（`v8-android-jit-nointl@11.110.3`，Sparkplug + TurboFan JIT + V8 Code Cache + 内嵌 Snapshot） |

---

## 1. APK 体积演进（`arm64-v8a`）

| 阶段 | `app-debug.apk` | `app-release.apk` | 关键变化 |
| --- | ---: | ---: | --- |
| 初始基线（Flutter Debug AAR + `material-icons-extended` + 未 strip + 多 ABI） | 164.77 MB（解压 495.54 MB） | — | `libflutter.so`（Debug）128.17 MB + `kernel_blob.bin` 12.75 MB + `classes*.dex` 17.12 MB |
| 体积优化后（Flutter Release AOT + NDK strip + 移除 `material-icons-extended` + R8 + 单 ABI，QuickJS） | 22.1 MB | **11.92 MB** | `libflutter.so` 5.15 MB、`libtiny_host_core_ffi.so` 1.97 MB、`classes.dex` 1.80 MB、`libapp.so` 1.31 MB、`libquickjs.so` 0.33 MB |
| 过渡验证（Meta Hermes V1 + Tiny 图标 + Spring 动效） | 23 MB | **13.27 MB** | `libhermesvm.so`（2.56 MB raw）+ `libjsi.so`（401 KB raw）+ `libtiny_hermes_jni.so` + `fbjni`；较 QuickJS 净增 1.35 MB |
| **当前基线：Google V8 11.0 JIT + Code Cache（替换 Hermes）** | — | **18.12 MB** | `libv8android.so`（6.10 MB comp / 17.59 MB raw）+ `libflutter.so`（5.15 MB comp）+ `libtiny_host_core_ffi.so`（1.98 MB comp）+ `libapp.so`（1.31 MB comp）+ `libc++_shared.so`（0.39 MB comp）+ `libtiny_v8_jni.so`（0.06 MB comp，含 40 KB 内嵌 V8 Snapshot）；移除 Hermes/JSI/fbjni |

> 隐私校验：Release APK 启用了 Rust `--remap-path-prefix` 与 C/C++ `-ffile-prefix-map`，全包扫描 `0` 处本机源码路径、用户名或邮箱残留。

---

## 2. 运行时性能对比（OPPO R11s，Release APK）

| 指标 | 优化前（QuickJS + 无预热 + `LOAD_NO_CACHE`） | Hermes V1（源码冷解析 + 预热池 + V8 WebView 缓存） | **当前：V8 11.0（JIT + V8 Code Cache + 预热池 + 异步冷启 + Spring）** | 较初始变化 |
| --- | ---: | ---: | ---: | --- |
| 逻辑层引擎初始化 + `service-engine.js` 加载（`V8 service ready`） | ~1,000+ ms | ~900–1,000 ms（纯源码解析） | 首次（MISS）**181 ms**（`eval 124 ms`）；二次（**Code Cache HIT**）**77–79 ms**（**`eval 28 ms`**） | **提速 ~13×** |
| 逻辑层 `started` → `onLoad`（端到端业务启动） | ~1,100+ ms | ~1,003 ms | **390–424 ms**（`codeCache=HIT`） | **提速 ~2.7×** |
| WebView `createPage` → 首帧 `TINY_SMOKE_RESULT`（命中预热槽） | ~546 ms | **62–69 ms** | **~62–105 ms**（命中预热槽；极速冷启下 V8 甚至先于空闲预热完成） | **提速 5–8.8×** |
| WebView 预热补槽耗时（含 1.1 MB `render.js` 解析） | ~362 ms（无 V8 code cache） | **64–76 ms** | **68–94 ms**（命中不可变缓存 + V8 bytecode cache） | **提速 ~4.8×** |
| Flutter Skyline Release AOT 引擎附着就绪（`createPage` → `dart:ffi engine ready`） | ~110 ms | ~110–124 ms | **133 ms**（`pages/skyline/icon/index` 完整就绪 + 0 报错） | 保持百毫秒级 |
| APK `adb push` 推送耗时 | ~9.1 s（164.77 MB） | 0.5–0.9 s（13.27 MB） | **1.02 s**（18.12 MB @ 17.7 MB/s） | **提速 ~9×** |

### 各项优化与引擎选型说明

1. **逻辑层采用 Google V8 11.0（JIT + V8 Code Cache）**（`tiny_v8_jni.cpp` / `V8ServiceEngine.kt` / `scripts/build-v8-jni.mjs`）：
   - **微信一致性**：与微信 Android 逻辑层同为 V8 引擎，原生完整支持现代 ES 标准与 Sparkplug / TurboFan JIT，彻底规避非 V8 引擎的语法/作用域边角兼容问题。
   - **V8 Code Cache 持久化**：首次执行 `service-engine.js` 后通过 `v8::ScriptCompiler::CreateCodeCache` 异步落盘（约 `362 KB`，按 `CachedDataVersionTag` + 源码 SHA-256 寻址）；后续冷启直接 `kConsumeCodeCache`，`service-engine.js` 执行耗时从 `124 ms` 降至 **`28 ms`**。
   - **零开销 C++ JNI 通道**：编译期内嵌 40 KB `snapshot_blob.bin` 零磁盘 I/O 初始化；Java UTF-16 与 `v8::String::NewFromTwoByte` 无损直转；`v8::JSON::Parse` 零 codegen 注入 `app-data.json`；C++ 侧缓存 `v8::Global<v8::Function>` 直调 `__tinyReceiveFrame` / `__tinyFireTimer`；Skyline 二进制指令通过 `v8::ArrayBufferView::Buffer()->GetBackingStore()` 零 base64 直传。
2. **WebView 预热池 + 不可变缓存**（`WebViewRenderPool.kt` / `host/src/web/render.ts`）：在主线程 `IdleHandler` 预创建 1 个已加载 `render.html?prewarm=1` 的空闲 WebView，页面跳转通过 `window.__tinyRenderBindPage(appId, pageId)` 复用并立即在下一帧空闲补槽；对 `www/assets/` 静态产物返回 `Cache-Control: public, max-age=31536000, immutable` 激活 V8 bytecode code cache。
3. **启动异步化 + Skyline 引擎预热**（`HostCoreRuntime.kt` / `SkylineEnginePool.kt`）：`app-data.json` 读取解析、`service-engine.js` 缓存及 `ensureExtractedAppRoot` 全部移至后台 I/O 线程，并与 V8 Isolate 线程并行启动；Launcher 空闲异步预热 `FlutterLoader` + `FlutterEngineGroup`。
4. **Spring 物理转场**（`TinyPageContainerView.kt`）：`PUSH` / `POP` 与侧滑回弹使用临界阻尼 `SpringAnimation`（透传 `VelocityTracker` 松手初速度）+ 动画期 `LAYER_TYPE_HARDWARE` 离屏合成。
