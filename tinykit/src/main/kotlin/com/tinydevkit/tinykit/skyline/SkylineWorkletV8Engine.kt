package com.tinydevkit.tinykit.skyline

import android.util.Log
import com.sun.jna.Pointer
import java.util.concurrent.atomic.AtomicBoolean

internal object V8WorkletNative {
    init {
        System.loadLibrary("c++_shared")
        System.loadLibrary("v8android")
        System.loadLibrary("tiny_v8_jni")
    }

    @JvmStatic
    external fun nativeCreate(allocZeroedAddress: Long): Long

    @JvmStatic
    external fun nativeTrampolineAddress(): Long

    @JvmStatic
    external fun nativeEvaluate(
        handle: Long,
        hash: Long,
        code: String,
        closureJson: String,
    ): String?

    @JvmStatic
    external fun nativeDestroy(handle: Long)
}

/**
 * Independent V8 Isolate running compiled `'worklet'` functions synchronously on the
 * Flutter UI thread (`1.ui`) via a pure C ABI trampoline (ADR-0036 Phase 3).
 *
 * Mirrors iOS `SkylineWorkletJSCoreEngine.swift` without per-frame JNI transitions.
 */
class SkylineWorkletV8Engine(
    allocZeroedAddress: Long = TinySkylineNative.allocZeroedAddress(),
) {
    companion object {
        private const val TAG = "TinyV8Worklet"
    }

    private val disposed = AtomicBoolean(false)

    @Volatile
    private var handle: Long = V8WorkletNative.nativeCreate(allocZeroedAddress)

    private val trampolineAddress: Long = if (handle != 0L) {
        V8WorkletNative.nativeTrampolineAddress()
    } else {
        0L
    }

    val isReady: Boolean
        get() = !disposed.get() && handle != 0L && trampolineAddress != 0L

    /** Register the pure C trampoline on Rust `SkylineWindow` `windowId`. */
    fun attachToWindow(windowId: Int): Boolean {
        val h = handle
        if (disposed.get() || h == 0L || trampolineAddress == 0L || windowId == 0) {
            Log.w(TAG, "skip attaching worklet engine (window=$windowId ready=$isReady)")
            return false
        }
        val rc = TinySkylineNative.lib.tiny_skyline_worklet_register_eval_callback(
            windowId,
            Pointer.createConstant(trampolineAddress),
            Pointer.createConstant(h),
        )
        if (rc != TinySkylineNative.OK) {
            Log.e(TAG, "tiny_skyline_worklet_register_eval_callback failed rc=$rc window=$windowId")
            return false
        }
        return true
    }

    /**
     * Unregister the C trampoline from Rust before destroying the window or engine so
     * no in-flight VSync frame or UI event can dereference a freed Isolate.
     */
    fun detachFromWindow(windowId: Int) {
        if (windowId == 0) return
        TinySkylineNative.lib.tiny_skyline_worklet_register_eval_callback(windowId, null, null)
    }

    /** Direct evaluation entrypoint for diagnostics and instrumented tests. */
    fun evaluate(hash: Long, code: String, closureJson: String): String? {
        val h = handle
        if (disposed.get() || h == 0L) return null
        return V8WorkletNative.nativeEvaluate(h, hash, code, closureJson)
    }

    fun dispose() {
        if (!disposed.compareAndSet(false, true)) return
        val h = handle
        handle = 0L
        if (h != 0L) {
            V8WorkletNative.nativeDestroy(h)
        }
    }
}
