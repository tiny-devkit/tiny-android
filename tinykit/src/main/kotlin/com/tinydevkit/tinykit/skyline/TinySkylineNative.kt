package com.tinydevkit.tinykit.skyline

import com.sun.jna.Callback
import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.NativeLibrary
import com.sun.jna.Pointer
import com.sun.jna.ptr.LongByReference
import com.sun.jna.ptr.PointerByReference
import java.nio.charset.StandardCharsets

/**
 * Direct JNA binding to the `tiny_skyline_*` pure C ABI exported by `libtiny_host_core_ffi.so`.
 *
 * UniFFI Kotlin bindings, this JNA interface, and Dart `DynamicLibrary.open('libtiny_host_core_ffi.so')`
 * all map to the exact same loaded shared library instance in process memory.
 */
interface TinySkylineNativeLib : Library {

    interface HostEventCallback : Callback {
        fun invoke(
            windowId: Int,
            pageId: Int,
            nodeId: Int,
            eventKind: Int,
            payloadPtr: Pointer?,
            payloadLen: Long,
            userData: Pointer?,
        )
    }

    fun tiny_skyline_abi_version(): Int
    fun tiny_skyline_ffi_ensure_linked(): Int

    fun tiny_skyline_window_create(width: Float, height: Float, dpr: Float): Int
    fun tiny_skyline_window_destroy(windowId: Int): Int
    fun tiny_skyline_latest_window_id(): Int
    fun tiny_skyline_register_host_event_callback(
        windowId: Int,
        callback: HostEventCallback?,
        userData: Pointer?,
    ): Int

    fun tiny_skyline_page_create(
        windowId: Int,
        pageId: Int,
        width: Float,
        height: Float,
        dpr: Float,
    ): Int

    fun tiny_skyline_page_destroy(windowId: Int, pageId: Int): Int

    fun tiny_skyline_window_push_page_route(
        windowId: Int,
        pageId: Int,
        configPtr: ByteArray,
        configLen: Long,
    ): Int

    fun tiny_skyline_window_pop_page_route(
        windowId: Int,
        delta: Int,
        animated: Byte,
    ): Int

    fun tiny_skyline_page_set_viewport(
        windowId: Int,
        pageId: Int,
        width: Float,
        height: Float,
        dpr: Float,
    ): Int

    fun tiny_skyline_page_set_feature_flags_json(
        windowId: Int,
        pageId: Int,
        jsonPtr: ByteArray,
        jsonLen: Long,
    ): Int

    fun tiny_skyline_page_clear_style_sheets(windowId: Int, pageId: Int): Int

    fun tiny_skyline_page_append_source_stylesheet(
        windowId: Int,
        pageId: Int,
        pathPtr: ByteArray,
        pathLen: Long,
        contentPtr: ByteArray,
        contentLen: Long,
        scopeId: Int,
    ): Int

    fun tiny_skyline_page_append_bincode_stylesheet(
        windowId: Int,
        pageId: Int,
        pathPtr: ByteArray,
        pathLen: Long,
        bytesPtr: ByteArray,
        bytesLen: Long,
        scopeId: Int,
    ): Int

    fun tiny_skyline_page_apply_ops_binary(
        windowId: Int,
        pageId: Int,
        tsnoPtr: ByteArray,
        tsnoLen: Long,
    ): Int

    fun tiny_skyline_page_enqueue_render_ops(
        windowId: Int,
        pageId: Int,
        opsPtr: ByteArray,
        opsLen: Long,
    ): Int

    fun tiny_skyline_page_play_animation_json(
        windowId: Int,
        pageId: Int,
        jsonPtr: ByteArray,
        jsonLen: Long,
    ): Int

    fun tiny_skyline_page_clear_animation_json(
        windowId: Int,
        pageId: Int,
        jsonPtr: ByteArray,
        jsonLen: Long,
    ): Int

