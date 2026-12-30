import fs from 'node:fs'
import fsp from 'node:fs/promises'
import path from 'node:path'
import { spawnSync } from 'node:child_process'
import { fileURLToPath } from 'node:url'
import { compileMiniProgram } from '@tiny-devkit/compiler'

const scriptDir = path.dirname(fileURLToPath(import.meta.url))
const androidDir = path.resolve(scriptDir, '..')
const coreDir = process.env.TINY_CORE_DIR
  ? path.resolve(androidDir, process.env.TINY_CORE_DIR)
  : path.resolve(androidDir, '../tiny')
const testsDir = process.env.TINY_TESTS_DIR
  ? path.resolve(androidDir, process.env.TINY_TESTS_DIR)
  : path.resolve(androidDir, '../tiny-tests')

const buildDir = path.join(androidDir, '.build')
const runtimeAssetsDir = path.join(androidDir, 'tinykit/src/main/assets/tiny-runtime')
const appsAssetsDir = path.join(androidDir, 'app/src/main/assets/tiny-apps')
const appsOutDir = path.join(appsAssetsDir, 'apps')
const packageDist = path.join(androidDir, 'host/dist')
const webDist = path.join(packageDist, 'web')
const serviceDist = path.join(packageDist, 'service')

const APP_LABELS = {
  demo: 'Tiny Demo',
  'taro3-todo': 'Taro 3 Todos',
  'wechat-demo': 'WeChat Demo',
  echarts: 'ECharts Demo',
  vant: 'Vant Demo',
  weui: 'WeUI Demo',
}

function discoverFixtures(fixturesBaseDir) {
  if (!fixturesBaseDir || !fs.existsSync(fixturesBaseDir)) return []
  const discovered = []
  for (const subRoot of ['apps', 'e2e']) {
    const dir = path.join(fixturesBaseDir, subRoot)
    if (!fs.existsSync(dir)) continue
    for (const entry of fs.readdirSync(dir, { withFileTypes: true })) {
      if (!entry.isDirectory() || entry.name.startsWith('.')) continue
      const sourceDir = path.join(dir, entry.name)
      const appJsonPath = path.join(sourceDir, 'app.json')
      if (!fs.existsSync(appJsonPath)) continue
      const cfg = JSON.parse(fs.readFileSync(appJsonPath, 'utf8'))
      const label = APP_LABELS[entry.name] ?? `${subRoot}/${entry.name}`
      discovered.push({
        id: entry.name,
        source: sourceDir,
        label,
        title: typeof cfg.window?.navigationBarTitleText === 'string'
          ? cfg.window.navigationBarTitleText
          : label,
      })
    }
  }
  return discovered
}

const APP_DEFS = discoverFixtures(testsDir)
const parityDemoDir = testsDir ? path.join(testsDir, 'parity-demo') : ''
if (parityDemoDir && fs.existsSync(path.join(parityDemoDir, 'app.json'))) {
  APP_DEFS.unshift({
    id: 'parity-demo',
    source: parityDemoDir,
    label: 'Parity Demo (Dual)',
    title: 'Tiny 双渲染对拍基准',
  })
}

const DEFAULT_APPS = ['parity-demo']
const requestedApps = process.argv.slice(2).filter((arg) => !arg.startsWith('--'))
const includeAll = process.argv.includes('--all')
const skipCompile = process.argv.includes('--skip-compile')
const skipPackages = process.argv.includes('--skip-packages')
const skipNative = process.argv.includes('--skip-native')
const skipFlutter = process.argv.includes('--skip-flutter')

const apps = includeAll
  ? APP_DEFS
  : requestedApps.length > 0
    ? APP_DEFS.filter((app) => requestedApps.includes(app.id))
    : APP_DEFS.filter((app) => DEFAULT_APPS.includes(app.id))

if (apps.length === 0) {
  console.error(`Unknown app id. Available: ${APP_DEFS.map((app) => app.id).join(', ')}`)
  process.exit(1)
}

function run(command, args) {
  const result = spawnSync(command, args, {
    cwd: androidDir,
    stdio: 'inherit',
  })
  if (result.error) throw result.error
  if (result.status !== 0) {
    throw new Error(`${command} ${args.join(' ')} failed`)
  }
}

async function buildPackages() {
  console.log('Building @tiny-devkit/host-android (service engine + WebView render entry)...')
  run('pnpm', ['--filter', '@tiny-devkit/host-android', 'build'])

  for (const file of [
    path.join(webDist, 'render.html'),
    path.join(serviceDist, 'service-engine.js'),
  ]) {
    if (!fs.existsSync(file)) {
      throw new Error(`Package build did not produce ${path.relative(androidDir, file)}`)
    }
  }
}

