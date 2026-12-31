import './legacy-polyfills'
import { mountNativeWebViewPage } from '@tiny-devkit/host-native/webview'

type AndroidRenderWindow = Window & {
  TinyAndroidRender?: {
    postMessage(json: string): void
  }
}

const nativeWindow = window as AndroidRenderWindow

function postNative(payload: Record<string, unknown>): void {
  const bridge = nativeWindow.TinyAndroidRender
  if (!bridge) throw new Error('TinyAndroidRender JavascriptInterface is missing')
  bridge.postMessage(JSON.stringify(payload))
}

function resolveAndroidImageSrc(src: string): string {
  if (src.startsWith('tinyapp://app/')) {
    return `https://tinyapp.local/${src.slice('tinyapp://app/'.length)}`
  }
  if (src.startsWith('tinyapp://')) {
    return `https://tinyapp.local/${src.slice('tinyapp://'.length)}`
  }
  return src
}

mountNativeWebViewPage({
  platformLabel: 'android',
  textInputHost: 'dom',
  supportPrewarm: true,
  resolveImageSrc: resolveAndroidImageSrc,
  assertBridge: () => {
    if (!nativeWindow.TinyAndroidRender) {
      throw new Error('TinyAndroidRender JavascriptInterface is missing')
    }
  },
  postNative,
})
