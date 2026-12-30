package com.tinydevkit.host

import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.lifecycleScope
import com.tinydevkit.tinykit.AndroidAssetProvider
import com.tinydevkit.tinykit.AppInfo
import com.tinydevkit.tinykit.TinyProgram
import com.tinydevkit.tinykit.TinySessionPool
import com.tinydevkit.tinykit.explorer.RemoteProgramLoader
import com.tinydevkit.tinykit.rendering.WebViewRenderPool
import com.tinydevkit.tinykit.skyline.SkylineEnginePool
import com.tinydevkit.tinykit.ui.TinyProgramView
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

class MainActivity : ComponentActivity() {
    companion object {
        private const val PREFS_NAME = "tiny.explorer"
        private const val KEY_RECENT = "tiny.explorer.recent"
    }

    private lateinit var bundledAssetProvider: AndroidAssetProvider
    private lateinit var remoteLoader: RemoteProgramLoader
    private lateinit var apps: List<AppInfo>

    private val sessionPool = TinySessionPool<TinyProgram>(maxCapacity = 3) { evicted ->
        evicted.close()
    }

    private val remoteApps = mutableStateListOf<RemoteAppEntry>()
    private val recentUrls = mutableStateListOf<String>()

    private var activeProgram by mutableStateOf<TinyProgram?>(null)
    private var showScanner by mutableStateOf(false)
    private var traceOnLaunch by mutableStateOf(false)
    private var loadError by mutableStateOf<String?>(null)
    private var poolRevision by mutableIntStateOf(0)
    private var smokeMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        bundledAssetProvider = AndroidAssetProvider(this)
        remoteLoader = RemoteProgramLoader(this)
        apps = bundledAssetProvider.listApps()
        loadRecentUrls()

        smokeMode = intent?.getBooleanExtra("TINY_SMOKE", false) == true
        val autoLaunchId = intent?.getStringExtra("TINY_AUTOLAUNCH").orEmpty()
        val launchPage = intent?.getStringExtra("TINY_PAGE").orEmpty()
        val deepLinkUrl = intent?.dataString.orEmpty()

        if (deepLinkUrl.startsWith("tiny://")) {
            openRemote(deepLinkUrl)
        } else if (autoLaunchId.isNotEmpty()) {
            apps.firstOrNull { it.id == autoLaunchId }?.let { found ->
                val target = if (launchPage.isNotEmpty()) found.copy(firstPage = launchPage) else found
                openBundledApp(target)
            }
        }

        // Prewarm 1 idle WebView + Flutter Skyline EngineGroup on main-thread idle so first launch & page push are instant.
        WebViewRenderPool.warmUp(this, bundledAssetProvider)
        SkylineEnginePool.warmUp(this)

