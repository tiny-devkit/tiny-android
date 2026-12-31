package com.tinydevkit.tinykit.ui

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color as AndroidColor
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import com.tinydevkit.tinykit.TabBarState
import com.tinydevkit.tinykit.TinyProgram
import kotlinx.coroutines.delay

/**
 * Full-screen Tiny Explorer Jetpack Compose container around a running `TinyProgram`.
 * Mirrors iOS `TinyProgramView.swift` 1:1:
 * - Full-bleed `TinyPageStackHost` where each page owns its own `TinyPageContainerView`
 *   (so default <-> custom page transitions never shift the outgoing viewport)
 * - Floating top-right WeChat-style capsule (`87dp × 32dp`) with 3-dot menu (red dot when recording) + ring dismiss
 * - Top or bottom native tabBar (`50dp` + bottom nav inset) with icons/fallback dot/badge/redDot
 * - Compact bottom action sheet (`重新进入`, `回到首页`, `复制路径`, `性能录制/停止录制`, `关于`)
 * - Floating loading card and modal error card
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TinyProgramView(
    program: TinyProgram,
    onDismissToLauncher: () -> Unit,
    onCloseProgram: () -> Unit,
    onReenter: (() -> Unit)? = null,
    onExportTrace: ((appId: String, traceJson: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val hostView = LocalView.current
    val uiState by program.uiState.collectAsState()
    val loading by program.loading.collectAsState()
    val errorMessage by program.errorMessage.collectAsState()
    val exitRequested by program.exitRequested.collectAsState()
    val isTracing by program.isTracing.collectAsState()

    var showActionSheet by remember { mutableStateOf(false) }
    var showAboutSheet by remember { mutableStateOf(false) }
    var toastMessage by remember { mutableStateOf<String?>(null) }

    // Sync system status bar icon contrast with active page's navigationBarTextStyle
    val prefersDarkChrome = uiState?.nav?.textStyle.equals("white", ignoreCase = true)
    DisposableEffect(hostView, prefersDarkChrome) {
        val window = (context as? Activity)?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, hostView) }
        val prevLight = controller?.isAppearanceLightStatusBars
        controller?.isAppearanceLightStatusBars = !prefersDarkChrome
        onDispose {
            if (prevLight != null) controller.isAppearanceLightStatusBars = prevLight
        }
    }

    LaunchedEffect(toastMessage) {
        if (toastMessage != null) {
            delay(1800)
            toastMessage = null
        }
    }

    LaunchedEffect(exitRequested) {
        if (exitRequested) {
            onCloseProgram()
        }
    }

    BackHandler(enabled = true) {
        if (uiState?.canBack == true) {
            program.back()
        } else {
            onDismissToLauncher()
        }
    }

    val currentPagePath = uiState?.path?.ifEmpty { program.app.firstPage } ?: program.app.firstPage
    val tabBar = uiState?.tabBar?.takeIf { it.visible && !it.custom && it.items.isNotEmpty() }
    val imeVisible = WindowInsets.ime.getBottom(LocalDensity.current) > 0

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.White),
    ) {
        Column(modifier = Modifier.fillMaxSize().imePadding()) {
            if (tabBar != null && tabBar.position == "top") {
                val topPad = if (uiState?.isCustomNavigation == true) 0.dp else 44.dp
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .windowInsetsPadding(
                            WindowInsets.statusBars
                                .union(WindowInsets.displayCutout)
                                .only(WindowInsetsSides.Top),
                        )
                        .padding(top = topPad),
                ) {
                    TinyTabBar(
                        tabBar = tabBar,
                        program = program,
                        onSelectTab = { index -> program.switchTab(index) },
                    )
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                AndroidView(
                    factory = { program.makeNativeView() },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            if (tabBar != null && tabBar.position != "top" && !imeVisible) {
                TinyTabBar(
                    tabBar = tabBar,
                    program = program,
                    onSelectTab = { index -> program.switchTab(index) },
                )
            }
        }

        // Fixed top-right capsule matching getMenuButtonBoundingClientRect() (87dp x 32dp)
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .windowInsetsPadding(
                    WindowInsets.statusBars
                        .union(WindowInsets.displayCutout)
                        .only(WindowInsetsSides.Top),
                )
                .padding(top = 6.dp, end = 8.dp),
        ) {
            TinyCapsuleButton(
                dark = prefersDarkChrome,
                recording = isTracing,
                onMenuClick = { showActionSheet = true },
                onDismissClick = onDismissToLauncher,
            )
        }

        // Floating pill toast banner (matching iOS toastBanner)
        if (toastMessage != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 84.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(Color.Black.copy(alpha = 0.78f))
                    .padding(horizontal = 16.dp, vertical = 10.dp),
            ) {
                Text(
                    text = toastMessage ?: "",
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        // Compact floating loading card (matching iOS loadingOverlay)
        if (loading && errorMessage == null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.04f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .shadow(14.dp, RoundedCornerShape(16.dp))
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.White)
                        .padding(horizontal = 24.dp, vertical = 20.dp),
                ) {
                    CircularProgressIndicator(
                        color = Color(0xFF07C160),
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(28.dp),
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "正在打开 ${program.app.label}…",
                        color = Color(0xFF666666),
                        fontSize = 13.sp,
                    )
                }
            }
        }

        // Modal error card (matching iOS errorOverlay)
        if (errorMessage != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.35f)),
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .widthIn(max = 320.dp)
                        .padding(horizontal = 24.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color.White)
                        .padding(22.dp),
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = Color(0xFFFF9500),
                        modifier = Modifier.size(32.dp),
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Text(
                        text = "小程序加载失败",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color(0xFF111111),
                    )
                    Spacer(modifier = Modifier.height(10.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 180.dp)
                            .verticalScroll(rememberScrollState()),
                    ) {
                        Text(
                            text = errorMessage ?: "",
                            fontSize = 12.sp,
                            color = Color(0xFF666666),
                        )
                    }
                    Spacer(modifier = Modifier.height(14.dp))
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xFF111111))
                            .clickable(onClick = onCloseProgram),
                    ) {
                        Text(
                            text = "关闭",
                            color = Color.White,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }

    if (showActionSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showActionSheet = false },
            sheetState = sheetState,
            containerColor = Color(0xFFF2F2F7),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            showActionSheet = false
                            showAboutSheet = true
                        }
                        .padding(horizontal = 18.dp, vertical = 12.dp),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .size(26.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF07C160)),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Star,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = program.app.label,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF111111),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = currentPagePath,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = Color(0xFF777777),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(text = "关于", fontSize = 12.sp, color = Color(0xFF777777))
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = Color(0xFF999999),
                        modifier = Modifier.size(16.dp),
                    )
                }

                HorizontalDivider(color = Color.Black.copy(alpha = 0.08f))

                Row(
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 18.dp),
                ) {
                    ExplorerActionTile(
                        title = "重新进入",
                        icon = Icons.Filled.Refresh,
                        tint = Color(0xFF111111),
                    ) {
                        showActionSheet = false
                        if (onReenter != null) onReenter() else program.reload()
                    }
                    ExplorerActionTile(
                        title = "回到首页",
                        icon = Icons.Filled.Home,
                        tint = Color(0xFF111111),
                    ) {
                        showActionSheet = false
                        program.reLaunchHome()
                    }
                    ExplorerActionTile(
                        title = "复制路径",
                        icon = Icons.Filled.Share,
                        tint = Color(0xFF111111),
                    ) {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("tiny-path", currentPagePath))
                        showActionSheet = false
                        toastMessage = "已复制：$currentPagePath"
                    }
                    ExplorerActionTile(
                        title = if (isTracing) "停止录制" else "性能录制",
                        icon = if (isTracing) Icons.Filled.Close else Icons.Filled.PlayArrow,
                        tint = if (isTracing) Color(0xFFD93025) else Color(0xFF7359EB),
                    ) {
                        showActionSheet = false
                        if (isTracing) {
                            program.stopTrace()
                            val json = program.exportTraceJson()
                            onExportTrace?.invoke(program.app.id, json)
                            toastMessage = "Perfetto Trace 已导出"
                        } else {
                            program.startTrace()
                            toastMessage = "已开始 Perfetto 性能录制"
                        }
                    }
                }

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp)
                        .background(Color.White)
                        .clickable { showActionSheet = false },
                ) {
                    Text(
                        text = "取消",
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color(0xFF111111),
                    )
                }
            }
        }
    }

    if (showAboutSheet) {
        val aboutState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAboutSheet = false },
            sheetState = aboutState,
            containerColor = Color(0xFFF2F2F7),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 12.dp)
                    .windowInsetsPadding(WindowInsets.navigationBars),
            ) {
                Text(
                    text = "关于小程序",
                    fontSize = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color(0xFF111111),
                )
                Spacer(modifier = Modifier.height(12.dp))
                AboutCard(
                    rows = listOf(
                        "名称" to program.app.label,
                        "AppID" to program.app.id,
                        "页面总数" to "${program.app.pages}",
                        "当前页面" to currentPagePath,
                        "默认首页" to program.app.firstPage,
                    ),
                )
                Spacer(modifier = Modifier.height(12.dp))
                AboutCard(
                    rows = listOf(
                        "引擎" to "Tiny (glass-easel)",
                        "逻辑层" to "QuickJS",
                        "渲染层" to "Android WebView / Skyline (TSNO v1)",
                    ),
                )
                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }
}

@Composable
private fun ExplorerActionTile(
    title: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(72.dp)
            .clickable(onClick = onClick),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(54.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color.White),
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
        }
        Spacer(modifier = Modifier.height(7.dp))
        Text(text = title, fontSize = 11.sp, color = Color(0xFF666666), maxLines = 1)
    }
}

@Composable
private fun AboutCard(rows: List<Pair<String, String>>) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White)
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        rows.forEachIndexed { idx, (label, value) ->
            Row(
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 10.dp),
            ) {
                Text(text = label, fontSize = 13.sp, color = Color(0xFF666666))
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = value,
                    fontSize = 13.sp,
                    color = Color(0xFF111111),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (idx < rows.lastIndex) {
                HorizontalDivider(color = Color.Black.copy(alpha = 0.06f))
            }
        }
    }
}

/**
 * Exact visual match to iOS `TinyProgramView.capsuleMenu` (`CapsuleDots` + `CapsuleRing`).
 */
