import fs from 'node:fs'
import os from 'node:os'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'

const scriptDir = path.dirname(fileURLToPath(import.meta.url))
const androidDir = path.resolve(scriptDir, '..')

const javaHome = process.env.JAVA_HOME
  || (fs.existsSync('/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home')
    ? '/Library/Java/JavaVirtualMachines/temurin-17.jdk/Contents/Home'
    : '')
const androidHome = process.env.ANDROID_HOME
  || process.env.ANDROID_SDK_ROOT
  || path.join(os.homedir(), 'Library/Android/sdk')
const adb = path.join(androidHome, 'platform-tools/adb')

const env = {
  ...process.env,
  ...(javaHome ? { JAVA_HOME: javaHome, PATH: `${path.join(javaHome, 'bin')}:${process.env.PATH ?? ''}` } : {}),
  ANDROID_HOME: androidHome,
  ANDROID_SDK_ROOT: androidHome,
}

const skipBuild = process.argv.includes('--skip-build')
const release = process.argv.includes('--release')
const appId = process.argv.slice(2).find((arg) => !arg.startsWith('--')) ?? ''
const smoke = process.argv.includes('--smoke')

function run(command, args, opts = {}) {
  const result = spawnSync(command, args, {
    cwd: androidDir,
    stdio: opts.capture ? ['ignore', 'pipe', 'pipe'] : 'inherit',
    encoding: 'utf8',
    env,
  })
  if (result.error) throw result.error
  if (result.status !== 0 && !opts.allowFail) {
    throw new Error(`${command} ${args.join(' ')} failed (exit ${result.status})`)
  }
  return result
}

if (!skipBuild) {
  run(path.join(androidDir, 'gradlew'), [release ? ':app:assembleRelease' : ':app:assembleDebug', '--stacktrace'])
}

const apkPath = path.join(
  androidDir,
  release ? 'app/build/outputs/apk/release/app-release.apk' : 'app/build/outputs/apk/debug/app-debug.apk',
)
if (!fs.existsSync(apkPath)) {
  throw new Error(`APK not found at ${apkPath}`)
}

const serial = process.env.TINY_ANDROID_DEVICE ?? ''
const adbArgs = serial ? ['-s', serial] : []

run(adb, [...adbArgs, 'install', '-r', '-t', '--no-streaming', apkPath])

const amArgs = [
  ...adbArgs,
  'shell',
  'am',
  'start',
  '-S',
  '-n',
  'com.tinydevkit.host/.MainActivity',
]
if (appId) {
  amArgs.push('--es', 'TINY_AUTOLAUNCH', appId)
}
if (smoke) {
  amArgs.push('--ez', 'TINY_SMOKE', 'true')
  amArgs.push('--es', 'TINY_RUN_ID', `run-${Date.now()}`)
}
run(adb, amArgs)
console.log('Launched TinyHost on Android device.')
