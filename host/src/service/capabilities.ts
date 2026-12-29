import type { ApiHost } from '@tiny-devkit/api'
import type { HostGlobal } from './transport'

function performanceExtension(): Record<string, unknown> {
  const now = () => (typeof performance !== 'undefined' ? performance.now() : Date.now())
  return {
    createObserver: () => ({
      observe() {},
      disconnect() {},
      connect() {},
    }),
    now,
    mark() {},
    measure() {},
    clearMarks() {},
    clearMeasures() {},
    getEntries: () => [],
    getEntriesByName: () => [],
    getEntriesByType: () => [],
  }
}

/**
 * Device facts the QuickJS engine cannot observe from inside the service
 * context: menu-button geometry comes from the native chrome, performance
 * from the engine's own clock.
 */
export function createAndroidApiExtensions(
  androidHost: HostGlobal,
  readSystemInfo: () => HostGlobal,
): ApiHost {
  const currentWindowInfo = () => {
    const info = readSystemInfo()
    return info && typeof info === 'object' ? info : {}
  }

  return {
    getDeviceInfo: () => {
      const info = currentWindowInfo()
      return {
        brand: info.brand,
        model: info.model,
        system: info.system,
        platform: info.platform,
        pixelRatio: info.pixelRatio,
      }
    },
    getWindowInfo: () => {
      const info = currentWindowInfo()
      return {
        pixelRatio: info.pixelRatio,
        screenWidth: info.screenWidth,
        screenHeight: info.screenHeight,
        windowWidth: info.windowWidth,
        windowHeight: info.windowHeight,
        statusBarHeight: info.statusBarHeight,
        safeArea: info.safeArea,
        screenTop: 0,
      }
    },
    getAppBaseInfo: () => {
      const info = currentWindowInfo()
      return {
        SDKVersion: info.SDKVersion,
        language: info.language,
        version: info.version,
        theme: info.theme,
        host: info.host,
        enableDebug: info.enableDebug,
      }
    },
    getMenuButtonBoundingClientRect: () => {
      if (androidHost.menuButton) return androidHost.menuButton
      const info = currentWindowInfo()
      const width = Number(info.windowWidth ?? info.screenWidth ?? 360)
      const statusBarHeight = Number(info.statusBarHeight ?? 24)
      const top = statusBarHeight + 6
      const right = width - 8
      return {
        width: 87,
        height: 32,
        top,
        right,
        bottom: top + 32,
        left: right - 87,
      }
    },
    getPerformance: performanceExtension,
  }
}

/**
 * Host `api` handler keys implemented by Android `HostCoreRuntime` + shared Rust HostCore.
 * Keep in sync with Kotlin handlers so `canIUse` answers accurately on Android.
 */
export const ANDROID_HOST_API_KEYS: readonly string[] = [
  'system.info',
  'system.menuButton',
  'system.setting',
  'account.info',
  'permissions.setting',
  'storage.get',
  'storage.set',
  'storage.remove',
  'storage.clear',
  'storage.info',
  'storage.batchGet',
  'storage.batchSet',
  'keyboard.hide',
  'clipboard.set',
  'clipboard.get',
  'identity.checkSession',
  'identity.authorize',
  'settings.get',
  'settings.open',
  'login',
  'profile.get',
  'update.check',
  'network.type',
  'network.request',
  'network.download',
  'network.upload',
  'network.taskProgress',
  'network.abortTask',
  'battery.get',
  'battery.infoSync',
  'device.vibrate',
  'toast.show',
  'ui.loading',
  'ui.hideLoading',
  'ui.modal',
  'ui.actionSheet',
  'fs.access',
  'fs.readFile',
  'fs.writeFile',
  'fs.mkdir',
  'fs.readdir',
  'fs.stat',
  'fs.unlink',
  'fs.rmdir',
  'fs.copyFile',
  'fs.rename',
  'fs.appendFile',
  'screen.getBrightness',
  'screen.setBrightness',
  'device.keepScreenOn',
  'device.exitMiniProgram',
  'device.restartMiniProgram',
  'navigate.to',
  'navigate.back',
  'navigate.switchTab',
  'navigate.redirectTo',
  'navigate.reLaunch',
  'page.pullDownRefresh',
  'page.stopPullDownRefresh',
]
