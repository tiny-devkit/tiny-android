import fs from 'node:fs'
import fsp from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const scriptDir = path.dirname(fileURLToPath(import.meta.url))
const androidDir = path.resolve(scriptDir, '..')
const coreDir = process.env.TINY_CORE_DIR
  ? path.resolve(androidDir, process.env.TINY_CORE_DIR)
  : path.resolve(androidDir, '../tiny')

const nativeDir = path.join(coreDir, 'native')
if (!fs.existsSync(path.join(nativeDir, 'Cargo.toml'))) {
  console.error(`Rust native workspace not found at ${nativeDir}. Set TINY_CORE_DIR=/path/to/tiny.`)
  process.exit(1)
}

const TARGET_META = {
  'aarch64-linux-android': {
    abi: 'arm64-v8a',
    clangPrefix: 'aarch64-linux-android',
    cargoEnv: 'AARCH64_LINUX_ANDROID',
  },
  'armv7-linux-androideabi': {
    abi: 'armeabi-v7a',
    clangPrefix: 'armv7a-linux-androideabi',
    cargoEnv: 'ARMV7_LINUX_ANDROIDEABI',
  },
  'x86_64-linux-android': {
    abi: 'x86_64',
    clangPrefix: 'x86_64-linux-android',
    cargoEnv: 'X86_64_LINUX_ANDROID',
  },
}

const requestedTargets = (
  process.env.TINY_ANDROID_RUST_TARGETS
  ?? process.env.TINY_ANDROID_RUST_TARGET
  ?? 'aarch64-linux-android'
).split(',').map((v) => v.trim()).filter(Boolean)

const apiLevel = process.env.TINY_ANDROID_API_LEVEL ?? '24'

function findAndroidSdk() {
  const candidates = [
    process.env.ANDROID_HOME,
    process.env.ANDROID_SDK_ROOT,
    path.join(os.homedir(), 'Library/Android/sdk'),
    path.join(os.homedir(), 'Android/Sdk'),
  ].filter(Boolean)
  for (const dir of candidates) {
    if (fs.existsSync(dir)) return dir
  }
  return ''
}

function findNdkDir() {
  const explicit = process.env.ANDROID_NDK_HOME ?? process.env.NDK_HOME
  if (explicit && fs.existsSync(explicit)) return explicit
  const sdk = findAndroidSdk()
  if (!sdk) return ''
  const ndkRoot = path.join(sdk, 'ndk')
  if (!fs.existsSync(ndkRoot)) return ''
  const versions = fs.readdirSync(ndkRoot)
    .filter((entry) => !entry.startsWith('.') && fs.statSync(path.join(ndkRoot, entry)).isDirectory())
    .sort()
    .reverse()
  return versions.length > 0 ? path.join(ndkRoot, versions[0]) : ''
}

function findNdkToolchainBin(ndkDir) {
  const prebuiltDir = path.join(ndkDir, 'toolchains/llvm/prebuilt')
  if (!fs.existsSync(prebuiltDir)) return ''
  for (const host of ['darwin-x86_64', 'darwin-arm64', 'linux-x86_64']) {
    const bin = path.join(prebuiltDir, host, 'bin')
    if (fs.existsSync(bin)) return bin
  }
  const entries = fs.readdirSync(prebuiltDir)
  for (const entry of entries) {
    const bin = path.join(prebuiltDir, entry, 'bin')
    if (fs.existsSync(bin)) return bin
  }
  return ''
}

const ndkDir = findNdkDir()
const toolchainBin = ndkDir ? findNdkToolchainBin(ndkDir) : ''
if (!toolchainBin) {
  console.error(
    'Android NDK not found. Install NDK (e.g. sdkmanager "ndk;27.2.12479018") '
    + 'or set ANDROID_NDK_HOME.',
  )
  process.exit(1)
}

function run(command, args, cwd, extraEnv = {}) {
  const result = spawnSync(command, args, {
    cwd,
    stdio: 'inherit',
    env: { ...process.env, ...extraEnv },
  })
  if (result.error) throw result.error
  if (result.status !== 0) {
    throw new Error(`${command} ${args.join(' ')} failed (exit ${result.status})`)
  }
}

