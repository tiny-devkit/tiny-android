import { startTinyService, type TinyAndroidApp } from './start'

type HostGlobal = {
  __TINY_ANDROID_APP__?: TinyAndroidApp
  __tinyError?: (message: string) => void
}

const host = globalThis as unknown as HostGlobal

if (!host.__TINY_ANDROID_APP__) {
  host.__tinyError?.('Android service engine started without __TINY_ANDROID_APP__')
} else {
  startTinyService(host.__TINY_ANDROID_APP__)
}
