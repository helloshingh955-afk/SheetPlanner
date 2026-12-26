package com.abhishek.sheetplanner

import android.content.Context
import android.graphics.Color
import android.os.Environment
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class PlannerStore(private val context: Context) {
    val daysBefore = 30
    val daysAfter = 60
    val dateKeys = ArrayList<String>(daysBefore + daysAfter + 1)
    val dateTop = ArrayList<String>(daysBefore + daysAfter + 1)
    val dateBot = ArrayList<String>(daysBefore + daysAfter + 1)
    val todayIndex = daysBefore

    var rowCount = 14
    var fontSizeSp = 14f
    var zoomScale = 1.0f
    var activeBold = false
    var activeInk = Color.parseColor("#111111")
    var activeBoxColor = Color.parseColor("#D4EDDA")
    var searchQuery = ""

    val cellText = HashMap<String, String>()
    val cellBg = HashMap<String, Int>()
    val cellInk = HashMap<String, Int>()
    val cellBold = HashMap<String, Boolean>()

    init {
        val cal = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.DAY_OF_YEAR, -daysBefore)
        }
        val keyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayFmt = SimpleDateFormat("EEE", Locale.US)
        val dFmt = SimpleDateFormat("d MMM", Locale.US)
        for (i in 0..(daysBefore + daysAfter)) {
            dateKeys.add(keyFmt.format(cal.time))
            dateTop.add(dayFmt.format(cal.time))
            dateBot.add(dFmt.format(cal.time))
            cal.add(Calendar.DAY_OF_YEAR, 1)
        }
        load()
    }

    fun keyFor(col: Int, row: Int): String =
        if (col < 0) "t_$row" else "${dateKeys[col]}_$row"

    fun save(writeDownloads: Boolean): String {
        val root = JSONObject().apply {
            put("rows", rowCount)
            put("font", fontSizeSp.toDouble())
            put("zoom", zoomScale.toDouble())
            put("bold", activeBold)
            put("ink", activeInk)
            put("box", activeBoxColor)
            put("text", JSONObject().apply { cellText.forEach { (k, v) -> if (v.isNotEmpty()) put(k, v) } })
            put("bg", JSONObject().apply { cellBg.forEach { (k, v) -> put(k, v) } })
            put("inkMap", JSONObject().apply { cellInk.forEach { (k, v) -> put(k, v) } })
            put("boldMap", JSONObject().apply { cellBold.forEach { (k, v) -> if (v) put(k, true) } })
        }
        val json = root.toString()
        try {
            File(context.filesDir, "SheetPlanner_daily_backup.json").writeText(json)
        } catch (_: Throwable) {}

        if (writeDownloads) {
            try {
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dl != null && (dl.exists() || dl.mkdirs())) {
                    File(dl, "SheetPlanner_daily_backup.json").writeText(json)
                }
            } catch (_: Throwable) {}
        }
        return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    }

    private fun load() {
        try {
            val local = File(context.filesDir, "SheetPlanner_daily_backup.json")
            val dl = try {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SheetPlanner_daily_backup.json")
            } catch (_: Throwable) { null }
            val file = when {
                local.exists() -> local
                dl != null && dl.exists() -> dl
                else -> return
            }
            val root = JSONObject(file.readText())
            rowCount = root.optInt("rows", 14).coerceAtLeast(14)
            fontSizeSp = root.optDouble("font", 14.0).toFloat()
            zoomScale = NativeEngine.clampZoomSafe(root.optDouble("zoom", 1.0).toFloat())
            activeBold = root.optBoolean("bold", false)
            activeInk = root.optInt("ink", Color.parseColor("#111111"))
            activeBoxColor = root.optInt("box", Color.parseColor("#D4EDDA"))

            root.optJSONObject("text")?.let { o -> o.keys().forEach { k -> cellText[k] = o.optString(k) } }
            root.optJSONObject("bg")?.let { o -> o.keys().forEach { k -> cellBg[k] = o.optInt(k) } }
            root.optJSONObject("inkMap")?.let { o -> o.keys().forEach { k -> cellInk[k] = o.optInt(k) } }
            root.optJSONObject("boldMap")?.let { o -> o.keys().forEach { k -> cellBold[k] = o.optBoolean(k) } }
        } catch (_: Throwable) {}
    }
}