const jniLibsDir = path.join(androidDir, 'tinykit/src/main/jniLibs')
const bindingsDir = path.join(androidDir, 'tinykit/src/main/java')
const builtLibraries = []

console.log(`Building UniFFI HostCore + Skyline C ABI for Android (${requestedTargets.join(', ')})...`)
console.log(`  NDK toolchain: ${toolchainBin}`)

for (const target of requestedTargets) {
  const meta = TARGET_META[target]
  if (!meta) {
    throw new Error(`Unsupported Android Rust target: ${target}`)
  }
  const clang = path.join(toolchainBin, `${meta.clangPrefix}${apiLevel}-clang`)
  const clangxx = path.join(toolchainBin, `${meta.clangPrefix}${apiLevel}-clang++`)
  const ar = path.join(toolchainBin, 'llvm-ar')
  if (!fs.existsSync(clang)) {
    throw new Error(`NDK clang wrapper missing: ${clang}`)
  }

  const targetEnvKey = target.replace(/-/g, '_')
  const homeDir = os.homedir()
  const remapFlags = [
    `-C link-arg=-Wl,-z,max-page-size=16384`,
    `--remap-path-prefix=${coreDir}=/src/tiny`,
    `--remap-path-prefix=${homeDir}=/build`,
  ]
  const cargoHome = process.env.CARGO_HOME
  if (cargoHome && !cargoHome.startsWith(homeDir)) {
    remapFlags.push(`--remap-path-prefix=${cargoHome}=/cargo`)
  }
  const cPrefixFlags = `-ffile-prefix-map=${coreDir}=/src/tiny -ffile-prefix-map=${homeDir}=/build`
  const extraEnv = {
    [`CARGO_TARGET_${meta.cargoEnv}_LINKER`]: clang,
    [`CARGO_TARGET_${meta.cargoEnv}_AR`]: ar,
    [`CC_${targetEnvKey}`]: clang,
    [`CXX_${targetEnvKey}`]: clangxx,
    [`AR_${targetEnvKey}`]: ar,
    [`CFLAGS_${targetEnvKey}`]: cPrefixFlags,
    [`CXXFLAGS_${targetEnvKey}`]: cPrefixFlags,
    [`CARGO_TARGET_${meta.cargoEnv}_RUSTFLAGS`]: remapFlags.join(' '),
  }

  run('cargo', ['build', '-p', 'tiny-host-core-ffi', '--target', target, '--release'], nativeDir, extraEnv)
  const builtSo = path.join(nativeDir, 'target', target, 'release', 'libtiny_host_core_ffi.so')
  if (!fs.existsSync(builtSo)) {
    throw new Error(`Rust shared library was not produced: ${builtSo}`)
  }
  builtLibraries.push(builtSo)

  const abiOutDir = path.join(jniLibsDir, meta.abi)
  await fsp.mkdir(abiOutDir, { recursive: true })
  const destSo = path.join(abiOutDir, 'libtiny_host_core_ffi.so')
  await fsp.copyFile(builtSo, destSo)
  const stripBin = path.join(toolchainBin, 'llvm-strip')
  if (fs.existsSync(stripBin)) {
    run(stripBin, ['--strip-unneeded', destSo], androidDir)
  }
  const sizeMb = (fs.statSync(destSo).size / 1024 / 1024).toFixed(2)
  console.log(`  ${target} -> ${path.relative(androidDir, destSo)} (${sizeMb} MB stripped)`)
}

// Generate UniFFI Kotlin bindings using the first built shared library.
await fsp.mkdir(bindingsDir, { recursive: true })
run(
  'cargo',
  [
    'run', '-p', 'tiny-host-core-ffi', '--features', 'cli', '--bin', 'uniffi-bindgen',
    '--', 'generate',
    '--library', builtLibraries[0],
    '--language', 'kotlin',
    '--out-dir', bindingsDir,
  ],
  nativeDir,
)
console.log(`UniFFI Kotlin bindings generated in ${path.relative(androidDir, bindingsDir)}/uniffi/`)