async function ensureHostCoreFfi() {
  const soPath = path.join(androidDir, 'tinykit/src/main/jniLibs/arm64-v8a/libtiny_host_core_ffi.so')
  const ktPath = path.join(androidDir, 'tinykit/src/main/java/uniffi/tiny_host_core_ffi/tiny_host_core_ffi.kt')
  if (!process.argv.includes('--force-native') && fs.existsSync(soPath) && fs.existsSync(ktPath)) {
    console.log('  reusing existing Rust HostCore Android .so + UniFFI Kotlin bindings')
    return
  }
  run('node', [path.join(androidDir, 'scripts/build-host-core-ffi.mjs')])
}

async function ensureV8Jni() {
  const soPath = path.join(androidDir, 'tinykit/src/main/jniLibs/arm64-v8a/libtiny_v8_jni.so')
  const vmPath = path.join(androidDir, 'tinykit/src/main/jniLibs/arm64-v8a/libv8android.so')
  const cppPath = path.join(androidDir, 'tinykit/src/main/cpp/tiny_v8_jni.cpp')
  const stale = !fs.existsSync(soPath)
    || !fs.existsSync(vmPath)
    || (fs.existsSync(cppPath) && fs.statSync(cppPath).mtimeMs > fs.statSync(soPath).mtimeMs)
  if (!process.argv.includes('--force-native') && !stale) {
    console.log('  reusing existing V8 Android JNI libraries')
    return
  }
  run('node', [path.join(androidDir, 'scripts/build-v8-jni.mjs')])
}

function newestMtimeIn(dirOrFile) {
  if (!fs.existsSync(dirOrFile)) return 0
  const stat = fs.statSync(dirOrFile)
  if (!stat.isDirectory()) return stat.mtimeMs
  let newest = stat.mtimeMs
  for (const entry of fs.readdirSync(dirOrFile, { withFileTypes: true })) {
    const child = newestMtimeIn(path.join(dirOrFile, entry.name))
    if (child > newest) newest = child
  }
  return newest
}

async function ensureFlutterAar() {
  const repoMarker = [
    path.join(androidDir, 'vendor/flutter-repo/host/outputs/repo/com/tiny/skyline_flutter/flutter_release/1.0/flutter_release-1.0.aar'),
    path.join(androidDir, 'vendor/flutter-repo/outputs/repo/com/tiny/skyline_flutter/flutter_release/1.0/flutter_release-1.0.aar'),
  ].find((candidate) => fs.existsSync(candidate)) ?? path.join(
    androidDir,
    'vendor/flutter-repo/host/outputs/repo/com/tiny/skyline_flutter/flutter_release/1.0/flutter_release-1.0.aar',
  )
  const newestSource = coreDir
    ? Math.max(
        newestMtimeIn(path.join(coreDir, 'renderers/skyline-flutter/lib')),
        newestMtimeIn(path.join(coreDir, 'renderers/skyline-flutter/pubspec.yaml')),
      )
    : 0
  const stale = !fs.existsSync(repoMarker) || newestSource > fs.statSync(repoMarker).mtimeMs
  if (!stale) {
    console.log('  reusing existing Flutter Skyline AAR repo')
    return
  }
  run('node', [path.join(androidDir, 'scripts/build-flutter-aar.mjs')])
}

async function readStyles(manifest, compiledDir) {
  const styles = {}
  for (const style of manifest.styles ?? []) {
    for (const stylePath of [style.outputPath, style.lowPriorityPath, style.rawOutputPath]) {
      if (!stylePath || styles[stylePath] !== undefined) continue
      const file = path.join(compiledDir, stylePath)
      if (fs.existsSync(file)) styles[stylePath] = await fsp.readFile(file, 'utf8')
    }
  }
  return styles
}

async function copyBincodeStyles(manifest, compiledDir, appOutputDir) {
  for (const style of manifest.styles ?? []) {
    const bincodePath = style.bincodeOutputPath
    if (!bincodePath) continue
    const source = path.join(compiledDir, bincodePath)
    if (!fs.existsSync(source)) continue
    const target = path.join(appOutputDir, bincodePath)
    await fsp.mkdir(path.dirname(target), { recursive: true })
    await fsp.copyFile(source, target)
  }
}