    fun tiny_skyline_page_set_hover_active(
        windowId: Int,
        pageId: Int,
        idPtr: ByteArray,
        idLen: Long,
        active: Byte,
    ): Int

    fun tiny_skyline_page_set_input_focused(windowId: Int, pageId: Int, nodeId: Int): Int

    fun tiny_skyline_page_set_texture_id(
        windowId: Int,
        pageId: Int,
        idPtr: ByteArray,
        idLen: Long,
        textureId: Long,
    ): Int

    fun tiny_skyline_page_node_string_id(
        windowId: Int,
        pageId: Int,
        nodeId: Int,
        outPtr: PointerByReference,
        outLen: LongByReference,
    ): Int

    fun tiny_skyline_page_hit_test_json(
        windowId: Int,
        pageId: Int,
        x: Float,
        y: Float,
        outPtr: PointerByReference,
        outLen: LongByReference,
    ): Int

    fun tiny_skyline_page_measure_json(
        windowId: Int,
        pageId: Int,
        idsJsonPtr: ByteArray,
        idsJsonLen: Long,
        outPtr: PointerByReference,
        outLen: LongByReference,
    ): Int

    fun tiny_skyline_page_inspect_tree_json(
        windowId: Int,
        pageId: Int,
        outPtr: PointerByReference,
        outLen: LongByReference,
    ): Int

    fun tiny_skyline_page_hover_config_json(
        windowId: Int,
        pageId: Int,
        idPtr: ByteArray,
        idLen: Long,
        outPtr: PointerByReference,
        outLen: LongByReference,
    ): Int

    fun tiny_skyline_free_buffer(ptr: Pointer?, len: Long)
    fun tiny_skyline_alloc_zeroed(len: Long): Pointer?

    fun tiny_skyline_begin_frame(windowId: Int, timestampUs: Long): Int

    fun tiny_skyline_dispatch_event(
        windowId: Int,
        pageId: Int,
        nodeId: Int,
        eventKind: Int,
        payloadPtr: ByteArray,
        payloadLen: Long,
    ): Int

    // Worklet reactive & animation C ABI
    fun tiny_skyline_worklet_register_eval_callback(
        windowId: Int,
        callback: Pointer?,
        userData: Pointer?,
    ): Int

    fun tiny_skyline_worklet_create_shared(
        windowId: Int,
        initialJsonPtr: ByteArray,
        initialJsonLen: Long,
    ): Int

    fun tiny_skyline_worklet_get_shared_json(
        windowId: Int,
        sharedId: Int,
        outPtr: PointerByReference,
        outLen: LongByReference,
    ): Int

    fun tiny_skyline_worklet_set_shared_json(
        windowId: Int,
        sharedId: Int,
        valueJsonPtr: ByteArray,
        valueJsonLen: Long,
    ): Int

    fun tiny_skyline_worklet_start_animation_json(
        windowId: Int,
        sharedId: Int,
        specJsonPtr: ByteArray,
        specJsonLen: Long,
    ): Int

    fun tiny_skyline_worklet_cancel_animation(windowId: Int, sharedId: Int): Int

    fun tiny_skyline_worklet_register_mapper(
        windowId: Int,
        pageId: Int,
        nodeStrIdPtr: ByteArray,
        nodeStrIdLen: Long,
        depsPtr: IntArray,
        depsLen: Long,
        workletHash: Long,
        asStringPtr: ByteArray,
        asStringLen: Long,
        closureJsonPtr: ByteArray,
        closureJsonLen: Long,
    ): Int

    fun tiny_skyline_worklet_unregister_mapper(windowId: Int, mapperId: Int): Int

    fun tiny_skyline_worklet_register_event_binding(
        windowId: Int,
        pageId: Int,
        nodeStrIdPtr: ByteArray,
        nodeStrIdLen: Long,
        eventNamePtr: ByteArray,
        eventNameLen: Long,
        workletHash: Long,
        asStringPtr: ByteArray,
        asStringLen: Long,
        closureJsonPtr: ByteArray,
        closureJsonLen: Long,
    ): Int

