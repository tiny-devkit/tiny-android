# Tiny Android 宿主 (`tiny-android` / Tiny Explorer)

一个可运行的 Android 小程序宿主与 **Tiny Explorer** 调试器：**Jetpack Compose 原生壳 + Android WebView / Flutter Skyline 渲染层 + Google V8 11.0 逻辑层 + Rust HostCore (UniFFI)**。

> **本地开发**：`@tiny-devkit/*` 核心包暂未发布公网 npm，请通过 `tiny-devkit/workspace`（`pnpm bootstrap`）以 meta-workspace 方式拉取并链接 `tiny`、`tiny-host`、`tiny-android`、`tiny-tests` 后再执行构建命令。所有 Flutter / Gradle / Maven / npm 依赖默认优先使用国内镜像（`PUB_HOSTED_URL=https://pub.flutter-io.cn`、`FLUTTER_STORAGE_BASE_URL=https://storage.flutter-io.cn`、阿里云 Maven 镜像、`https://registry.npmmirror.com`），均可通过环境变量覆盖。

## 架构

```text
┌──────────────────────── Tiny Explorer (Compose) ───────────────────────┐
│ LauncherScreen / CameraX+ZXing QR 扫码 / 冷启录制 / 3-session LRU      │
│                                                                        │
│  TinyProgram (up to 3, one V8 Isolate each)                            │
│    HostCoreRuntime (async I/O startup, Spring physics page transitions)│
│      RustHostCore (UniFFI JNA)  ← host orchestration / page stack      │
│      ├─ page WebViewRenderSurface (WebViewRenderPool prewarm + cache)  │
│      ├─ page SkylineRenderSurface (FlutterEngineGroup + skyline-ffi)   │
│      └─ native Host API handlers (SharedPreferences, OkHttp, FS, ...)  │
│                  ↕ JSON Bridge frames + binary TSNO                    │
│  Google V8 11.0 (service thread, libv8android.so + libtiny_v8_jni.so)  │
│    tiny-runtime/service-engine.js (V8 Code Cache) + JSON.parse inject  │
│    → @tiny-devkit/runtime bootServiceThread → glass-easel logic tree   │
└────────────────────────────────────────────────────────────────────────┘
```

- **Tiny Explorer 能力**：与 iOS Tiny Explorer 对齐，支持扫码连接 `tiny dev --lan`（CameraX + 纯 Java ZXing，无 GMS 依赖）、局域网 HMR 实时刷新、冷启与运行期 Perfetto Trace 录制（支持 WebSocket 回传或 Android `FileProvider` 分享 `.perfetto.json`）、胶囊底部菜单（重新进入 / 回到首页 / 复制路径 / 性能录制 / 关于）以及最近 3 个小程序会话 LRU 保活。

- **单一共享原生库 (`libtiny_host_core_ffi.so`)**：Rust `native/host-core-ffi` 同时静态链接并导出 `tiny_skyline_*` C ABI；UniFFI Kotlin、JNA `TinySkylineNative` 与 Dart `DynamicLibrary.open('libtiny_host_core_ffi.so')` 在进程内共享同一份动态库实例与窗口状态。
- **JS 服务层采用 Google V8 11.0（JIT + Code Cache）**：通过薄 C++ JNI 桥（`tinykit/src/main/cpp/tiny_v8_jni.cpp` + `libv8android.so`）驱动逻辑线程，与微信 Android 逻辑层保持同引擎语义一致；支持内嵌 V8 Snapshot、`service-engine.js` 持久化 V8 Code Cache、`v8::JSON::Parse` 零 codegen 注入、缓存 `v8::Global<v8::Function>` 直调每帧桥接消息以及 `Uint8Array` 零 base64 Skyline 二进制通道，并在 `TinyKit` 内保留 `JsServiceRuntime` 接口抽象。
- **流畅度优化**：单槽空闲 WebView 预热池 + 静态资源不可变缓存（激活 V8 bytecode code cache）、启动 I/O 异步化 + Launcher 空闲预热 Flutter `SkylineEnginePool`、以及基于手势初速度的 AndroidX `SpringAnimation` 页面转场与侧滑返回（真机实测与体积演进数据见 [docs/benchmarks.md](docs/benchmarks.md)）。
- **Skyline 跨端 Flutter 渲染层**：直接复用 `tiny/renderers/skyline-flutter`（构建为本地 Maven Release AOT AAR 仓库 `vendor/flutter-repo`），使用 `FlutterEngineGroup` + `FlutterView(FlutterTextureView)` 保证与 WebView 页面及 Compose 原生胶囊的 Z 序一致。

