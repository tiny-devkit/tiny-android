package com.tinydevkit.host

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tinydevkit.tinykit.AppInfo
import com.tinydevkit.tinykit.ui.ChipGlyph
import com.tinydevkit.tinykit.ui.LayersGlyph
import com.tinydevkit.tinykit.ui.QrScannerGlyph
import java.io.File

data class RemoteAppEntry(
    val rawUrl: String,
    val hostDisplay: String,
    val app: AppInfo,
    val appRoot: File,
)

/**
 * Tiny Explorer main launcher screen, mirroring iOS `LauncherView.swift`:
 * - Top bar: "Tiny Explorer" + Cold-start Trace toggle pill + QR Scanner button
 * - Live LRU status bar (`N/3 个小程序保活中` + `全部关闭`)
 * - Remote LAN preview section (`扫码开发 · 局域网预览`)
 * - Bundled fixtures section (`内置示例`)
 */
@Composable
fun LauncherScreen(
    apps: List<AppInfo>,
    remoteApps: List<RemoteAppEntry>,
    liveAppIds: Set<String>,
    tracingAppIds: Set<String>,
    maxSessions: Int,
    traceOnLaunch: Boolean,
    loadError: String?,
    onToggleTraceOnLaunch: () -> Unit,
    onOpenScanner: () -> Unit,
    onOpenApp: (AppInfo) -> Unit,
    onOpenRemoteEntry: (RemoteAppEntry) -> Unit,
    onKillSession: (String) -> Unit,
    onKillAllSessions: () -> Unit,
    onRemoveRemoteEntry: (RemoteAppEntry) -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color(0xFFF2F2F7),
    ) {
        LazyColumn(
            contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars),
        ) {
            // Top bar: Title + Cold-start Trace toggle + QR scanner
            item(key = "header") {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = "Tiny Explorer",
                            fontSize = 28.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF111111),
                            modifier = Modifier.weight(1f),
                        )
                        // Cold-start trace pill
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(999.dp))
                                .background(
                                    if (traceOnLaunch) Color(0xFFD93025).copy(alpha = 0.14f)
                                    else Color.Black.copy(alpha = 0.06f),
                                )
                                .clickable(onClick = onToggleTraceOnLaunch)
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(10.dp)
                                    .clip(CircleShape)
                                    .then(
                                        if (traceOnLaunch) Modifier.background(Color(0xFFD93025))
                                        else Modifier.border(1.5.dp, Color(0xFF666666), CircleShape),
                                    ),
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = if (traceOnLaunch) "冷启录制开" else "冷启录制",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (traceOnLaunch) Color(0xFFD93025) else Color(0xFF555555),
                            )
                        }
                        Spacer(modifier = Modifier.width(4.dp))
                        IconButton(onClick = onOpenScanner) {
                            QrScannerGlyph(color = Color(0xFF111111), size = 23.dp)
                        }
                    }

                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "支持扫码连接 tiny dev --lan 实时预览，也支持运行内置双渲染基准应用。",
                        fontSize = 13.sp,
                        color = Color(0xFF666666),
                    )
                    Spacer(modifier = Modifier.height(8.dp))

                    // Fixed-height live session status bar
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(28.dp),
                    ) {
                        ChipGlyph(
                            color = if (liveAppIds.isEmpty()) Color(0xFF777777) else Color(0xFF007AFF),
                            size = 15.dp,
                        )
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = "${liveAppIds.size}/$maxSessions 个小程序保活中",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = if (liveAppIds.isEmpty()) Color(0xFF777777) else Color(0xFF007AFF),
                            modifier = Modifier.weight(1f),
                        )
                        if (liveAppIds.isNotEmpty()) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0xFFD93025).copy(alpha = 0.10f))
                                    .clickable(onClick = onKillAllSessions)
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            ) {
                                Text(
                                    text = "全部关闭",
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFFD93025),
                                )
                            }
                        }
                    }
                }
            }

            if (loadError != null) {
                item(key = "error") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color(0xFFFF9500).copy(alpha = 0.10f))
                            .padding(16.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                tint = Color(0xFFE67E00),
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = "加载失败",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFFE67E00),
                            )
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = loadError,
                            fontSize = 12.sp,
                            color = Color(0xFF555555),
                        )
                    }
                }
            }

            // Remote LAN preview section
            if (remoteApps.isNotEmpty()) {
                item(key = "remote-header") {
                    Text(
                        text = "扫码开发 · 局域网预览",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF666666),
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
                itemsIndexed(remoteApps, key = { _, e -> e.rawUrl }) { _, entry ->
                    val isLive = liveAppIds.contains(entry.app.id)
                    val isTracing = tracingAppIds.contains(entry.app.id)
                    RemoteAppCard(
                        entry = entry,
                        isLive = isLive,
                        isTracing = isTracing,
                        onOpen = { onOpenRemoteEntry(entry) },
                        onKill = { onKillSession(entry.app.id) },
                        onRemove = { onRemoveRemoteEntry(entry) },
                    )
                }
            }

            // Bundled fixtures section
            item(key = "bundled-header") {
                Text(
                    text = "内置示例",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF666666),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            if (apps.isEmpty()) {
                item(key = "empty") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(16.dp))
                            .background(Color.White)
                            .padding(18.dp),
                    ) {
                        Text(
                            text = "没有找到小程序",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF111111),
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "请先运行 pnpm android:assets 生成产物，或点击右上角扫码连接本地开发服务。",
                            fontSize = 13.sp,
                            color = Color(0xFF666666),
                        )
                    }
                }
            } else {
                itemsIndexed(apps, key = { _, app -> app.id }) { index, app ->
                    val isLive = liveAppIds.contains(app.id)
                    val isTracing = tracingAppIds.contains(app.id)
                    BundledAppCard(
                        app = app,
                        index = index,
                        isLive = isLive,
                        isTracing = isTracing,
                        onOpen = { onOpenApp(app) },
                        onKill = { onKillSession(app.id) },
                    )
                }
            }

            // Footer
            item(key = "footer") {
                Column(modifier = Modifier.padding(top = 10.dp, bottom = 16.dp)) {
                    Text(
                        text = "Tiny Explorer",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF777777),
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = "渲染层 Android WebView / Skyline · 逻辑层 QuickJS · 最近 3 个会话保活",
                        fontSize = 11.sp,
                        color = Color(0xFF999999),
                    )
                }
            }
        }
    }
}

