package com.tinydevkit.tinykit.ui

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar
import java.util.Locale

/**
 * Pure state machine backing [NativePickerDialog] for all 5 WeChat `<picker>` modes
 * (`selector`, `multiSelector`, `time`, `date`, `region`), matching iOS
 * `NativePickerController.swift`.
 */
internal class NativePickerState(initialPayload: JSONObject) {

    data class RegionCity(val name: String, val districts: List<String>)
    data class RegionProvince(val name: String, val cities: List<RegionCity>)

    companion object {
        val REGION_TREE: List<RegionProvince> = listOf(
            RegionProvince(
                "北京市",
                listOf(RegionCity("北京市", listOf("东城区", "西城区", "朝阳区", "海淀区", "丰台区"))),
            ),
            RegionProvince(
                "上海市",
                listOf(RegionCity("上海市", listOf("黄浦区", "徐汇区", "长宁区", "静安区", "浦东新区"))),
            ),
            RegionProvince(
                "广东省",
                listOf(
                    RegionCity("广州市", listOf("越秀区", "天河区", "海珠区", "白云区")),
                    RegionCity("深圳市", listOf("福田区", "罗湖区", "南山区", "宝安区")),
                ),
            ),
            RegionProvince(
                "浙江省",
                listOf(
                    RegionCity("杭州市", listOf("上城区", "西湖区", "滨江区", "余杭区")),
                    RegionCity("宁波市", listOf("海曙区", "江北区", "鄞州区")),
                ),
            ),
        )

        fun daysInMonth(year: Int, month: Int): Int {
            return when (month) {
                1, 3, 5, 7, 8, 10, 12 -> 31
                4, 6, 9, 11 -> 30
                2 -> if ((year % 4 == 0 && year % 100 != 0) || year % 400 == 0) 29 else 28
                else -> 30
            }
        }
    }

    private var payload: JSONObject = JSONObject(initialPayload.toString())
    val mode: String = payload.optString("mode", "selector").ifEmpty { "selector" }
    val headerText: String = payload.optString("headerText", "").trim()
    private val rangeKey: String = payload.optString("rangeKey", "").trim()
    private val fields: String = payload.optString("fields", "day").ifEmpty { "day" }
    private val customItem: String = payload.optString("customItem", "").trim()
    private val level: String = payload.optString("level", "region").ifEmpty { "region" }

    var columns: MutableList<List<String>> = mutableListOf()
        private set
    var selected: MutableList<Int> = mutableListOf()
        private set

    // Date bounds (year, month 1..12, day 1..31)
    private var startDate = Triple(1970, 1, 1)
    private var endDate = Triple(2050, 12, 31)
    // Time bounds (minutes from midnight 0..1439)
    private var startMinutes = 0
    private var endMinutes = 23 * 60 + 59
    private var hourOffset = 0

    init {
        rebuildColumns()
    }

