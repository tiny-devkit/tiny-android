import fs from 'node:fs'
import fsp from 'node:fs/promises'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const scriptDir = path.dirname(fileURLToPath(import.meta.url))
const androidDir = path.resolve(scriptDir, '..')

const V8_PKG = process.env.TINY_V8_NPM_PACKAGE ?? 'v8-android-jit-nointl'
const V8_VERSION = process.env.TINY_V8_VERSION ?? '11.110.3'
const NPM_REGISTRY = (
  process.env.TINY_NPM_REGISTRY_URL
  ?? 'https://registry.npmmirror.com'
).replace(/\/$/, '')

const ABI_META = {
  'arm64-v8a': {
    clangPrefix: 'aarch64-linux-android',
    sysrootTriple: 'aarch64-linux-android',
    is64Bit: true,
  },
  'armeabi-v7a': {
    clangPrefix: 'armv7a-linux-androideabi',
    sysrootTriple: 'arm-linux-androideabi',
    is64Bit: false,
  },
  x86_64: {
    clangPrefix: 'x86_64-linux-android',
    sysrootTriple: 'x86_64-linux-android',
    is64Bit: true,
  },
}

const requestedAbis = (process.env.TINY_ANDROID_ABIS ?? 'arm64-v8a')
  .split(',')
  .map((v) => v.trim())
  .filter(Boolean)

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
  const ndk27 = versions.filter((v) => v.startsWith('27.')).pop()
  return ndk27 ? path.join(ndkRoot, ndk27) : (versions.length > 0 ? path.join(ndkRoot, versions.at(-1)) : '')
}

function findNdkToolchainDir(ndkDir) {
  const prebuiltDir = path.join(ndkDir, 'toolchains/llvm/prebuilt')
  if (!fs.existsSync(prebuiltDir)) return ''
  for (const host of ['darwin-x86_64', 'darwin-arm64', 'linux-x86_64']) {
    const dir = path.join(prebuiltDir, host)
    if (fs.existsSync(path.join(dir, 'bin'))) return dir
  }
  for (const entry of fs.readdirSync(prebuiltDir)) {
    const dir = path.join(prebuiltDir, entry)
    if (fs.existsSync(path.join(dir, 'bin'))) return dir
  }
  return ''
}

function findFileRecursive(dir, predicate) {
  if (!fs.existsSync(dir)) return null
  for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
    const full = path.join(dir, entry.name)
    if (entry.isDirectory()) {
      const hit = findFileRecursive(full, predicate)
      if (hit) return hit
    } else if (predicate(full)) {
      return full
    }
  }
  return null
}

function run(command, args, cwd = androidDir) {
  const result = spawnSync(command, args, { cwd, stdio: 'inherit' })
  if (result.error) throw result.error
  if (result.status !== 0) {
    throw new Error(`${command} ${args.join(' ')} failed (exit ${result.status})`)
  }
}

const ndkDir = findNdkDir()
const toolchainDir = ndkDir ? findNdkToolchainDir(ndkDir) : ''
if (!toolchainDir) {
  console.error('Android NDK not found. Install NDK 27+ or set ANDROID_NDK_HOME.')
  process.exit(1)
}
const toolchainBin = path.join(toolchainDir, 'bin')
const sysrootLibBase = path.join(toolchainDir, 'sysroot/usr/lib')

const cacheDir = path.join(androidDir, '.build/v8-cache')
const extractDir = path.join(cacheDir, `extracted-${V8_PKG}-${V8_VERSION}`)
await fsp.mkdir(cacheDir, { recursive: true })

const tgzPath = path.join(cacheDir, `${V8_PKG}-${V8_VERSION}.tgz`)
const prebuiltCacheTgz = path.join(androidDir, '.cache/v8-prebuilt', `${V8_PKG}-${V8_VERSION}.tgz`)
if (!fs.existsSync(tgzPath) || fs.statSync(tgzPath).size < 10000) {
  if (fs.existsSync(prebuiltCacheTgz) && fs.statSync(prebuiltCacheTgz).size > 10000) {
    await fsp.copyFile(prebuiltCacheTgz, tgzPath)
  } else {
    const url = `${NPM_REGISTRY}/${V8_PKG}/-/${V8_PKG}-${V8_VERSION}.tgz`
    console.log(`Downloading ${V8_PKG}@${V8_VERSION} from ${NPM_REGISTRY}...`)
    run('curl', ['-fsSL', '-o', tgzPath, url])
  }
}

const v8IncludeDir = path.join(extractDir, 'package/dist/include')
const v8LibsExtractDir = path.join(extractDir, 'aar-libs')
if (!fs.existsSync(path.join(v8IncludeDir, 'v8.h')) || !fs.existsSync(path.join(v8LibsExtractDir, 'jni'))) {
  console.log(`Extracting ${V8_PKG}@${V8_VERSION} headers, snapshot blobs, and libv8android.so...`)
  await fsp.rm(extractDir, { recursive: true, force: true })
  await fsp.mkdir(extractDir, { recursive: true })
  run('tar', ['-xzf', tgzPath, '-C', extractDir])
  const aarPath = findFileRecursive(path.join(extractDir, 'package/dist'), (p) => p.endsWith('.aar'))
  if (!aarPath) {
    throw new Error(`Could not find v8-android AAR inside ${extractDir}`)
  }
  await fsp.mkdir(v8LibsExtractDir, { recursive: true })
  run('unzip', ['-q', '-o', aarPath, 'jni/*/libv8android.so', '-d', v8LibsExtractDir])
}

