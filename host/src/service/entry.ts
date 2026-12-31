import { startNativeService, type TinyNativeApp } from '@tiny-devkit/host-native/service'
import { ANDROID_HOST_API_KEYS } from './capabilities'

type AndroidHostGlobal = {
  __TINY_ANDROID_APP__?: TinyNativeApp
  __tinyError?: (message: string) => void
}

const host = globalThis as unknown as AndroidHostGlobal

if (!host.__TINY_ANDROID_APP__) {
  host.__tinyError?.('Android service engine started without __TINY_ANDROID_APP__')
} else {
  startNativeService(host.__TINY_ANDROID_APP__, {
    platform: 'Android',
    hostGlobalKey: '__TINY_ANDROID__',
    hostApiKeys: ANDROID_HOST_API_KEYS,
    menuButtonDefaults: { screenWidth: 360, statusBarHeight: 24, topOffset: 6 },
    shims: { overwriteTimers: true },
    worklet: { stringifyBridgeArgs: true },
  })
}
