import type { Transport, TransportFrame } from '@tiny-devkit/bridge'
import { bootTreeThread, resolveAssetReference } from '@tiny-devkit/runtime'
import { connectHostBridge, installHostBridge } from '@tiny-devkit/bridge'
import type { TreeRenderer } from '@tiny-devkit/runtime'
import {
  createGlassRenderEntry,
  createRenderHostEventBus,
  installPageLifecycleBridge,
} from '@tiny-devkit/host-web'
import { installRemoteCanvas } from './canvas'

// Minimal polyfills for Android 7.0–10 WebViews (Chrome 62–85)
if (typeof Object.fromEntries !== 'function') {
  Object.fromEntries = function fromEntries(entries: Iterable<readonly [PropertyKey, unknown]>) {
    const out: Record<PropertyKey, unknown> = {}
    for (const [k, v] of entries) out[k] = v
    return out
  }
}
if (typeof (Object as unknown as { hasOwn?: unknown }).hasOwn !== 'function') {
  ;(Object as unknown as { hasOwn: (o: object, p: PropertyKey) => boolean }).hasOwn = (o, p) => (
    Object.prototype.hasOwnProperty.call(o, p)
  )
}
if (typeof Array.prototype.flat !== 'function') {
  Object.defineProperty(Array.prototype, 'flat', {
    configurable: true,
    writable: true,
    value: function flat(this: unknown[], depth = 1): unknown[] {
      const result: unknown[] = []
      for (const item of this) {
        if (Array.isArray(item) && depth > 0) {
          result.push(...(item as unknown[]).flat(depth - 1))
        } else {
          result.push(item)
        }
      }
      return result
    },
  })
}
if (typeof Array.prototype.flatMap !== 'function') {
  Object.defineProperty(Array.prototype, 'flatMap', {
    configurable: true,
    writable: true,
    value: function flatMap<T, U>(
      this: T[],
      callback: (value: T, index: number, array: T[]) => U | readonly U[],
      thisArg?: unknown,
    ): U[] {
      const result: U[] = []
      for (let i = 0; i < this.length; i++) {
        const mapped = callback.call(thisArg, this[i]!, i, this)
        if (Array.isArray(mapped)) result.push(...(mapped as U[]))
        else result.push(mapped as U)
      }
      return result
    },
  })
}
if (typeof String.prototype.trimStart !== 'function') {
  String.prototype.trimStart = String.prototype.trimLeft
}
if (typeof String.prototype.trimEnd !== 'function') {
  String.prototype.trimEnd = String.prototype.trimRight
}
if (typeof Element.prototype.toggleAttribute !== 'function') {
  Element.prototype.toggleAttribute = function toggleAttribute(name: string, force?: boolean): boolean {
    const has = this.hasAttribute(name)
    const next = force !== undefined ? Boolean(force) : !has
    if (next) this.setAttribute(name, '')
    else this.removeAttribute(name)
    return next
  }
}
if (typeof Array.prototype.at !== 'function') {
  Object.defineProperty(Array.prototype, 'at', {
    configurable: true,
    writable: true,
    value: function at(this: unknown[], index: number): unknown {
      const n = Math.trunc(index) || 0
      const resolved = n < 0 ? this.length + n : n
      return resolved >= 0 && resolved < this.length ? this[resolved] : undefined
    },
  })
}
if (typeof String.prototype.replaceAll !== 'function') {
  Object.defineProperty(String.prototype, 'replaceAll', {
    configurable: true,
    writable: true,
    value: function replaceAll(this: string, search: string | RegExp, replacement: string): string {
      if (search instanceof RegExp) {
        if (!search.global) throw new TypeError('replaceAll must be called with a global RegExp')
        return this.replace(search, replacement)
      }
      return this.split(String(search)).join(String(replacement))
    },
  })
}
if (typeof window.queueMicrotask !== 'function') {
  window.queueMicrotask = (cb: VoidFunction) => {
    Promise.resolve().then(cb)
  }
}
for (const proto of [Element.prototype, Document.prototype, DocumentFragment.prototype]) {
  if (typeof (proto as { replaceChildren?: unknown }).replaceChildren !== 'function') {
    ;(proto as { replaceChildren: (...nodes: Array<Node | string>) => void }).replaceChildren = function replaceChildren(
      this: ParentNode,
      ...nodes: Array<Node | string>
    ) {
      while (this.lastChild) this.removeChild(this.lastChild)
      for (const node of nodes) {
        this.appendChild(typeof node === 'string' ? document.createTextNode(node) : node)
      }
    }
  }
}

type NativeRenderWindow = Window & {
  __tinyRenderReceive?: (raw: string) => void
  __tinyRenderHostEvent?: (event: string | { name?: string; payload?: unknown }) => void
  TinyAndroidRender?: {
    postMessage(json: string): void
  }
}

