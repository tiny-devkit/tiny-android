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

const env = {
  ...process.env,
  ...(javaHome ? { JAVA_HOME: javaHome, PATH: `${path.join(javaHome, 'bin')}:${process.env.PATH ?? ''}` } : {}),
  ANDROID_HOME: androidHome,
  ANDROID_SDK_ROOT: androidHome,
}

const gradlew = path.join(androidDir, 'gradlew')
const result = spawnSync(gradlew, [':tinykit:testDebugUnitTest', '--stacktrace'], {
  cwd: androidDir,
  stdio: 'inherit',
  env,
})
if (result.error) throw result.error
process.exit(result.status ?? 0)
