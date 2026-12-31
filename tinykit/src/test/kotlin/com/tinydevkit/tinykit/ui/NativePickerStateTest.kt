package com.tinydevkit.tinykit.ui

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NativePickerStateTest {

    @Test
    fun selectorAndRangeKeyConfirmStringIndex() {
        val state = NativePickerState(
            JSONObject()
                .put("mode", "selector")
                .put("rangeKey", "name")
                .put(
                    "range",
                    JSONArray()
                        .put(JSONObject().put("id", 1).put("name", "WebView 渲染"))
                        .put(JSONObject().put("id", 2).put("name", "Skyline 渲染"))
                        .put(JSONObject().put("id", 3).put("name", "双模式对拍")),
                )
                .put("value", 0),
        )
        assertEquals(listOf("WebView 渲染", "Skyline 渲染", "双模式对拍"), state.columns[0])
        state.selectRow(0, 2)
        val res = state.buildConfirmResult()
        assertEquals("ok", res.getString("status"))
        assertEquals("2", res.getString("value"))
    }

    @Test
    fun multiSelectorSupportsLiveApplyUpdate() {
        val state = NativePickerState(
            JSONObject()
                .put("mode", "multiSelector")
                .put(
                    "range",
                    JSONArray()
                        .put(JSONArray(listOf("A", "B")))
                        .put(JSONArray(listOf("A1", "A2"))),
                )
                .put("value", JSONArray(listOf(0, 1))),
        )
        assertEquals(listOf(0, 1), state.selected)
        state.selectRow(0, 1)
        state.applyUpdate(
            JSONObject()
                .put("mode", "multiSelector")
                .put(
                    "range",
                    JSONArray()
                        .put(JSONArray(listOf("A", "B")))
                        .put(JSONArray(listOf("B1", "B2", "B3"))),
                )
                .put("value", JSONArray(listOf(1, 2))),
        )
        assertEquals(listOf("B1", "B2", "B3"), state.columns[1])
        val res = state.buildConfirmResult()
        assertEquals("ok", res.getString("status"))
        val arr = res.getJSONArray("value")
        assertEquals(1, arr.getInt(0))
        assertEquals(2, arr.getInt(1))
    }

    @Test
    fun timeClampsToStartAndEndBounds() {
        val state = NativePickerState(
            JSONObject()
                .put("mode", "time")
                .put("start", "09:30")
                .put("end", "18:15")
                .put("value", "12:01"),
        )
        assertEquals("12:01", state.buildConfirmResult().getString("value"))
        // Selecting 09:10 clamps minute up to 30
        state.selectRow(0, 0) // 09时
        val affected = state.selectRow(1, 10)
        assertEquals("09:30", state.buildConfirmResult().getString("value"))
        assertTrue(affected.isEmpty() || 1 in affected)
    }

    @Test
    fun dateHandlesLeapYearDaysAndFields() {
        val state = NativePickerState(
            JSONObject()
                .put("mode", "date")
                .put("start", "2024-01-01")
                .put("end", "2028-12-31")
                .put("value", "2024-02-29"),
        )
        assertEquals(29, state.columns[2].size)
        assertEquals("2024-02-29", state.buildConfirmResult().getString("value"))

        // Switch year 2024 -> 2025 (non-leap year): Feb days shrink to 28 and clamp day!
        val changed = state.selectRow(0, 1)
        assertTrue(2 in changed)
        assertEquals(28, state.columns[2].size)
        assertEquals("2025-02-28", state.buildConfirmResult().getString("value"))

        // fields="month" produces yyyy-MM
        val monthOnly = NativePickerState(
            JSONObject()
                .put("mode", "date")
                .put("fields", "month")
                .put("start", "2020-01")
                .put("end", "2030-12")
                .put("value", "2026-09"),
        )
        assertEquals(2, monthOnly.columns.size)
        assertEquals("2026-09", monthOnly.buildConfirmResult().getString("value"))
    }

    @Test
    fun regionCascadesProvinceCityDistrict() {
        val state = NativePickerState(
            JSONObject()
                .put("mode", "region")
                .put("value", JSONArray(listOf("广东省", "深圳市", "南山区"))),
        )
        val initial = state.buildConfirmResult().getJSONArray("value")
        assertEquals("广东省", initial.getString(0))
        assertEquals("深圳市", initial.getString(1))
        assertEquals("南山区", initial.getString(2))

        // Switch province -> 浙江省 (index 3): cascades city to 杭州市, district to 上城区
        val changed = state.selectRow(0, 3)
        assertEquals(listOf(1, 2), changed)
        val updated = state.buildConfirmResult().getJSONArray("value")
        assertEquals("浙江省", updated.getString(0))
        assertEquals("杭州市", updated.getString(1))
        assertEquals("上城区", updated.getString(2))
    }
}