function decodeNativeFrame(raw: string): TransportFrame {
  const parsed = JSON.parse(raw) as TransportFrame
  const attachments: Uint8Array[] = []
  const messages = parsed.messages.map((message) => {
    const payload = message.payload as Record<string, unknown> | undefined
    const b64List = payload && typeof payload === 'object' && !Array.isArray(payload)
      ? payload._tsnoB64
      : undefined
    if (!Array.isArray(b64List) || b64List.length === 0) return message
    const baseIndex = attachments.length
    for (const b64 of b64List) {
      const bin = atob(String(b64))
      const out = new Uint8Array(bin.length)
      for (let i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i)
      attachments.push(out)
    }
    const cleaned = { ...payload }
    delete cleaned._tsnoB64
    if (typeof cleaned.nodeOpsAttachment === 'number') {
      cleaned.nodeOpsAttachment = baseIndex + cleaned.nodeOpsAttachment
    }
    return { ...message, payload: cleaned }
  })
  return attachments.length > 0 ? { ...parsed, messages, attachments } : parsed
}

function postNative(payload: Record<string, unknown>): void {
  const bridge = (window as NativeRenderWindow).TinyAndroidRender
  if (!bridge) throw new Error('TinyAndroidRender JavascriptInterface is missing')
  bridge.postMessage(JSON.stringify(payload))
}

function bootNativeRenderEntry(options: {
  pageId?: string
  renderer: TreeRenderer
}): void {
  const nativeWindow = window as NativeRenderWindow
  if (!nativeWindow.TinyAndroidRender) {
    throw new Error('TinyAndroidRender JavascriptInterface is missing')
  }
  window.addEventListener('error', (event) => {
    postNative({ type: 'error', message: String(event.message) })
  })
  window.addEventListener('unhandledrejection', (event) => {
    postNative({ type: 'error', message: String(event.reason) })
  })

  let listener: ((frame: TransportFrame) => void) | undefined
  const pending: string[] = []
  let disposed = false

  nativeWindow.__tinyRenderReceive = (raw: string) => {
    if (disposed) return
    if (!listener) {
      pending.push(raw)
      return
    }
    try {
      listener(decodeNativeFrame(raw))
    } catch (error) {
      console.error('[tiny android render] invalid frame', error)
    }
  }

  const transport: Transport = {
    send(frame) {
      if (disposed) return
      postNative({ type: 'frame', frame: JSON.stringify(frame) })
    },
    close() {
      disposed = true
      listener = undefined
      pending.length = 0
    },
    onFrame(next) {
      listener = next
      while (pending.length > 0) {
        const raw = pending.shift()!
        try {
          next(decodeNativeFrame(raw))
        } catch (error) {
          console.error('[tiny android render] invalid queued frame', error)
        }
      }
      return () => {
        if (listener === next) listener = undefined
      }
    },
    sendSync() {
      throw new Error('The native render transport has no synchronous path')
    },
  }

  try {
    installHostBridge(transport)
    const connection = connectHostBridge({
      localRole: 'render',
      peerRole: 'host',
      capabilities: { role: 'render', mode: 'tree' },
    })
    const runtime = bootTreeThread({
      connection,
      renderer: options.renderer,
      ...(options.pageId ? { initialPageId: options.pageId } : {}),
      nowUs: () => {
        if (
          typeof performance !== 'undefined'
          && typeof performance.timeOrigin === 'number'
          && performance.timeOrigin > 1e12
        ) {
          const elapsed = performance.now()
          if (elapsed >= 0 && elapsed < 1e11) {
            return (performance.timeOrigin + elapsed) * 1000
          }
        }
        return Date.now() * 1000
      },
    })
    installPageLifecycleBridge(runtime.connection)
    postNative({ type: 'ready', pageId: options.pageId ?? null })
  } catch (error) {
    postNative({ type: 'error', message: String(error) })
  }
}

const params = new URLSearchParams(window.location.search)
const appId = params.get('app') ?? ''
const assetsBase = new URL(
  `../apps/${encodeURIComponent(appId)}/assets/`,
  window.location.href,
).href

installRemoteCanvas()

const hostEvents = createRenderHostEventBus()
;(window as NativeRenderWindow).__tinyRenderHostEvent = (rawEvent) => {
  const event = typeof rawEvent === 'string'
    ? (JSON.parse(rawEvent) as { name?: string; payload?: unknown })
    : rawEvent
  if (typeof event?.name !== 'string' || event.name.length === 0) return
  hostEvents.emit(event.name, event.payload)
}

const entry = createGlassRenderEntry({
  hostEvents: hostEvents.source,
  textInputHost: 'dom',
  container: document.getElementById('app') ?? document.body,
  resolveAssetUrl: (src, sourcePath) => {
    const reference = resolveAssetReference(sourcePath || '', src)
    if (!reference) return undefined
    return assetsBase
      + reference.path.split('/').map(encodeURIComponent).join('/')
      + reference.suffix
  },
})

entry.prepare?.()
const renderer = entry.createRenderer()
bootNativeRenderEntry({
  pageId: params.get('pageId') ?? undefined,
  renderer,
})