async function generateSnapshotHeader(abi, headerOutPath) {
  const blobPath = path.join(extractDir, 'package/dist/snapshot_blob', abi, 'snapshot_blob.bin')
  let bytes = Buffer.alloc(0)
  if (fs.existsSync(blobPath)) {
    bytes = await fsp.readFile(blobPath)
  }
  const chunks = []
  chunks.push('#pragma once')
  chunks.push('#include <cstddef>')
  chunks.push('#include <cstdint>')
  chunks.push(`static constexpr size_t kV8SnapshotBlobSize = ${bytes.length};`)
  chunks.push('alignas(8) static constexpr uint8_t kV8SnapshotBlobData[] = {')
  for (let i = 0; i < bytes.length; i += 16) {
    const slice = bytes.subarray(i, Math.min(i + 16, bytes.length))
    chunks.push('  ' + Array.from(slice, (b) => `0x${b.toString(16).padStart(2, '0')}`).join(', ') + ',')
  }
  if (bytes.length === 0) chunks.push('  0x00')
  chunks.push('};')
  await fsp.writeFile(headerOutPath, chunks.join('\n') + '\n')
  return bytes.length
}

const cppSources = [
  path.join(androidDir, 'tinykit/src/main/cpp/tiny_v8_jni.cpp'),
  path.join(androidDir, 'tinykit/src/main/cpp/tiny_v8_worklet.cpp'),
]
const jniLibsDir = path.join(androidDir, 'tinykit/src/main/jniLibs')
const stripBin = path.join(toolchainBin, 'llvm-strip')
const homeDir = os.homedir()

console.log(`Building Tiny V8 JNI bridge (${V8_PKG}@${V8_VERSION}, ABIs: ${requestedAbis.join(', ')})...`)
console.log(`  NDK toolchain: ${toolchainBin}`)

for (const abi of requestedAbis) {
  const meta = ABI_META[abi]
  if (!meta) throw new Error(`Unsupported ABI: ${abi}`)
  const clangxx = path.join(toolchainBin, `${meta.clangPrefix}${apiLevel}-clang++`)
  if (!fs.existsSync(clangxx)) {
    throw new Error(`NDK clang++ not found: ${clangxx}`)
  }

  const abiOutDir = path.join(jniLibsDir, abi)
  await fsp.mkdir(abiOutDir, { recursive: true })

  // Remove any legacy Hermes libraries
  for (const stale of ['libhermesvm.so', 'libjsi.so', 'libfbjni.so', 'libtiny_hermes_jni.so']) {
    await fsp.rm(path.join(abiOutDir, stale), { force: true })
  }

  // Copy libv8android.so + matching NDK libc++_shared.so
  const v8Src = path.join(v8LibsExtractDir, 'jni', abi, 'libv8android.so')
  if (!fs.existsSync(v8Src)) throw new Error(`Missing ${v8Src}`)
  const v8Dest = path.join(abiOutDir, 'libv8android.so')
  await fsp.copyFile(v8Src, v8Dest)
  if (fs.existsSync(stripBin)) run(stripBin, ['--strip-unneeded', v8Dest])

  const libcxxSrc = path.join(sysrootLibBase, meta.sysrootTriple, 'libc++_shared.so')
  if (!fs.existsSync(libcxxSrc)) throw new Error(`Missing ${libcxxSrc}`)
  const libcxxDest = path.join(abiOutDir, 'libc++_shared.so')
  await fsp.copyFile(libcxxSrc, libcxxDest)
  if (fs.existsSync(stripBin)) run(stripBin, ['--strip-unneeded', libcxxDest])

  // Generate embedded snapshot_blob header for this ABI
  const genIncludeDir = path.join(cacheDir, 'generated', abi)
  await fsp.mkdir(genIncludeDir, { recursive: true })
  const snapshotSize = await generateSnapshotHeader(abi, path.join(genIncludeDir, 'v8_snapshot_blob.h'))

  const defines = meta.is64Bit
    ? ['-DV8_COMPRESS_POINTERS', '-DV8_31BIT_SMIS_ON_64BIT_ARCH']
    : []

  const outSo = path.join(abiOutDir, 'libtiny_v8_jni.so')
  run(clangxx, [
    '-std=c++17',
    '-O3',
    '-fPIC',
    '-shared',
    '-fexceptions',
    '-fvisibility=hidden',
    ...defines,
    `-ffile-prefix-map=${androidDir}=/src/tiny-android`,
    `-ffile-prefix-map=${homeDir}=/build`,
    `-I${v8IncludeDir}`,
    `-I${genIncludeDir}`,
    ...cppSources,
    `-L${abiOutDir}`,
    '-lv8android',
    '-lc++_shared',
    '-llog',
    '-Wl,-z,max-page-size=16384',
    '-o',
    outSo,
  ])
  if (fs.existsSync(stripBin)) {
    run(stripBin, ['--strip-unneeded', outSo])
  }

  console.log(`  ${abi} embedded snapshot_blob.bin: ${(snapshotSize / 1024).toFixed(1)} KB`)
  for (const name of ['libv8android.so', 'libc++_shared.so', 'libtiny_v8_jni.so']) {
    const p = path.join(abiOutDir, name)
    console.log(`  ${abi}/${name.padEnd(20)} ${(fs.statSync(p).size / 1024).toFixed(0).padStart(6)} KB`)
  }
}
