package com.tinydevkit.tinykit

import android.content.Context
import android.content.res.AssetManager
import org.json.JSONObject
import java.io.File
import java.io.InputStream

/**
 * Abstraction for reading bundled TinyKit runtime assets (`tiny-runtime/`) and
 * mini-program app data (`tiny-apps/apps/<id>/...`) from either Android `AssetManager`
 * or an unpacked filesystem directory (e.g., downloaded/dev bundles).
 */
interface TinyAssetProvider {
    fun readRuntimeText(relativePath: String): String
    fun openRuntimeStream(relativePath: String): InputStream?
    fun readAppText(appId: String, relativePath: String): String?
    fun readAppBytes(appId: String, relativePath: String): ByteArray?
    fun openAppStream(appId: String, relativePath: String): InputStream?
    fun listApps(): List<AppInfo>

    /**
     * Returns a filesystem root directory containing `apps/<appId>/...` so Flutter
     * Skyline (`dart:io` image/font loaders) can read local app assets directly.
     */
    fun ensureExtractedAppRoot(appId: String): File
}

class AndroidAssetProvider(
    private val context: Context,
    private val runtimeAssetRoot: String = "tiny-runtime",
    private val appsAssetRoot: String = "tiny-apps",
    private val externalAppRoot: File? = null,
) : TinyAssetProvider {

    private val assets: AssetManager get() = context.assets

    override fun readRuntimeText(relativePath: String): String {
        val clean = relativePath.trimStart('/')
        return assets.open("$runtimeAssetRoot/$clean").bufferedReader().use { it.readText() }
    }

    override fun openRuntimeStream(relativePath: String): InputStream? {
        val clean = relativePath.trimStart('/')
        return runCatching { assets.open("$runtimeAssetRoot/$clean") }.getOrNull()
    }

    override fun readAppText(appId: String, relativePath: String): String? {
        val stream = openAppStream(appId, relativePath) ?: return null
        return stream.bufferedReader().use { it.readText() }
    }

    override fun readAppBytes(appId: String, relativePath: String): ByteArray? {
        val stream = openAppStream(appId, relativePath) ?: return null
        return stream.use { it.readBytes() }
    }

    override fun openAppStream(appId: String, relativePath: String): InputStream? {
        val clean = relativePath.trimStart('/')
        if (externalAppRoot != null) {
            val file = File(externalAppRoot, "apps/$appId/$clean")
            if (file.isFile) return file.inputStream()
        }
        return runCatching { assets.open("$appsAssetRoot/apps/$appId/$clean") }.getOrNull()
    }

    override fun listApps(): List<AppInfo> {
        val jsonText = if (externalAppRoot != null && File(externalAppRoot, "apps.json").isFile) {
            File(externalAppRoot, "apps.json").readText()
        } else {
            runCatching {
                assets.open("$appsAssetRoot/apps.json").bufferedReader().use { it.readText() }
            }.getOrNull() ?: return emptyList()
        }
        val root = JSONObject(jsonText)
        val arr = root.optJSONArray("apps") ?: return emptyList()
        return buildList {
            for (i in 0 until arr.length()) {
                arr.optJSONObject(i)?.let { add(AppInfo.fromJson(it)) }
            }
        }
    }

    override fun ensureExtractedAppRoot(appId: String): File {
        if (externalAppRoot != null && File(externalAppRoot, "apps/$appId").isDirectory) {
            return externalAppRoot
        }
        val cacheRoot = File(context.cacheDir, "tiny-apps-extracted")
        val targetAppAssets = File(cacheRoot, "apps/$appId/assets")
        val marker = File(cacheRoot, "apps/$appId/.extracted-v1")
        if (marker.isFile && targetAppAssets.isDirectory) {
            return cacheRoot
        }
        copyAssetTree("$appsAssetRoot/apps/$appId/assets", targetAppAssets)
        copyAssetTree("$appsAssetRoot/apps/$appId/styles", File(cacheRoot, "apps/$appId/styles"))
        marker.parentFile?.mkdirs()
        marker.writeText("ok")
        return cacheRoot
    }

    private fun copyAssetTree(assetPath: String, destDir: File) {
        val children = runCatching { assets.list(assetPath) }.getOrNull() ?: return
        if (children.isEmpty()) {
            runCatching {
                assets.open(assetPath).use { input ->
                    destDir.parentFile?.mkdirs()
                    destDir.outputStream().use { output -> input.copyTo(output) }
                }
            }
            return
        }
        destDir.mkdirs()
        for (child in children) {
            copyAssetTree("$assetPath/$child", File(destDir, child))
        }
    }
}
