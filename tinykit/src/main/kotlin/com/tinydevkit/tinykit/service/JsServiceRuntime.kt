package com.tinydevkit.tinykit.service

/**
 * Engine-agnostic service thread runtime interface.
 * Default implementation uses QuickJS (`QuickJsServiceEngine`); alternative engines
 * (e.g., PrimJS or V8) can be swapped in without touching `HostCoreRuntime`.
 */
interface JsServiceRuntime {
    var onFrame: ((String) -> Unit)?
    var onLog: ((String, String) -> Unit)?
    var onError: ((String) -> Unit)?
    var onCanvas: ((String) -> Unit)?

    fun start(
        engineSource: String,
        appDataJson: String,
        hostInfoJson: String,
        syncHostCall: ((method: String, payloadJson: String) -> String)? = null,
        skylineBridge: SkylineServiceBridgeHandler? = null,
    )

    fun receiveFrame(frameJson: String)
    fun stop()
}

interface SkylineServiceBridgeHandler {
    fun clearStyleSheets(pageId: String)
    fun appendSourceStylesheet(pageId: String, stylePath: String, content: String, scopeId: Int)
    fun applyOperationsBinary(pageId: String, tsnoBytes: ByteArray)
    fun flush(pageId: String)

    fun workletCreateShared(initialJson: String): Int = 0
    fun workletGetShared(sharedId: Int): String = "0"
    fun workletSetShared(sharedId: Int, valueJson: String) {}
    fun workletStartAnimation(sharedId: Int, specJson: String) {}
    fun workletCancelAnimation(sharedId: Int) {}
    fun workletRegisterMapper(
        numericPageId: Int,
        nodeId: String,
        depsJson: String,
        workletHash: String,
        asString: String,
        closureJson: String,
    ): Int = 0
    fun workletUnregisterMapper(mapperId: Int) {}
    fun workletRegisterEventBinding(
        numericPageId: Int,
        nodeId: String,
        eventName: String,
        workletHash: String,
        asString: String,
        closureJson: String,
    ) {}
    fun workletUnregisterEventBinding(numericPageId: Int, nodeId: String, eventName: String) {}
}