    fun applyUpdate(update: JSONObject): Boolean {
        val nextMode = update.optString("mode", "")
        if (nextMode.isNotEmpty() && nextMode != mode) return false
        val keys = update.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            if (k != "mode") {
                payload.put(k, update.opt(k))
            }
        }
        rebuildColumns()
        return true
    }

    /**
     * Updates selection for [column] to [row]. Returns the list of column indices
     * whose displayed options or clamped value changed as a side effect.
     */
    fun selectRow(column: Int, row: Int): List<Int> {
        if (column !in columns.indices || column !in selected.indices) return emptyList()
        val maxIdx = (columns[column].size - 1).coerceAtLeast(0)
        selected[column] = row.coerceIn(0, maxIdx)

        return when (mode) {
            "date" -> handleDateSelectionChange(column)
            "time" -> handleTimeSelectionChange(column)
            "region" -> handleRegionSelectionChange(column)
            else -> emptyList()
        }
    }

    fun buildConfirmResult(): JSONObject {
        return when (mode) {
            "selector" -> JSONObject()
                .put("status", "ok")
                .put("value", (selected.firstOrNull() ?: 0).toString())

            "multiSelector" -> JSONObject()
                .put("status", "ok")
                .put("value", JSONArray(selected))

            "time" -> {
                val h = hourOffset + (selected.getOrElse(0) { 0 })
                val m = selected.getOrElse(1) { 0 }
                JSONObject()
                    .put("status", "ok")
                    .put("value", String.format(Locale.US, "%02d:%02d", h, m))
            }

            "date" -> {
                val y = startDate.first + selected.getOrElse(0) { 0 }
                val m = selected.getOrElse(1) { 0 } + 1
                val d = selected.getOrElse(2) { 0 } + 1
                val formatted = when (fields) {
                    "year" -> String.format(Locale.US, "%04d", y)
                    "month" -> String.format(Locale.US, "%04d-%02d", y, m)
                    else -> String.format(Locale.US, "%04d-%02d-%02d", y, m, d)
                }
                JSONObject()
                    .put("status", "ok")
                    .put("value", formatted)
            }

            "region" -> {
                val arr = JSONArray()
                for (i in columns.indices) {
                    val col = columns[i]
                    val idx = selected.getOrElse(i) { 0 }
                    arr.put(if (idx in col.indices) col[idx] else "")
                }
                JSONObject()
                    .put("status", "ok")
                    .put("value", arr)
            }

            else -> JSONObject()
                .put("status", "error")
                .put("errMsg", "showPickerView:fail unsupported picker mode $mode")
        }
    }

    private fun rebuildColumns() {
        columns.clear()
        selected.clear()
        when (mode) {
            "date" -> buildDateColumns()
            "time" -> buildTimeColumns()
            "region" -> buildRegionColumns()
            "multiSelector" -> buildMultiSelectorColumns()
            else -> buildSelectorColumns()
        }
    }

    private fun labelOf(item: Any?): String {
        if (item == null || item === JSONObject.NULL) return ""
        if (rangeKey.isNotEmpty() && item is JSONObject) {
            return item.optString(rangeKey, "")
        }
        return item.toString()
    }

    private fun parseIndex(raw: Any?): Int {
        return when (raw) {
            is Number -> raw.toInt()
            is String -> raw.trim().toIntOrNull() ?: 0
            else -> 0
        }
    }

    private fun buildSelectorColumns() {
        val range = payload.optJSONArray("range") ?: JSONArray()
        val labels = List(range.length()) { i -> labelOf(range.opt(i)) }
        columns.add(labels)
        val rawIdx = parseIndex(payload.opt("value"))
        selected.add(if (labels.isEmpty()) 0 else rawIdx.coerceIn(0, labels.lastIndex))
    }

    private fun buildMultiSelectorColumns() {
        val range = payload.optJSONArray("range") ?: JSONArray()
        val rawValues = payload.optJSONArray("value")
        for (c in 0 until range.length()) {
            val colArr = range.optJSONArray(c) ?: JSONArray()
            val labels = List(colArr.length()) { i -> labelOf(colArr.opt(i)) }
            columns.add(labels)
            val rawIdx = if (rawValues != null && c < rawValues.length()) parseIndex(rawValues.opt(c)) else 0
            selected.add(if (labels.isEmpty()) 0 else rawIdx.coerceIn(0, labels.lastIndex))
        }
    }

    private fun parseTimeMinutes(raw: String?, fallback: Int): Int {
        if (raw.isNullOrBlank()) return fallback
        val parts = raw.trim().split(":")
        if (parts.size < 2) return fallback
        val h = parts[0].toIntOrNull()?.coerceIn(0, 23) ?: return fallback
        val m = parts[1].toIntOrNull()?.coerceIn(0, 59) ?: return fallback
        return h * 60 + m
    }

    private fun buildTimeColumns() {
        val s = parseTimeMinutes(payload.optString("start", ""), 0)
        val e = parseTimeMinutes(payload.optString("end", ""), 23 * 60 + 59)
        startMinutes = minOf(s, e)
        endMinutes = maxOf(s, e)

        val now = Calendar.getInstance()
        val nowMinutes = now.get(Calendar.HOUR_OF_DAY) * 60 + now.get(Calendar.MINUTE)
        val cur = parseTimeMinutes(payload.optString("value", ""), nowMinutes)
            .coerceIn(startMinutes, endMinutes)

        val minH = startMinutes / 60
        val maxH = endMinutes / 60
        hourOffset = minH
        val hours = (minH..maxH).map { String.format(Locale.US, "%02d时", it) }
        val minutes = (0..59).map { String.format(Locale.US, "%02d分", it) }
        columns.add(hours)
        columns.add(minutes)
        selected.add((cur / 60 - minH).coerceIn(0, hours.lastIndex))
        selected.add((cur % 60).coerceIn(0, 59))
    }

    private fun handleTimeSelectionChange(column: Int): List<Int> {
        val h = hourOffset + selected[0]
        val m = selected[1]
        val total = h * 60 + m
        val clamped = total.coerceIn(startMinutes, endMinutes)
        if (clamped == total) return emptyList()
        val nextHIdx = (clamped / 60 - hourOffset).coerceIn(0, columns[0].lastIndex)
        val nextMIdx = (clamped % 60).coerceIn(0, 59)
        val changed = mutableListOf<Int>()
        if (selected[0] != nextHIdx) {
            selected[0] = nextHIdx
            changed.add(0)
        }
        if (selected[1] != nextMIdx) {
            selected[1] = nextMIdx
            changed.add(1)
        }
        return changed.filter { it != column }
    }

    private fun parseDateTriple(raw: String?, fallback: Triple<Int, Int, Int>): Triple<Int, Int, Int> {
        if (raw.isNullOrBlank()) return fallback
        val parts = raw.trim().split("-").mapNotNull { it.toIntOrNull() }
        if (parts.isEmpty()) return fallback
        val y = parts[0].takeIf { it in 1000..9999 } ?: fallback.first
        val m = (parts.getOrNull(1) ?: fallback.second).coerceIn(1, 12)
        val maxD = daysInMonth(y, m)
        val d = (parts.getOrNull(2) ?: fallback.third).coerceIn(1, maxD)
        return Triple(y, m, d)
    }

    private fun compareDates(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int {
        if (a.first != b.first) return a.first.compareTo(b.first)
        if (a.second != b.second) return a.second.compareTo(b.second)
        return a.third.compareTo(b.third)
    }

    private fun clampDate(date: Triple<Int, Int, Int>): Triple<Int, Int, Int> {
        val d = Triple(date.first, date.second.coerceIn(1, 12), date.third.coerceIn(1, daysInMonth(date.first, date.second)))
        if (compareDates(d, startDate) < 0) return startDate
        if (compareDates(d, endDate) > 0) return endDate
        return d
    }

    private fun buildDateColumns() {
        val s = parseDateTriple(payload.optString("start", ""), Triple(1970, 1, 1))
        val e = parseDateTriple(payload.optString("end", ""), Triple(2050, 12, 31))
        if (compareDates(s, e) <= 0) {
            startDate = s
            endDate = e
        } else {
            startDate = e
            endDate = s
        }

        val cal = Calendar.getInstance()
        val today = Triple(cal.get(Calendar.YEAR), cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
        val cur = clampDate(parseDateTriple(payload.optString("value", ""), today))

        val years = (startDate.first..endDate.first).map { "${it}年" }
        columns.add(years)
        selected.add((cur.first - startDate.first).coerceIn(0, years.lastIndex))

        if (fields != "year") {
            val months = (1..12).map { String.format(Locale.US, "%02d月", it) }
            columns.add(months)
            selected.add((cur.second - 1).coerceIn(0, 11))
        }
        if (fields != "year" && fields != "month") {
            val days = (1..daysInMonth(cur.first, cur.second)).map { String.format(Locale.US, "%02d日", it) }
            columns.add(days)
            selected.add((cur.third - 1).coerceIn(0, days.lastIndex))
        }
    }

    private fun handleDateSelectionChange(column: Int): List<Int> {
        val y = startDate.first + selected[0]
        val m = if (selected.size >= 2) selected[1] + 1 else 1
        val d = if (selected.size >= 3) selected[2] + 1 else 1
        val clamped = clampDate(Triple(y, m, d))
        val changed = mutableListOf<Int>()

        val nextYIdx = (clamped.first - startDate.first).coerceIn(0, columns[0].lastIndex)
        if (selected[0] != nextYIdx) {
            selected[0] = nextYIdx
            changed.add(0)
        }
        if (columns.size >= 2) {
            val nextMIdx = (clamped.second - 1).coerceIn(0, 11)
            if (selected[1] != nextMIdx) {
                selected[1] = nextMIdx
                changed.add(1)
            }
        }
        if (columns.size >= 3) {
            val dayCount = daysInMonth(clamped.first, clamped.second)
            val prevCount = columns[2].size
            if (prevCount != dayCount) {
                columns[2] = (1..dayCount).map { String.format(Locale.US, "%02d日", it) }
                changed.add(2)
            }
            val nextDIdx = (clamped.third - 1).coerceIn(0, dayCount - 1)
            if (selected[2] != nextDIdx) {
                selected[2] = nextDIdx
                if (2 !in changed) changed.add(2)
            }
        }
        return changed.filter { it != column || (column == 2 && changed.contains(2)) }
    }

    private fun regionColCount(): Int = when (level) {
        "province" -> 1
        "city" -> 2
        else -> 3
    }

    private fun withCustomItem(items: List<String>): List<String> =
        if (customItem.isNotEmpty()) listOf(customItem) + items else items

    private fun buildRegionColumns() {
        val colCount = regionColCount()
        val valArr = payload.optJSONArray("value")
        val pName = valArr?.optString(0, "") ?: ""
        val cName = valArr?.optString(1, "") ?: ""
        val dName = valArr?.optString(2, "") ?: ""

        val provinces = withCustomItem(REGION_TREE.map { it.name })
        val pIdx = provinces.indexOf(pName).takeIf { it >= 0 } ?: 0
        columns.add(provinces)
        selected.add(pIdx)

        if (colCount >= 2) {
            val cities = citiesForProvinceIndex(pIdx)
            val cIdx = cities.indexOf(cName).takeIf { it >= 0 } ?: 0
            columns.add(cities)
            selected.add(cIdx)
            if (colCount >= 3) {
                val districts = districtsFor(pIdx, cIdx)
                val dIdx = districts.indexOf(dName).takeIf { it >= 0 } ?: 0
                columns.add(districts)
                selected.add(dIdx)
            }
        }
    }

    private fun citiesForProvinceIndex(pIdx: Int): List<String> {
        val offset = if (customItem.isNotEmpty()) 1 else 0
        val treeIdx = pIdx - offset
        if (treeIdx !in REGION_TREE.indices) {
            return if (customItem.isNotEmpty()) listOf(customItem) else emptyList()
        }
        return withCustomItem(REGION_TREE[treeIdx].cities.map { it.name })
    }

    private fun districtsFor(pIdx: Int, cIdx: Int): List<String> {
        val offset = if (customItem.isNotEmpty()) 1 else 0
        val pTreeIdx = pIdx - offset
        val cTreeIdx = cIdx - offset
        if (pTreeIdx !in REGION_TREE.indices) {
            return if (customItem.isNotEmpty()) listOf(customItem) else emptyList()
        }
        val cities = REGION_TREE[pTreeIdx].cities
        if (cTreeIdx !in cities.indices) {
            return if (customItem.isNotEmpty()) listOf(customItem) else emptyList()
        }
        return withCustomItem(cities[cTreeIdx].districts)
    }

    private fun handleRegionSelectionChange(column: Int): List<Int> {
        val changed = mutableListOf<Int>()
        val colCount = columns.size
        if (column == 0 && colCount >= 2) {
            columns[1] = citiesForProvinceIndex(selected[0])
            selected[1] = 0
            changed.add(1)
            if (colCount >= 3) {
                columns[2] = districtsFor(selected[0], 0)
                selected[2] = 0
                changed.add(2)
            }
        } else if (column == 1 && colCount >= 3) {
            columns[2] = districtsFor(selected[0], selected[1])
            selected[2] = 0
            changed.add(2)
        }
        return changed
    }
}

/**
 * WeChat-aligned bottom-sheet native `<picker>` dialog shared by both WebView
 * and Skyline pages on Android through `tree.hostRequest` (`showPicker`,
 * `updatePicker`, `pollPicker`). Mirrors iOS `NativePickerController.swift`.
 */
internal class NativePickerDialog(
    context: Context,
    payload: JSONObject,
    private val onColumnChange: ((column: Int, value: Int) -> Unit)? = null,
    private val onFinish: (JSONObject) -> Unit,
) {

    private val state = NativePickerState(payload)
    private val dialog = Dialog(context)
    private val wheelRow: LinearLayout
    private val pickers = mutableListOf<NumberPicker>()
    private var finished = false
    private var updatingPickers = false

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val density = context.resources.displayMetrics.density
        fun dp(v: Float): Int = (v * density + 0.5f).toInt()

        val sheet = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.WHITE)
                val r = dp(12f).toFloat()
                cornerRadii = floatArrayOf(r, r, r, r, 0f, 0f, 0f, 0f)
            }
        }

        // Header bar (56dp): Cancel | Optional Title | Confirm (#07C160)
        val header = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(56f),
            )
        }

        val cancelBtn = TextView(context).apply {
            text = "取消"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTextColor(Color.argb(140, 0, 0, 0))
            setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { cancel() }
        }
        header.addView(
            cancelBtn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL,
            ),
        )

        if (state.headerText.isNotEmpty()) {
            val titleView = TextView(context).apply {
                text = state.headerText
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                setTypeface(Typeface.DEFAULT_BOLD)
                setTextColor(Color.argb(230, 0, 0, 0))
                gravity = Gravity.CENTER
            }
            header.addView(
                titleView,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER,
                ),
            )
        }

        val confirmBtn = TextView(context).apply {
            text = "确定"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            setTypeface(Typeface.DEFAULT_BOLD)
            setTextColor(Color.rgb(7, 193, 96)) // #07C160
            setPadding(dp(20f), dp(12f), dp(20f), dp(12f))
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            isFocusable = true
            setOnClickListener { confirm() }
        }
        header.addView(
            confirmBtn,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.END or Gravity.CENTER_VERTICAL,
            ),
        )
        sheet.addView(header)

        // Hairline divider
        val divider = View(context).apply {
            setBackgroundColor(Color.argb(20, 0, 0, 0))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(0.5f).coerceAtLeast(1),
            )
        }
        sheet.addView(divider)

        // Wheel columns container (216dp)
        wheelRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(8f), dp(4f), dp(8f), dp(12f))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(216f),
            )
        }
        sheet.addView(wheelRow)

        ViewCompat.setOnApplyWindowInsetsListener(sheet) { view, insets ->
            val navBottom = insets.getInsets(WindowInsetsCompat.Type.navigationBars()).bottom
            view.setPadding(0, 0, 0, navBottom)
            insets
        }

        rebuildPickers(context)

        dialog.setContentView(sheet)
        dialog.setCanceledOnTouchOutside(true)
        dialog.setCancelable(true)
        dialog.setOnCancelListener { cancel() }
        dialog.setOnDismissListener {
            // Ensure cancellation resolves the pending bridge request if dismissed externally.
            if (!finished) {
                finish(JSONObject().put("status", "cancel"))
            }
        }

        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setGravity(Gravity.BOTTOM)
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            setDimAmount(0.5f)
        }
    }

    fun show() {
        dialog.show()
    }

    fun dismiss() {
        if (dialog.isShowing) {
            dialog.dismiss()
        }
    }

    fun applyUpdate(update: JSONObject) {
        if (!state.applyUpdate(update)) return
        if (pickers.size != state.columns.size) {
            rebuildPickers(dialog.context)
            return
        }
        updatingPickers = true
        try {
            for (i in state.columns.indices) {
                bindPickerColumn(pickers[i], state.columns[i], state.selected.getOrElse(i) { 0 })
            }
        } finally {
            updatingPickers = false
        }
    }

    private fun rebuildPickers(context: Context) {
        wheelRow.removeAllViews()
        pickers.clear()
        updatingPickers = true
        try {
            for (colIdx in state.columns.indices) {
                val np = NumberPicker(context).apply {
                    descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    wrapSelectorWheel = false
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        textColor = Color.argb(230, 0, 0, 0)
                        textSize = TypedValue.applyDimension(
                            TypedValue.COMPLEX_UNIT_SP,
                            18f,
                            context.resources.displayMetrics,
                        )
                    }
                    setOnValueChangedListener { _, _, newVal ->
                        if (updatingPickers) return@setOnValueChangedListener
                        val affected = state.selectRow(colIdx, newVal)
                        if (affected.isNotEmpty()) {
                            updatingPickers = true
                            try {
                                for (targetCol in affected) {
                                    if (targetCol in pickers.indices && targetCol in state.columns.indices) {
                                        bindPickerColumn(
                                            pickers[targetCol],
                                            state.columns[targetCol],
                                            state.selected.getOrElse(targetCol) { 0 },
                                        )
                                    }
                                }
                            } finally {
                                updatingPickers = false
                            }
                        }
                        if (state.mode == "multiSelector") {
                            onColumnChange?.invoke(colIdx, state.selected.getOrElse(colIdx) { newVal })
                        }
                    }
                }
                bindPickerColumn(np, state.columns[colIdx], state.selected.getOrElse(colIdx) { 0 })
                val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
                wheelRow.addView(np, lp)
                pickers.add(np)
            }
        } finally {
            updatingPickers = false
        }
    }

    private fun bindPickerColumn(picker: NumberPicker, labels: List<String>, selectedIndex: Int) {
        val display = if (labels.isEmpty()) arrayOf("") else labels.toTypedArray()
        picker.displayedValues = null
        picker.minValue = 0
        picker.maxValue = (display.size - 1).coerceAtLeast(0)
        picker.displayedValues = display
        picker.value = selectedIndex.coerceIn(0, picker.maxValue)
    }

    private fun confirm() {
        for (i in pickers.indices) {
            if (i in state.selected.indices) {
                state.selectRow(i, pickers[i].value)
            }
        }
        finish(state.buildConfirmResult())
    }

    private fun cancel() {
        finish(JSONObject().put("status", "cancel"))
    }

    private fun finish(result: JSONObject) {
        if (finished) return
        finished = true
        runCatching {
            if (dialog.isShowing) dialog.dismiss()
        }
        onFinish(result)
    }
}