## 目录

```text
tiny-android/
  settings.gradle.kts              Gradle 多模块配置（:tinykit, :app, vendor/flutter-repo）
  tinykit/                         可复用 TinyKit Android Library 模块
    src/main/cpp/                  tiny_v8_jni.cpp（V8 11.0 C++ JNI + Code Cache + 二进制桥）
    src/main/kotlin/com/tinydevkit/tinykit/
      HostModels.kt / HostCoreSession.kt / HostCoreRuntime.kt
      TinyProgram.kt / TinySessionPool.kt / TinyRuntimeAssets.kt
      service/                     JsServiceRuntime, V8ServiceEngine, TinyBase64
      rendering/                   TinyRenderSurface, WebViewRenderPool, WebViewRenderSurface, TinyPageContainerView
      skyline/                     TinySkylineNative (JNA), SkylineEnginePool, SkylineWindowSession, SkylineRenderSurface
      ui/                          TinyProgramView (Compose 导航栏 / 胶囊 / tabBar)
    src/test/kotlin/               JVM 单元测试（HostCoreSession、Skyline、LRU 池、ExplorerTarget）
  app/                             TinyHost Jetpack Compose 示例 Launcher App
  host/                            @tiny-devkit/host-android 极薄前端包（仅依赖 @tiny-devkit/host-native，含 API 27 WebView polyfills）
  docs/                            真机实测数据（benchmarks.md）
  scripts/
    build-host-core-ffi.mjs        交叉编译 Android .so 并生成 UniFFI Kotlin 绑定
    build-v8-jni.mjs               拉取 V8 11.0 预编译产物并交叉编译 libtiny_v8_jni.so
    build-flutter-aar.mjs          从 TINY_CORE_DIR 构建 Flutter Skyline AAR
    build.mjs                      构建前端包、原生产物与编译 fixture 资源
    test-tinykit.mjs               运行 :tinykit JVM 单元测试
    device.mjs                     构建 APK 并通过 adb 安装启动真机验证
```

## 常用命令

```bash
# 1. 构建 @tiny-devkit/host-android 前端包
pnpm build:host

# 2. 编译 Rust HostCore + Skyline C ABI (.so) 并生成 UniFFI Kotlin 绑定
TINY_CORE_DIR=../tiny pnpm android:host-core

# 3. 编译 V8 11.0 Android JNI 桥（libv8android.so + libtiny_v8_jni.so）
pnpm android:v8

# 4. 构建 Flutter Skyline Android AAR 本地 Maven 仓库
TINY_CORE_DIR=../tiny pnpm android:flutter

# 5. 组装运行时与 fixture 资源（默认仅内置 parity-demo，可传 --all 或指定 appId）
TINY_CORE_DIR=../tiny TINY_TESTS_DIR=../tiny-tests pnpm android:assets

# 6. 运行 :tinykit JVM 单元测试
pnpm android:test

# 7. 构建 APK 并安装到已连接的 Android 真机（默认 arm64-v8a，可通过 -PtinyAbis 覆盖）
pnpm android:device
# 构建 R8 压缩 + Flutter Release AOT + V8 11.0 的 release APK（约 18.1 MB）并安装：
node scripts/device.mjs --release
# 启动指定小程序烟测：
node scripts/device.mjs parity-demo --smoke
```
