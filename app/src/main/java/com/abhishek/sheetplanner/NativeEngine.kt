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

    fun clampZoomSafe(zoom: Float): Float = zoom.coerceIn(0.4f, 3.0f)

    fun clampIndexSafe(value: Int, minVal: Int, maxVal: Int): Int =
        value.coerceIn(minVal, maxVal)

    fun findRowForYSafe(prefixSums: FloatArray, rowCount: Int, y: Float): Int {
        if (rowCount <= 0 || prefixSums.size < rowCount + 1) return 0
        if (y <= prefixSums[0]) return 0
        if (y >= prefixSums[rowCount]) return rowCount - 1
        // Avoid JNI overhead for typical sheet sizes; jump to C++ NDK only for huge grids
        if (loaded && rowCount > 300) {
            return findRowForY(prefixSums, rowCount, y)
        }
        var lo = 0
        var hi = rowCount - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (prefixSums[mid] <= y && y < prefixSums[mid + 1]) return mid
            if (y < prefixSums[mid]) hi = mid - 1 else lo = mid + 1
        }
        return (rowCount - 1).coerceAtLeast(0)
    }

    @Suppress("unused")
    private external fun clampZoom(zoom: Float): Float
    @Suppress("unused")
    private external fun clampIndex(value: Int, minVal: Int, maxVal: Int): Int
    private external fun findRowForY(prefixSums: FloatArray, rowCount: Int, y: Float): Int
}