    fun tiny_skyline_worklet_unregister_event_binding(
        windowId: Int,
        pageId: Int,
        nodeStrIdPtr: ByteArray,
        nodeStrIdLen: Long,
        eventNamePtr: ByteArray,
        eventNameLen: Long,
    ): Int

    fun tiny_skyline_trace_set_enabled(windowId: Int, enabled: Byte): Int

    fun tiny_skyline_trace_drain_json(
        windowId: Int,
        outPtr: PointerByReference,
        outLen: LongByReference,
    ): Int
}

object TinySkylineNative {
    const val OK = 0

    // Canonical TINY_SKYLINE_EVT_* values from tiny_skyline_ffi.h
    const val EVT_POINTER_DOWN = 1
    const val EVT_POINTER_MOVE = 2
    const val EVT_POINTER_UP = 3
    const val EVT_POINTER_CANCEL = 4
    const val EVT_TAP = 5
    const val EVT_SCROLL = 6
    const val EVT_INPUT_CHANGE = 7
    const val EVT_INPUT_FOCUS = 8
    const val EVT_INPUT_BLUR = 9
    const val EVT_IMAGE_LOAD = 10
    const val EVT_IMAGE_ERROR = 11
    const val EVT_ENGINE_READY = 12
    const val EVT_SLIVER_MOUNT = 13
    const val EVT_SLIVER_UNMOUNT = 14
    const val EVT_NAVIGATE_BACK = 15
    const val EVT_SWIPER_CHANGE = 16
    const val EVT_SHEET_SIZE_CHANGE = 17
    const val EVT_REFRESHER_REFRESH = 18
    const val EVT_SNAPSHOT_READY = 19
    const val EVT_REFRESHER_PULLING = 20
    const val EVT_REFRESHER_RESTORE = 21
    const val EVT_REFRESHER_ABORT = 22
    const val EVT_SCROLL_START = 23
    const val EVT_SCROLL_END = 24
    const val EVT_DRAG_START = 25
    const val EVT_DRAGGING = 26
    const val EVT_DRAG_END = 27
    const val EVT_INPUT_CONFIRM = 28
    const val EVT_PAGE_SCROLL = 29
    const val EVT_PAGE_REACH_BOTTOM = 30
    const val EVT_PAGE_PULL_DOWN_REFRESH = 31
    const val EVT_PAGE_SCROLL_DONE = 32

    val lib: TinySkylineNativeLib by lazy {
        Native.load("tiny_host_core_ffi", TinySkylineNativeLib::class.java).also {
            it.tiny_skyline_ffi_ensure_linked()
        }
    }

    private val nativeLibrary: NativeLibrary by lazy {
        // Ensure `tiny_skyline_ffi_ensure_linked()` ran so every `tiny_skyline_*` symbol is retained.
        lib
        NativeLibrary.getInstance("tiny_host_core_ffi")
    }

    /** Raw C function address of `tiny_skyline_alloc_zeroed` for zero-JNI Worklet output allocation. */
    fun allocZeroedAddress(): Long {
        val fn = nativeLibrary.getFunction("tiny_skyline_alloc_zeroed")
        return Pointer.nativeValue(fn)
    }

    fun readOwnedRustString(
        call: (outPtr: PointerByReference, outLen: LongByReference) -> Int,
    ): String? {
        val outPtr = PointerByReference()
        val outLen = LongByReference()
        val rc = call(outPtr, outLen)
        val ptr = outPtr.value
        val len = outLen.value
        if (ptr == null) return null
        return try {
            if (rc != OK || len <= 0L) {
                null
            } else {
                val bytes = ptr.getByteArray(0, len.toInt())
                String(bytes, StandardCharsets.UTF_8)
            }
        } finally {
            lib.tiny_skyline_free_buffer(ptr, len)
        }
    }

    fun utf8(text: String): ByteArray = text.toByteArray(StandardCharsets.UTF_8)
}
