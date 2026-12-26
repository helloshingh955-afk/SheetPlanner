package com.abhishek.sheetplanner

object NativeEngine {
    init {
        System.loadLibrary("sheetnative")
    }

    external fun clampZoom(zoom: Float): Float
    external fun containsIgnoreCase(haystack: String, needle: String): Boolean
}