@Composable
private fun TinyCapsuleButton(
    dark: Boolean,
    recording: Boolean,
    onMenuClick: () -> Unit,
    onDismissClick: () -> Unit,
) {
    val foreground = if (dark) Color.White else Color.Black
    val fill = if (dark) Color.White.copy(alpha = 0.14f) else Color.Black.copy(alpha = 0.045f)
    val stroke = if (dark) Color.White.copy(alpha = 0.18f) else Color.Black.copy(alpha = 0.08f)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .width(87.dp)
            .height(32.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(fill)
            .border(0.5.dp, stroke, RoundedCornerShape(16.dp)),
    ) {
        // Left: 3 dots (3.5dp, 5dp, 3.5dp; left dot turns red while tracing)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .weight(1f)
                .fillMaxSize()
                .clickable(onClick = onMenuClick),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.5.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(3.5.dp)
                        .clip(CircleShape)
                        .background(if (recording) Color(0xFFD93025) else foreground.copy(alpha = 0.85f)),
                )
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(foreground.copy(alpha = 0.85f)),
                )
                Box(
                    modifier = Modifier
                        .size(3.5.dp)
                        .clip(CircleShape)
                        .background(foreground.copy(alpha = 0.85f)),
                )
            }
        }
        Box(
            modifier = Modifier
                .width(1.dp)
                .height(14.dp)
                .background(foreground.copy(alpha = 0.16f)),
        )
        // Right: Ring (14dp border 1.5dp + 4.5dp center dot)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .weight(1f)
                .fillMaxSize()
                .clickable(onClick = onDismissClick),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(14.dp)
                    .border(1.5.dp, foreground.copy(alpha = 0.8f), CircleShape),
            ) {
                Box(
                    modifier = Modifier
                        .size(4.5.dp)
                        .clip(CircleShape)
                        .background(foreground.copy(alpha = 0.8f)),
                )
            }
        }
    }
}

