package com.abhishek.sheetplanner

object NativeEngine {
    private var loaded = false

    init {
        loaded = try {
            System.loadLibrary("sheetnative")
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun clampZoomSafe(zoom: Float): Float =
        if (loaded) clampZoom(zoom) else zoom.coerceIn(0.4f, 3.0f)

    fun clampIndexSafe(value: Int, minVal: Int, maxVal: Int): Int =
        if (loaded) clampIndex(value, minVal, maxVal) else value.coerceIn(minVal, maxVal)

    fun containsIgnoreCaseSafe(haystack: String, needle: String): Boolean =
        if (loaded) containsIgnoreCase(haystack, needle)
        else needle.isNotEmpty() && haystack.contains(needle, ignoreCase = true)

    private external fun clampZoom(zoom: Float): Float
    private external fun clampIndex(value: Int, minVal: Int, maxVal: Int): Int
    private external fun containsIgnoreCase(haystack: String, needle: String): Boolean
}
