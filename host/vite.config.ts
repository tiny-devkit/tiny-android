import path from 'node:path'
import { fileURLToPath } from 'node:url'
import { defineConfig } from 'vite'
import { createNativeHostViteConfig } from '@tiny-devkit/host-native/vite'

export default defineConfig(createNativeHostViteConfig({
  packageRoot: path.dirname(fileURLToPath(import.meta.url)),
  serviceLibName: 'TinyAndroidService',
  webTarget: 'chrome62',
  minify: 'esbuild',
}))
