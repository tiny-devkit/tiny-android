#!/usr/bin/env node
/**
 * Build the Flutter Android AARs (`debug` + `release`) for the Skyline renderer
 * (`tiny/renderers/skyline-flutter`) into a local Maven repository at
 * `tiny-android/vendor/flutter-repo` (gitignored).
 */
import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const scriptDir = path.dirname(fileURLToPath(import.meta.url))
const androidDir = path.resolve(scriptDir, '..')
const coreDir = process.env.TINY_CORE_DIR
  ? path.resolve(androidDir, process.env.TINY_CORE_DIR)
  : path.resolve(androidDir, '../tiny')

const moduleDir = path.join(coreDir, 'renderers/skyline-flutter')
const outDir = path.join(androidDir, 'vendor/flutter-repo')

if (!fs.existsSync(path.join(moduleDir, 'pubspec.yaml'))) {
  console.error(`Flutter module not found: ${moduleDir}`)
  process.exit(1)
}

function findFlutter() {
  if (process.env.FLUTTER_BIN) return process.env.FLUTTER_BIN
  const candidates = [
    path.join(os.homedir(), 'development/flutter/bin/flutter'),
    path.join(os.homedir(), 'flutter/bin/flutter'),
    '/opt/homebrew/bin/flutter',
  ]
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) return candidate
  }
  return 'flutter'
}

function findJavaHome() {
  if (process.env.JAVA_HOME && fs.existsSync(process.env.JAVA_HOME)) return process.env.JAVA_HOME
  const candidates = [
    '/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home',
    '/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home',
  ]
  for (const candidate of candidates) {
    if (fs.existsSync(candidate)) return candidate
  }
  return process.env.JAVA_HOME ?? ''
}

function findAndroidHome() {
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

const flutterBin = findFlutter()
const javaHome = findJavaHome()
const androidHome = findAndroidHome()
const pubHostedUrl = process.env.PUB_HOSTED_URL ?? 'https://pub.flutter-io.cn'
const storageBaseUrl = process.env.FLUTTER_STORAGE_BASE_URL ?? 'https://storage.flutter-io.cn'
const includeDebug = process.argv.includes('--with-debug')

const env = {
  ...process.env,
  PUB_HOSTED_URL: pubHostedUrl,
  FLUTTER_STORAGE_BASE_URL: storageBaseUrl,
  ...(javaHome ? { JAVA_HOME: javaHome, PATH: `${path.join(javaHome, 'bin')}:${process.env.PATH ?? ''}` } : {}),
  ...(androidHome ? { ANDROID_HOME: androidHome, ANDROID_SDK_ROOT: androidHome } : {}),
}

const args = [
  'build',
  'aar',
  '--no-profile',
  ...(includeDebug ? [] : ['--no-debug']),
  '--target-platform',
  process.env.TINY_ANDROID_FLUTTER_PLATFORMS ?? 'android-arm64',
  '--output',
  outDir,
]

console.log(`Building Flutter Skyline AAR (${flutterBin} ${args.join(' ')})...`)
const result = spawnSync(flutterBin, args, {
  cwd: moduleDir,
  stdio: 'inherit',
  env,
})
if (result.error) {
  console.error(`Unable to run "${flutterBin}": ${result.error.message}`)
  process.exit(1)
}
if (result.status !== 0) {
  process.exit(result.status ?? 1)
}

console.log(`Flutter Skyline Maven repo written to ${path.relative(androidDir, outDir)}`)