@Composable
private fun TinyTabBar(
    tabBar: TabBarState,
    program: TinyProgram,
    onSelectTab: (Int) -> Unit,
) {
    val bg = parseColorOr(tabBar.backgroundColor, Color.White)
    val normalColor = parseColorOr(tabBar.color, Color(0xFF7A7E83))
    val selectedColor = parseColorOr(tabBar.selectedColor, Color(0xFF07C160))
    val borderColor = Color.Black.copy(alpha = if (tabBar.borderStyle.equals("white", ignoreCase = true)) 0.08f else 0.16f)
    val isBottom = tabBar.position != "top"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(bg)
            .let { if (isBottom) it.windowInsetsPadding(WindowInsets.navigationBars) else it },
    ) {
        if (isBottom) HorizontalDivider(thickness = 0.5.dp, color = borderColor)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(50.dp)
                .padding(top = 5.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            tabBar.items.forEachIndexed { index, item ->
                val selected = index == tabBar.selectedIndex
                val itemColor = if (selected) selectedColor else normalColor
                val iconPath = if (selected) item.selectedIconPath ?: item.iconPath else item.iconPath
                val bitmap = remember(program.app.id, iconPath) {
                    iconPath?.let { program.loadAssetBitmap(it)?.asImageBitmap() }
                }
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxSize()
                        .clickable { onSelectTab(index) },
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.size(24.dp),
                    ) {
                        if (bitmap != null) {
                            Image(
                                bitmap = bitmap,
                                contentDescription = item.text,
                                modifier = Modifier.size(24.dp),
                            )
                        } else {
                            Box(
                                modifier = Modifier
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(itemColor),
                            )
                        }
                        if (!item.badge.isNullOrEmpty()) {
                            Box(
                                contentAlignment = Alignment.Center,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 5.dp, y = (-3).dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(Color(0xFFFA5151))
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                            ) {
                                Text(
                                    text = item.badge,
                                    color = Color.White,
                                    fontSize = 9.sp,
                                    fontWeight = FontWeight.Bold,
                                    lineHeight = 10.sp,
                                )
                            }
                        } else if (item.redDot) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 5.dp, y = (-1).dp)
                                    .size(7.dp)
                                    .clip(CircleShape)
                                    .background(Color(0xFFFA5151)),
                            )
                        }
                    }
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = item.text,
                        color = itemColor,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        if (!isBottom) HorizontalDivider(thickness = 0.5.dp, color = borderColor)
    }
}

private fun parseColorOr(raw: String?, fallback: Color): Color {
    if (raw.isNullOrBlank()) return fallback
    val normalized = raw.trim()
    val hex = when {
        normalized.startsWith("#") && normalized.length == 4 -> {
            val r = normalized[1]
            val g = normalized[2]
            val b = normalized[3]
            "#$r$r$g$g$b$b"
        }
        else -> normalized
    }
    return runCatching { Color(AndroidColor.parseColor(hex)) }.getOrDefault(fallback)
}