        setContent {
            val current = activeProgram
            val liveIds = computeLiveIds(poolRevision)
            val tracingIds = computeTracingIds(poolRevision)

            when {
                current != null -> {
                    TinyProgramView(
                        program = current,
                        onDismissToLauncher = { dismissActiveProgram() },
                        onCloseProgram = { closeActiveProgram() },
                        onReenter = { reenterProgram(current) },
                        onExportTrace = { appId, traceJson -> handleTraceExport(appId, traceJson) },
                    )
                }
                showScanner -> {
                    ExplorerScannerScreen(
                        recentUrls = recentUrls.toList(),
                        onSelectUrl = { url -> openRemote(url) },
                        onCancel = { showScanner = false },
                    )
                }
                else -> {
                    LauncherScreen(
                        apps = apps,
                        remoteApps = remoteApps.toList(),
                        liveAppIds = liveIds,
                        tracingAppIds = tracingIds,
                        maxSessions = sessionPool.maxCapacity,
                        traceOnLaunch = traceOnLaunch,
                        loadError = loadError,
                        onToggleTraceOnLaunch = { traceOnLaunch = !traceOnLaunch },
                        onOpenScanner = { showScanner = true },
                        onOpenApp = { openBundledApp(it) },
                        onOpenRemoteEntry = { openRemoteEntry(it) },
                        onKillSession = { killSession(it) },
                        onKillAllSessions = { killAllBackgroundSessions() },
                        onRemoveRemoteEntry = { removeRemoteEntry(it) },
                    )
                }
            }
        }
    }

    private fun computeLiveIds(@Suppress("UNUSED_PARAMETER") rev: Int): Set<String> =
        sessionPool.liveIds.toSet()

    private fun computeTracingIds(@Suppress("UNUSED_PARAMETER") rev: Int): Set<String> =
        buildSet {
            for (id in sessionPool.liveIds) {
                // Check live sessions via pool lookup
                val active = activeProgram
                if (active != null && active.app.id == id && active.isTracing.value) {
                    add(id)
                }
            }
            for ((id, prog) in sessionLookup) {
                if (!prog.isClosed && prog.isTracing.value) add(id)
            }
        }

    // Secondary reference map for reading isTracing / closeAndExportTrace cleanly
    private val sessionLookup = LinkedHashMap<String, TinyProgram>()

    private fun openBundledApp(app: AppInfo) {
        val (program, reused) = sessionPool.acquire(app.id) {
            TinyProgram(
                context = this,
                initialApp = app,
                assetProvider = bundledAssetProvider,
                smoke = smokeMode,
                traceOnLaunch = traceOnLaunch,
            ).also { sessionLookup[app.id] = it }
        }
        if (reused) {
            program.setVisible(true)
        }
        activeProgram = program
        poolRevision++
    }

    private fun openRemoteEntry(entry: RemoteAppEntry) {
        val existing = sessionLookup[entry.app.id]
        if (existing != null && !existing.isClosed && sessionPool.contains(entry.app.id)) {
            sessionPool.acquire(entry.app.id) { existing }
            existing.setVisible(true)
            activeProgram = existing
            poolRevision++
            return
        }
        openRemote(entry.rawUrl)
    }

    private fun openRemote(rawUrl: String) {
        showScanner = false
        loadError = null
        lifecycleScope.launch {
            try {
                val loaded = remoteLoader.load(rawUrl)
                rememberRecentUrl(rawUrl)
                remoteLoader.onReloadRequested = { openRemote(rawUrl) }

                val existingIdx = remoteApps.indexOfFirst { it.rawUrl == rawUrl }
                if (existingIdx >= 0) {
                    val prevId = remoteApps[existingIdx].app.id
                    if (prevId != loaded.app.id) {
                        killSession(prevId, exportIfTracing = false)
                    }
                    remoteApps.removeAt(existingIdx)
                }

                val entry = RemoteAppEntry(
                    rawUrl = rawUrl,
                    hostDisplay = loaded.target.hostDisplay,
                    app = loaded.app,
                    appRoot = loaded.appRoot,
                )
                remoteApps.add(0, entry)

                // Replace any previous session so fresh LAN artifacts take effect
                killSession(loaded.app.id, exportIfTracing = false)
                val remoteAssets = AndroidAssetProvider(this@MainActivity, externalAppRoot = loaded.appRoot)
                val (program, _) = sessionPool.acquire(loaded.app.id) {
                    TinyProgram(
                        context = this@MainActivity,
                        initialApp = loaded.app,
                        assetProvider = remoteAssets,
                        smoke = smokeMode,
                        traceOnLaunch = traceOnLaunch,
                    ).also { sessionLookup[loaded.app.id] = it }
                }
                activeProgram = program
                program.setVisible(true)
                poolRevision++
            } catch (t: Throwable) {
                loadError = t.message ?: t.toString()
            }
        }
    }

    private fun reenterProgram(program: TinyProgram) {
        val remoteEntry = remoteApps.firstOrNull { it.app.id == program.app.id }
        if (remoteEntry != null) {
            lifecycleScope.launch {
                try {
                    val loaded = remoteLoader.load(remoteEntry.rawUrl)
                    val idx = remoteApps.indexOfFirst { it.rawUrl == remoteEntry.rawUrl }
                    if (idx >= 0) {
                        remoteApps[idx] = RemoteAppEntry(
                            rawUrl = remoteEntry.rawUrl,
                            hostDisplay = loaded.target.hostDisplay,
                            app = loaded.app,
                            appRoot = loaded.appRoot,
                        )
                    }
                    val remoteAssets = AndroidAssetProvider(this@MainActivity, externalAppRoot = loaded.appRoot)
                    program.reload(
                        newApp = loaded.app,
                        newAssetProvider = remoteAssets,
                        newTraceOnLaunch = traceOnLaunch || program.isTracing.value,
                    )
                    poolRevision++
                } catch (_: Throwable) {
                    program.reload(newTraceOnLaunch = traceOnLaunch || program.isTracing.value)
                }
            }
            return
        }
        program.reload(newTraceOnLaunch = traceOnLaunch || program.isTracing.value)
    }

    private fun dismissActiveProgram() {
        val current = activeProgram ?: return
        current.setVisible(false)
        activeProgram = null
        poolRevision++
    }

    private fun closeActiveProgram() {
        val current = activeProgram ?: return
        activeProgram = null
        killSession(current.app.id, exportIfTracing = false)
    }

    private fun killSession(appId: String, exportIfTracing: Boolean = true) {
        if (activeProgram?.app?.id == appId) {
            activeProgram = null
        }
        val prog = sessionLookup.remove(appId)
        if (exportIfTracing && prog != null && prog.isTracing.value) {
            val traceJson = prog.closeAndExportTrace()
            if (traceJson != null) {
                handleTraceExport(appId, traceJson)
            }
        }
        sessionPool.remove(appId)
        poolRevision++
    }

    private fun killAllBackgroundSessions() {
        val activeId = activeProgram?.app?.id
        for (id in sessionPool.liveIds.toList()) {
            if (id != activeId) {
                killSession(id, exportIfTracing = true)
            }
        }
    }

    private fun removeRemoteEntry(entry: RemoteAppEntry) {
        killSession(entry.app.id, exportIfTracing = true)
        remoteApps.removeAll { it.rawUrl == entry.rawUrl }
    }

    private fun isRemoteApp(appId: String): Boolean =
        remoteApps.any { it.app.id == appId }

    private fun handleTraceExport(appId: String, traceJson: String) {
        if (isRemoteApp(appId) && remoteLoader.sendTraceExport(traceJson)) {
            return
        }
        runCatching {
            val tracesDir = File(cacheDir, "traces").apply { mkdirs() }
            val file = File(tracesDir, "tiny-$appId-${System.currentTimeMillis()}.perfetto.json")
            file.writeText(traceJson, Charsets.UTF_8)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(share, "导出 Perfetto Trace"))
        }
    }

    private fun loadRecentUrls() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_RECENT, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrElse { JSONArray() }
        recentUrls.clear()
        for (i in 0 until arr.length()) {
            val u = arr.optString(i)
            if (u.isNotEmpty()) recentUrls.add(u)
        }
    }

    private fun rememberRecentUrl(url: String) {
        recentUrls.removeAll { it == url }
        recentUrls.add(0, url)
        while (recentUrls.size > 8) {
            recentUrls.removeAt(recentUrls.lastIndex)
        }
        val arr = JSONArray()
        for (u in recentUrls) arr.put(u)
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RECENT, arr.toString())
            .apply()
    }

    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW) {
            val keep = activeProgram?.app?.id
            sessionPool.evictAllExcept(keep)
            sessionLookup.keys.filter { it != keep }.forEach { sessionLookup.remove(it) }
            poolRevision++
            if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                WebViewRenderPool.clear()
            }
        }
    }

    override fun onDestroy() {
        activeProgram = null
        remoteLoader.disconnect()
        sessionPool.clear()
        sessionLookup.clear()
        WebViewRenderPool.clear()
        super.onDestroy()
    }
}