@Composable
private fun RemoteAppCard(
    entry: RemoteAppEntry,
    isLive: Boolean,
    isTracing: Boolean,
    onOpen: () -> Unit,
    onKill: () -> Unit,
    onRemove: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(16.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xFF298FFA), Color(0xFF7057F2)),
                        ),
                    ),
            ) {
                QrScannerGlyph(color = Color.White, size = 24.dp)
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = entry.app.label,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF111111),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = entry.hostDisplay,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFF666666),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${entry.app.pages} 个页面",
                        fontSize = 11.sp,
                        color = Color(0xFF888888),
                    )
                    if (isLive) {
                        StatusBadge("保活中", Color(0xFF07C160))
                        if (isTracing) StatusBadge("录制中", Color(0xFFD93025))
                    } else {
                        StatusBadge("已关闭", Color(0xFF888888))
                    }
                }
            }
            if (isLive) {
                CloseSessionPill(onClick = onKill)
            } else {
                IconButton(onClick = onRemove) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "移除记录",
                        tint = Color(0xFF888888),
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun BundledAppCard(
    app: AppInfo,
    index: Int,
    isLive: Boolean,
    isTracing: Boolean,
    onOpen: () -> Unit,
    onKill: () -> Unit,
) {
    val gradients = listOf(
        listOf(Color(0xFF1FB86B), Color(0xFF0A8CC7)),
        listOf(Color(0xFFFA8C38), Color(0xFFE84554)),
        listOf(Color(0xFF7061F2), Color(0xFF33A3F0)),
    )
    val colors = gradients[index % gradients.size]

    Card(
        shape = RoundedCornerShape(18.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clickable(onClick = onOpen)
                .padding(16.dp),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(52.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Brush.linearGradient(colors = colors)),
            ) {
                when (index % 3) {
                    0 -> LayersGlyph(color = Color.White, size = 24.dp)
                    1 -> Icon(
                        imageVector = Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(24.dp),
                    )
                    else -> Icon(
                        imageVector = Icons.Filled.PlayArrow,
                        contentDescription = null,
                        tint = Color.White,
                        modifier = Modifier.size(26.dp),
                    )
                }
            }
            Spacer(modifier = Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = app.label,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF111111),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = if (app.title == app.label) app.firstPage else app.title,
                    fontSize = 13.sp,
                    color = Color(0xFF666666),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "${app.pages} 个页面",
                        fontSize = 11.sp,
                        color = Color(0xFF888888),
                    )
                    if (isLive) {
                        StatusBadge("保活中", Color(0xFF07C160))
                        if (isTracing) StatusBadge("录制中", Color(0xFFD93025))
                    }
                }
            }
            if (isLive) {
                CloseSessionPill(onClick = onKill)
            } else {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = Color(0xFFBBBBBB),
                    modifier = Modifier.size(20.dp),
                )
            }
        }
    }
}

@Composable
private fun StatusBadge(text: String, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(color.copy(alpha = 0.12f))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    ) {
        Text(
            text = text,
            fontSize = 10.sp,
            fontWeight = FontWeight.Medium,
            color = color,
        )
    }
}

@Composable
private fun CloseSessionPill(onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(Color(0xFFD93025).copy(alpha = 0.12f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    ) {
        Icon(
            imageVector = Icons.Filled.Close,
            contentDescription = "关闭",
            tint = Color(0xFFD93025),
            modifier = Modifier.size(13.dp),
        )
        Spacer(modifier = Modifier.width(3.dp))
        Text(
            text = "关闭",
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = Color(0xFFD93025),
        )
    }
}
