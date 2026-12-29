package com.tinydevkit.tinykit

import android.content.Context
import android.content.res.Configuration
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

data class AppInfo(
    val id: String,
    val label: String,
    val title: String,
    val pages: Int,
    val firstPage: String,
) {
    companion object {
        fun fromJson(obj: JSONObject): AppInfo = AppInfo(
            id = obj.optString("id"),
            label = obj.optString("label"),
            title = obj.optString("title"),
            pages = obj.optInt("pages", 0),
            firstPage = obj.optString("firstPage"),
        )
    }
}

data class MenuButtonRect(
    val width: Double,
    val height: Double,
    val top: Double,
    val right: Double,
    val bottom: Double,
    val left: Double,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("width", width)
        put("height", height)
        put("top", top)
        put("right", right)
        put("bottom", bottom)
        put("left", left)
    }
}

data class HostSystemInfo(
    val brand: String,
    val model: String,
    val system: String,
    val platform: String,
    val language: String,
    val version: String,
    val sdkVersion: String,
    val pixelRatio: Double,
    val screenWidth: Double,
    val screenHeight: Double,
    val windowWidth: Double,
    val windowHeight: Double,
    val statusBarHeight: Double,
    val safeAreaTop: Double,
    val safeAreaBottom: Double,
    val theme: String,
) {
    val menuButton: MenuButtonRect
        get() {
            val width = 87.0
            val height = 32.0
            val top = statusBarHeight + 6.0
            val right = windowWidth - 8.0
            return MenuButtonRect(
                width = width,
                height = height,
                top = top,
                right = right,
                bottom = top + height,
                left = right - width,
            )
        }

    fun withViewport(widthDp: Double, heightDp: Double): HostSystemInfo = copy(
        windowWidth = if (widthDp > 0) widthDp else windowWidth,
        windowHeight = if (heightDp > 0) heightDp else windowHeight,
    )

    fun toSystemInfoJson(): JSONObject = JSONObject().apply {
        put("brand", brand)
        put("model", model)
        put("system", system)
        put("platform", platform)
        put("language", language)
        put("version", version)
        put("SDKVersion", sdkVersion)
        put("pixelRatio", pixelRatio)
        put("screenWidth", screenWidth)
        put("screenHeight", screenHeight)
        put("windowWidth", windowWidth)
        put("windowHeight", windowHeight)
        put("statusBarHeight", statusBarHeight)
        put("theme", theme)
        put("enableDebug", false)
        put("host", JSONObject().put("env", "TinyHost"))
        put(
            "safeArea",
            JSONObject().apply {
                put("left", 0.0)
                put("right", screenWidth)
                put("top", safeAreaTop)
                put("bottom", screenHeight - safeAreaBottom)
                put("width", screenWidth)
                put("height", screenHeight - safeAreaTop - safeAreaBottom)
            },
        )
    }

    fun toHostInfoJson(): JSONObject = JSONObject().apply {
        put("system", toSystemInfoJson())
        put("menuButton", menuButton.toJson())
    }

    companion object {
        fun current(context: Context): HostSystemInfo {
            val metrics = context.resources.displayMetrics
            val density = metrics.density.toDouble().coerceAtLeast(1.0)
            val screenW = metrics.widthPixels / density
            val screenH = metrics.heightPixels / density
            val statusBarResId = context.resources.getIdentifier("status_bar_height", "dimen", "android")
            val statusBarPx = if (statusBarResId > 0) context.resources.getDimensionPixelSize(statusBarResId) else 0
            val statusBarDp = (statusBarPx / density).let { if (it > 0) it else 24.0 }
            val nightMode = (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
            return HostSystemInfo(
                brand = Build.BRAND ?: "Android",
                model = Build.MODEL ?: "Android",
                system = "Android ${Build.VERSION.RELEASE ?: "14"}",
                platform = "android",
                language = Locale.getDefault().toLanguageTag(),
                version = "8.0.50",
                sdkVersion = "3.17.5",
                pixelRatio = density,
                screenWidth = screenW,
                screenHeight = screenH,
                windowWidth = screenW,
                windowHeight = screenH,
                statusBarHeight = statusBarDp,
                safeAreaTop = statusBarDp,
                safeAreaBottom = 0.0,
                theme = if (nightMode) "dark" else "light",
            )
        }
    }
}

data class NavState(
    val custom: Boolean = false,
    val backgroundColor: String = "#FFFFFF",
    val textStyle: String = "black",
    val loading: Boolean = false,
)

data class TabBarItemState(
    val index: Int,
    val text: String,
    val pagePath: String,
    val iconPath: String?,
    val selectedIconPath: String?,
    val badge: String?,
    val redDot: Boolean,
)

data class TabBarState(
    val visible: Boolean,
    val custom: Boolean,
    val position: String = "bottom",
    val selectedIndex: Int,
    val color: String,
    val selectedColor: String,
    val backgroundColor: String,
    val borderStyle: String,
    val items: List<TabBarItemState>,
)

data class HostUIState(
    val title: String,
    val path: String,
    val pageId: String?,
    val canBack: Boolean,
    val nav: NavState = NavState(),
    val backgroundColor: String = "#FFFFFF",
    val tabBar: TabBarState? = null,
) {
    val isCustomNavigation: Boolean get() = nav.custom
    val navigationBarBackgroundColor: String get() = nav.backgroundColor
    val navigationBarTextStyle: String get() = nav.textStyle
    val navigationBarLoading: Boolean get() = nav.loading

    companion object {
        fun fromJson(state: JSONObject): HostUIState {
            val navObj = state.optJSONObject("nav") ?: state.optJSONObject("navigationBar")
            val tabObj = state.optJSONObject("tabBar")
            val tabBar = if (tabObj != null) {
                val itemsArr = tabObj.optJSONArray("items") ?: tabObj.optJSONArray("list") ?: JSONArray()
                val items = buildList {
                    for (i in 0 until itemsArr.length()) {
                        val item = itemsArr.optJSONObject(i) ?: continue
                        add(
                            TabBarItemState(
                                index = item.optInt("index", i),
                                text = item.optString("text"),
                                pagePath = item.optString("pagePath"),
                                iconPath = item.optString("iconPath").ifEmpty { null },
                                selectedIconPath = item.optString("selectedIconPath").ifEmpty { null },
                                badge = item.optString("badge").ifEmpty { null },
                                redDot = item.optBoolean("redDot", false),
                            ),
                        )
                    }
                }
                TabBarState(
                    visible = tabObj.optBoolean("visible", false),
                    custom = tabObj.optBoolean("custom", false),
                    position = tabObj.optString("position", "bottom").ifEmpty { "bottom" },
                    selectedIndex = tabObj.optInt("selectedIndex", tabObj.optInt("current", 0)),
                    color = tabObj.optString("color", "#7A7E83"),
                    selectedColor = tabObj.optString("selectedColor", "#07C160"),
                    backgroundColor = tabObj.optString("backgroundColor", "#FFFFFF"),
                    borderStyle = tabObj.optString("borderStyle", "black"),
                    items = items,
                )
            } else {
                null
            }
            val isCustomNav = (navObj?.optBoolean("custom", false) == true) ||
                navObj?.optString("navigationStyle").equals("custom", ignoreCase = true) ||
                state.optString("navigationStyle").equals("custom", ignoreCase = true)
            val navBg = navObj?.optString("backgroundColor")?.ifEmpty { null }
                ?: state.optString("navigationBarBackgroundColor", "#FFFFFF")
            val navTextStyle = navObj?.optString("textStyle")?.ifEmpty { null }
                ?: state.optString("navigationBarTextStyle", "black")
            val navLoading = navObj?.optBoolean("loading", false)
                ?: state.optBoolean("navigationBarLoading", false)
            return HostUIState(
                title = state.optString("title").ifEmpty { null }
                    ?: navObj?.optString("title")?.ifEmpty { null }
                    ?: "",
                path = state.optString("path", ""),
                pageId = state.optString("pageId").ifEmpty { null },
                canBack = state.optBoolean("canBack", false),
                nav = NavState(
                    custom = isCustomNav,
                    backgroundColor = navBg,
                    textStyle = if (navTextStyle.equals("white", ignoreCase = true)) "white" else "black",
                    loading = navLoading,
                ),
                backgroundColor = state.optString("backgroundColor", "#FFFFFF"),
                tabBar = tabBar,
            )
        }
    }
}