async function copyAssets(manifest, compiledDir, appOutputDir) {
  const assetsRoot = path.join(appOutputDir, 'assets')
  for (const asset of manifest.assets ?? []) {
    const source = path.join(compiledDir, asset.path)
    if (!fs.existsSync(source)) continue
    const target = path.join(assetsRoot, asset.path)
    await fsp.mkdir(path.dirname(target), { recursive: true })
    await fsp.copyFile(source, target)
  }
}

async function buildApp(appDef) {
  const workDir = path.join(buildDir, appDef.id)
  const compiledDir = path.join(workDir, 'compiled')
  await fsp.mkdir(workDir, { recursive: true })

  if (!skipCompile || !fs.existsSync(path.join(compiledDir, 'manifest.json'))) {
    await compileMiniProgram({
      sourceDir: appDef.source,
      outputDir: compiledDir,
      clean: true,
      dev: true,
    })
  }

  const manifest = JSON.parse(
    await fsp.readFile(path.join(compiledDir, 'manifest.json'), 'utf8'),
  )
  const firstPage = manifest.pages.find((page) => page.bodyType !== 'component')?.path
    ?? manifest.pages[0]?.path
    ?? ''

  const templatesSource = await fsp.readFile(path.join(compiledDir, 'templates.js'), 'utf8')
  const serviceEntry = manifest.entries.serviceBundle ?? manifest.entries.service
  const serviceSource = await fsp.readFile(path.join(compiledDir, serviceEntry), 'utf8')
  const subPackageSources = {}
  const styles = await readStyles(manifest, compiledDir)

  const appOutputDir = path.join(appsOutDir, appDef.id)
  await fsp.mkdir(appOutputDir, { recursive: true })

  const appData = {
    appId: appDef.id,
    label: appDef.label,
    manifest,
    templatesSource,
    serviceSource,
    subPackageSources,
    styles,
    assetsBase: `https://tinyapp.local/apps/${appDef.id}/assets/`,
  }
  await fsp.writeFile(
    path.join(appOutputDir, 'app-data.json'),
    JSON.stringify(appData),
  )

  await copyAssets(manifest, compiledDir, appOutputDir)
  await copyBincodeStyles(manifest, compiledDir, appOutputDir)
  await fsp.mkdir(path.join(appOutputDir, 'assets'), { recursive: true })
  await fsp.copyFile(
    path.join(compiledDir, 'templates.js'),
    path.join(appOutputDir, 'assets', 'templates.js'),
  )

  const meta = {
    id: appDef.id,
    label: appDef.label,
    title: appDef.title,
    pages: manifest.pages.length,
    firstPage,
    manifest,
  }
  await fsp.writeFile(
    path.join(appOutputDir, 'meta.json'),
    JSON.stringify(meta),
  )

  const appDataBytes = fs.statSync(path.join(appOutputDir, 'app-data.json')).size
  console.log(
    `  ${appDef.id.padEnd(14)} ${String(manifest.pages.length).padStart(3)} pages  `
    + `app-data ${(appDataBytes / 1024 / 1024).toFixed(2)} MB`,
  )
  return {
    id: appDef.id,
    label: appDef.label,
    title: appDef.title,
    pages: manifest.pages.length,
    firstPage,
  }
}

console.log('Assembling Android host artifacts...')
if (!skipPackages) {
  await buildPackages()
}
if (!skipNative) {
  await ensureHostCoreFfi()
  await ensureV8Jni()
}
if (!skipFlutter) {
  await ensureFlutterAar()
}

await fsp.rm(runtimeAssetsDir, { recursive: true, force: true })
await fsp.mkdir(runtimeAssetsDir, { recursive: true })
await fsp.cp(webDist, path.join(runtimeAssetsDir, 'www'), { recursive: true })
await fsp.copyFile(
  path.join(serviceDist, 'service-engine.js'),
  path.join(runtimeAssetsDir, 'service-engine.js'),
)
console.log(`  copied runtime bundle -> ${path.relative(androidDir, runtimeAssetsDir)}`)

await fsp.rm(appsAssetsDir, { recursive: true, force: true })
await fsp.mkdir(appsOutDir, { recursive: true })

const registry = []
for (const appDef of apps) {
  registry.push(await buildApp(appDef))
}

await fsp.writeFile(
  path.join(appsAssetsDir, 'apps.json'),
  JSON.stringify({ apps: registry }),
)

console.log(`\nWrote ${path.relative(androidDir, appsAssetsDir)}`)
console.log(`  apps: ${registry.map((app) => app.id).join(', ')}`)
