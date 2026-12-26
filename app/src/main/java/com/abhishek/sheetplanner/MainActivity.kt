package com.abhishek.sheetplanner

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val REQ_EXPORT_SAF = 1001
        private const val REQ_IMPORT_SAF = 1002
        private const val REQ_EXPORT_PNG = 1003
    }

    private lateinit var store: PlannerStore
    private lateinit var gridView: PlannerGridView
    private lateinit var searchBox: EditText
    private lateinit var searchStrip: LinearLayout
    private lateinit var matchCountTv: TextView
    private lateinit var stampBtn: Button
    private lateinit var lockBtn: Button
    private lateinit var undoBtn: Button
    private lateinit var redoBtn: Button
    private lateinit var boldBtn: Button
    private lateinit var backupTv: TextView

    private val boxViews = ArrayList<Pair<Int, View>>()
    private val inkDots = ArrayList<View>()
    private val fontBtns = ArrayList<Pair<Float, Button>>()

    private val handler = Handler(Looper.getMainLooper())
    private val safExecutor = Executors.newSingleThreadExecutor()
    private var pendingPngStartCol = 0

    private val saveTask = Runnable {
        store.saveAsync(writeDownloads = false) { status ->
            updateStatusText(status)
        }
    }
    private val searchTask = Runnable {
        store.rebuildSearchIndex(resetIndex = true)
        updateSearchStrip()
        gridView.jumpToMatch(store.currentMatch())
    }

    private val boxPalette = intArrayOf(
        PlannerStore.COLOR_GREEN,
        PlannerStore.COLOR_RED,
        PlannerStore.COLOR_YELLOW,
        PlannerStore.COLOR_WHITE
    )

    private val inks = intArrayOf(
        Color.parseColor("#111111"),
        Color.parseColor("#0F2942"),
        Color.parseColor("#14532D"),
        Color.parseColor("#7F1D1D"),
        Color.parseColor("#4C1D95")
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PlannerStore(this)
        gridView = PlannerGridView(
            context = this,
            store = store,
            onStateChanged = {
                updateUndoRedoUI()
                scheduleSave()
            },
            onCellLongPress = { col, row -> showCellMenu(col, row) },
            onDateHeaderLongPress = { col -> showDateHeaderMenu(col) },
            onTimeHeaderLongPress = { showTimeHeaderMenu() },
            onSearchUpdated = { updateSearchStrip() }
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        root.addView(buildTopBar())
        root.addView(buildSearchStrip())
        root.addView(gridView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildBottomBar())
        setContentView(root)

        syncAllUI()
        updateStatusText("Ready")
        root.post { gridView.jumpToTodayInstant() }
    }

    override fun onResume() {
        super.onResume()
        if (store.refreshTodayIfDateChanged()) {
            gridView.refreshAll(false)
            updateSearchStrip()
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(saveTask)
        gridView.commitPendingEdit()
        gridView.hideEditor()
        store.saveAsync(writeDownloads = true) { status ->
            updateStatusText(status)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        safExecutor.shutdown()
        store.shutdown()
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveTask)
        handler.postDelayed(saveTask, 320)
    }

    private fun updateStatusText(base: String) {
        val prefix = if (store.dayCutoffHour > 0) "${store.dayCutoffHour}AM | " else ""
        backupTv.text = "$prefix$base"
    }

    private fun showDatePickerJump() {
        val c = DateMath.civilFromDays(store.todayEpochDay)
        DatePickerDialog(this, { _, y, m, d ->
            val targetEpoch = DateMath.daysFromCivil(y, m + 1, d)
            gridView.jumpToEpochDay(targetEpoch)
        }, c[0], c[1] - 1, c[2]).show()
    }

    private fun showRevisionPushDialog(col: Int, row: Int) {
        val options = arrayOf(
            "+1 day",
            "+3 days",
            "+7 days",
            "+15 days",
            "+30 days",
            "All (+1, +3, +7, +15, +30)"
        )
        AlertDialog.Builder(this)
            .setTitle("Push Revision (Yellow Pending)")
            .setItems(options) { _, which ->
                val offsets = when (which) {
                    0 -> intArrayOf(1)
                    1 -> intArrayOf(3)
                    2 -> intArrayOf(7)
                    3 -> intArrayOf(15)
                    4 -> intArrayOf(30)
                    else -> intArrayOf(1, 3, 7, 15, 30)
                }
                val n = store.pushRevision(col, row, offsets)
                if (n > 0) {
                    gridView.refreshAll(true)
                    updateUndoRedoUI()
                    scheduleSave()
                    toast("Pushed to $n revision date(s)")
                } else {
                    toast("Cell mein pehle task likhein")
                }
            }
            .show()
    }

    private fun showCellMenu(col: Int, row: Int) {
        if (store.readOnlyLock) {
            toast("Sheet locked hai — Lock OFF karein")
            return
        }
        val key = store.keyFor(col, row)
        val options = if (col == PlannerStore.TIME_COL) {
            arrayOf(
                "Copy Cell",
                "Paste Cell",
                "Clear Cell",
                "Insert Row Above",
                "Move Row Up",
                "Move Row Down",
                "Delete Row (Trash)"
            )
        } else {
            arrayOf(
                "Copy Cell",
                "Paste Cell",
                "Push Revision (+1/+3/+7/+15/+30d)",
                "Clear Cell"
            )
        }

        AlertDialog.Builder(this)
            .setItems(options) { _, which ->
                if (col == PlannerStore.TIME_COL) {
                    when (which) {
                        0 -> copyCellAction(key)
                        1 -> pasteCellAction(key)
                        2 -> clearCellAction(key)
                        3 -> {
                            store.insertRowAbove(row)
                            gridView.refreshAll(true)
                            updateUndoRedoUI()
                            scheduleSave()
                        }
                        4 -> {
                            if (store.moveRow(row, -1)) {
                                gridView.refreshAll(true)
                                updateUndoRedoUI()
                                scheduleSave()
                            } else toast("Upar koi row nahi hai")
                        }
                        5 -> {
                            if (store.moveRow(row, 1)) {
                                gridView.refreshAll(true)
                                updateUndoRedoUI()
                                scheduleSave()
                            } else toast("Niche koi row nahi hai")
                        }
                        6 -> {
                            if (store.deleteRow(row)) {
                                gridView.refreshAll(true)
                                updateUndoRedoUI()
                                scheduleSave()
                                toast("Row Recycle Bin mein gaya")
                            } else toast("Kam se kam 1 row zaroori hai")
                        }
                    }
                } else {
                    when (which) {
                        0 -> copyCellAction(key)
                        1 -> pasteCellAction(key)
                        2 -> showRevisionPushDialog(col, row)
                        3 -> clearCellAction(key)
                    }
                }
            }
            .show()
    }

    private fun copyCellAction(key: String) {
        val snap = store.getCellSnapshot(key)
        store.copiedCell = snap
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("SheetCell", snap.text))
        toast("Copied")
    }

    private fun pasteCellAction(key: String) {
        val snap = store.copiedCell
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipTxt = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (snap != null && (clipTxt == null || clipTxt == snap.text)) {
            store.setCellSnapshot(key, snap, pushUndo = true)
            gridView.refreshAll(true)
            updateUndoRedoUI()
            scheduleSave()
        } else if (!clipTxt.isNullOrEmpty()) {
            val updated = store.getCellSnapshot(key).copy(text = clipTxt)
            store.setCellSnapshot(key, updated, pushUndo = true)
            gridView.refreshAll(true)
            updateUndoRedoUI()
            scheduleSave()
        } else {
            toast("Clipboard khali hai")
        }
    }

    private fun clearCellAction(key: String) {
        store.setCellSnapshot(key, CellSnapshot(), pushUndo = true)
        gridView.refreshAll(true)
        updateUndoRedoUI()
        scheduleSave()
    }

    private fun showDateHeaderMenu(colOffset: Int) {
        val label = DateMath.shortDate(store.todayEpochDay + colOffset)
        val pasteLabel = if (!store.copiedDay.isNullOrEmpty()) "Paste Day (${store.copiedDayLabel})" else "Paste Day"
        val items = if (store.readOnlyLock) {
            arrayOf("Copy Full Day", "Export Week PNG (from here)", "Jump to Date...")
        } else {
            arrayOf(
                "Copy Full Day",
                pasteLabel,
                "Copy Day → Tomorrow",
                "Copy Pending (Red/Yellow) → Tomorrow",
                "Move Pending (Red/Yellow) → Tomorrow",
                "Clear Full Day (Trash)",
                "Export Week PNG (from here)",
                "Jump to Date..."
            )
        }
        AlertDialog.Builder(this)
            .setTitle(label)
            .setItems(items) { _, which ->
                if (store.readOnlyLock) {
                    when (which) {
                        0 -> {
                            val n = store.copyFullDay(colOffset)
                            toast(if (n > 0) "$n cells copied" else "Yeh din khali hai")
                        }
                        1 -> launchExportPngSaf(colOffset)
                        2 -> showDatePickerJump()
                    }
                    return@setItems
                }
                when (which) {
                    0 -> {
                        val n = store.copyFullDay(colOffset)
                        toast(if (n > 0) "$n cells copied" else "Yeh din khali hai")
                    }
                    1 -> {
                        if (store.pasteDay(colOffset)) {
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            toast("Day pasted")
                        } else toast("Pehle kisi din ko copy karein")
                    }
                    2 -> {
                        val n = store.copyFullDay(colOffset)
                        if (n > 0 && store.pasteDay(colOffset + 1)) {
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            toast("Copied to tomorrow")
                        } else toast("Yeh din khali hai")
                    }
                    3 -> {
                        val n = store.carryPendingToTomorrow(colOffset, move = false)
                        if (n > 0) {
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            toast("$n pending copied → tomorrow")
                        } else toast("Koi Red/Yellow pending nahi mila")
                    }
                    4 -> {
                        val n = store.carryPendingToTomorrow(colOffset, move = true)
                        if (n > 0) {
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            toast("$n pending moved → tomorrow")
                        } else toast("Koi Red/Yellow pending nahi mila")
                    }
                    5 -> {
                        if (store.clearFullDay(colOffset)) {
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            toast("Day Recycle Bin mein gaya")
                        } else toast("Pehle se khali hai")
                    }
                    6 -> launchExportPngSaf(colOffset)
                    7 -> showDatePickerJump()
                }
            }
            .show()
    }

    private fun showTimeHeaderMenu() {
        val items = arrayOf(
            "Save Time Template",
            "Apply Time Template (${store.timeTemplate.size})",
            "Jump to Date...",
            "Reset Zoom (1.0x)"
        )
        AlertDialog.Builder(this)
            .setTitle("Time & Sheet")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> {
                        val n = store.saveTimeColumnAsTemplate()
                        scheduleSave()
                        toast("Template saved ($n rows)")
                    }
                    1 -> {
                        if (store.readOnlyLock) {
                            toast("Lock OFF karein")
                        } else if (store.applyTimeTemplate()) {
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            toast("Template applied")
                        } else toast("Pehle Time Template save karein")
                    }
                    2 -> showDatePickerJump()
                    3 -> gridView.resetZoomAnchored(gridView.width * 0.5f, gridView.height * 0.5f)
                }
            }
            .show()
    }

    private fun showProgressDialog() {
        val rep = store.computeProgressReport()
        val msg = buildString {
            append("TODAY (${DateMath.shortDate(store.todayEpochDay)})\n")
            append("Green: ${rep.today.green} | Red: ${rep.today.red} | Yellow: ${rep.today.yellow} | Done: ${rep.today.percent}%\n\n")
            append("LAST 7 DAYS\n")
            append("Green: ${rep.last7.green} | Red: ${rep.last7.red} | Yellow: ${rep.last7.yellow} | Done: ${rep.last7.percent}%\n\n")
            append("LAST 30 DAYS\n")
            append("Green: ${rep.last30.green} | Red: ${rep.last30.red} | Yellow: ${rep.last30.yellow} | Done: ${rep.last30.percent}%\n\n")
            append("STREAKS\n")
            append("Active Green Streak: ${rep.greenStreak} day(s)\n")
            append("All-Green Days Streak: ${rep.perfectStreak} day(s)")
        }
        AlertDialog.Builder(this)
            .setTitle("Progress Report")
            .setMessage(msg)
            .setPositiveButton("OK", null)
            .show()
    }

    private fun showCutoffDialog() {
        val hours = intArrayOf(0, 4, 5, 6)
        val labels = arrayOf("12:00 AM (Standard)", "4:00 AM (Late night)", "5:00 AM (Nutan style)", "6:00 AM")
        val checked = hours.indexOf(store.dayCutoffHour).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Day Start Cutoff")
            .setSingleChoiceItems(labels, checked) { dlg, which ->
                store.setDayCutoff(hours[which])
                updateStatusText("Cutoff set")
                gridView.refreshAll(true)
                scheduleSave()
                dlg.dismiss()
                toast("Today cutoff: ${labels[which]}")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showFontAndWidthDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18f), dp(12f), dp(18f), dp(6f))
        }
        val fontTv = TextView(this).apply {
            text = "Font Size: ${store.fontSizeSp.toInt()} sp"
            typeface = Typeface.MONOSPACE
            setTextColor(Color.BLACK)
        }
        val fontBar = SeekBar(this).apply {
            max = 12 // 10..22
            progress = (store.fontSizeSp.toInt() - 10).coerceIn(0, 12)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val sz = (10 + progress).toFloat()
                    store.fontSizeSp = sz
                    fontTv.text = "Font Size: ${sz.toInt()} sp"
                    updateFontUI()
                    gridView.refreshAll()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) { scheduleSave() }
            })
        }
        val widthTv = TextView(this).apply {
            text = "Column Width: ${(store.colWidthScale * 100).toInt()}%"
            typeface = Typeface.MONOSPACE
            setTextColor(Color.BLACK)
            setPadding(0, dp(12f), 0, 0)
        }
        val widthBar = SeekBar(this).apply {
            max = 130 // 70%..200%
            progress = ((store.colWidthScale - 0.7f) * 100f).toInt().coerceIn(0, 130)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    val scale = (70 + progress) / 100f
                    store.colWidthScale = scale
                    widthTv.text = "Column Width: ${(scale * 100).toInt()}%"
                    gridView.refreshAll()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) { scheduleSave() }
            })
        }
        container.addView(fontTv)
        container.addView(fontBar)
        container.addView(widthTv)
        container.addView(widthBar)

        AlertDialog.Builder(this)
            .setTitle("Font & Column Width")
            .setView(container)
            .setNeutralButton("Reset 100%") { _, _ ->
                store.fontSizeSp = 14f
                store.colWidthScale = 1.0f
                updateFontUI()
                gridView.refreshAll()
                scheduleSave()
            }
            .setPositiveButton("Done", null)
            .show()
    }

    private fun showRecycleBinDialog() {
        if (store.trash.isEmpty()) {
            toast("Recycle Bin khali hai (30-day retention)")
            return
        }
        val labels = store.trash.map { tr ->
            val daysAgo = ((System.currentTimeMillis() - tr.deletedAt) / 86400000L).toInt()
            val age = if (daysAgo == 0) "today" else "${daysAgo}d ago"
            "[${tr.type.uppercase()}] ${tr.label} ($age)"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Recycle Bin (${store.trash.size})")
            .setItems(labels) { _, which ->
                val entry = store.trash.getOrNull(which) ?: return@setItems
                AlertDialog.Builder(this)
                    .setTitle(entry.label)
                    .setItems(arrayOf("Restore", "Delete Permanently")) { _, act ->
                        if (act == 0) {
                            val msg = store.restoreTrashEntry(entry.id)
                            gridView.refreshAll(true)
                            updateUndoRedoUI()
                            scheduleSave()
                            toast(msg ?: "Restore failed")
                        } else {
                            store.deleteTrashEntry(entry.id)
                            scheduleSave()
                            toast("Deleted permanently")
                        }
                    }
                    .show()
            }
            .setNeutralButton("Empty Bin") { _, _ ->
                store.emptyTrash()
                scheduleSave()
                toast("Recycle Bin cleared")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun showToolsMenu() {
        gridView.commitPendingEdit()
        val items = arrayOf(
            "Progress Report & Streak",
            "Carry Today Pending → Tomorrow (Copy)",
            "Font Size & Column Width...",
            "Day Start Cutoff (${if (store.dayCutoffHour == 0) "12 AM" else "${store.dayCutoffHour} AM"})",
            "Recycle Bin (${store.trash.size})",
            "Export Week as PNG",
            "Quick Restore (Daily / .bak)",
            "Restore Sunday Weekly Backup",
            "Export Backup JSON (SAF)",
            "Import Backup JSON (SAF)",
            "Reset Zoom (1.0x)"
        )
        AlertDialog.Builder(this)
            .setTitle("Tools & Backup")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> showProgressDialog()
                    1 -> {
                        if (store.readOnlyLock) toast("Lock OFF karein")
                        else {
                            val n = store.carryPendingToTomorrow(0, move = false)
                            if (n > 0) {
                                gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                                toast("$n pending copied → tomorrow")
                            } else toast("Today mein koi Red/Yellow box nahi")
                        }
                    }
                    2 -> showFontAndWidthDialog()
                    3 -> showCutoffDialog()
                    4 -> showRecycleBinDialog()
                    5 -> launchExportPngSaf(gridView.currentLeftColOffset())
                    6 -> {
                        if (store.quickRestore(preferSunday = false)) {
                            syncAllUI(); gridView.refreshAll(true)
                            toast("Daily backup restored")
                        } else toast("Backup file nahi mili")
                    }
                    7 -> {
                        if (store.quickRestore(preferSunday = true)) {
                            syncAllUI(); gridView.refreshAll(true)
                            toast("Sunday backup restored")
                        } else toast("Sunday backup abhi available nahi")
                    }
                    8 -> launchExportSaf()
                    9 -> launchImportSaf()
                    10 -> gridView.resetZoomAnchored(gridView.width * 0.5f, gridView.height * 0.5f)
                }
            }
            .show()
    }

    private fun launchExportSaf() {
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, "SheetPlanner_${DateMath.epochDayToKey(store.todayEpochDay)}.json")
            }
            startActivityForResult(intent, REQ_EXPORT_SAF)
        } catch (_: Throwable) {
            toast("File picker available nahi hai")
        }
    }

    private fun launchImportSaf() {
        try {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            startActivityForResult(intent, REQ_IMPORT_SAF)
        } catch (_: Throwable) {
            toast("File picker available nahi hai")
        }
    }

    private fun launchExportPngSaf(startCol: Int) {
        pendingPngStartCol = startCol
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "image/png"
                putExtra(Intent.EXTRA_TITLE, "SheetWeek_${DateMath.epochDayToKey(store.todayEpochDay + startCol)}.png")
            }
            startActivityForResult(intent, REQ_EXPORT_PNG)
        } catch (_: Throwable) {
            toast("File picker available nahi hai")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return

        when (requestCode) {
            REQ_EXPORT_SAF -> {
                val json = store.buildJsonString()
                safExecutor.execute {
                    val ok = try {
                        contentResolver.openOutputStream(uri)?.use { os ->
                            os.write(json.toByteArray(Charsets.UTF_8))
                            os.flush()
                        }
                        true
                    } catch (_: Throwable) { false }
                    handler.post { toast(if (ok) "Backup exported" else "Export failed") }
                }
            }
            REQ_IMPORT_SAF -> {
                safExecutor.execute {
                    val content = try {
                        contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                    } catch (_: Throwable) { null }
                    handler.post {
                        if (!content.isNullOrEmpty() && store.importFromJson(content)) {
                            syncAllUI(); gridView.refreshAll(true); scheduleSave()
                            toast("Backup imported")
                        } else toast("Invalid backup file")
                    }
                }
            }
            REQ_EXPORT_PNG -> {
                val bmp = gridView.renderWeekBitmap(pendingPngStartCol)
                if (bmp == null) {
                    toast("PNG render failed")
                    return
                }
                safExecutor.execute {
                    val ok = try {
                        contentResolver.openOutputStream(uri)?.use { os ->
                            bmp.compress(Bitmap.CompressFormat.PNG, 95, os)
                            os.flush()
                        }
                        true
                    } catch (_: Throwable) { false }
                    finally { try { bmp.recycle() } catch (_: Throwable) {} }
                    handler.post { toast(if (ok) "Week PNG exported" else "PNG save failed") }
                }
            }
        }
    }

    private fun syncAllUI() {
        updateFontUI()
        updateBoldUI()
        updateInkUI()
        updateColorBoxUI()
        updateStampUI()
        updateLockUI()
        updateUndoRedoUI()
        updateSearchStrip()
    }

    private fun updateSearchStrip() {
        if (store.searchQuery.isEmpty()) {
            searchStrip.visibility = View.GONE
            return
        }
        searchStrip.visibility = View.VISIBLE
        val count = store.searchMatches.size
        matchCountTv.text = if (count == 0) "No match" else "${store.currentMatchIdx + 1}/$count"
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun cmPx(cm: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, cm * 10f, resources.displayMetrics).toInt()

    private fun shape(bg: Int, stroke: Int, w: Int = 2, r: Float = 4f): GradientDrawable =
        GradientDrawable().apply {
            setColor(bg)
            setStroke(w, stroke)
            cornerRadius = r
        }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun buildTopBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#ECECEC"))
        setPadding(dp(4f), dp(5f), dp(4f), dp(5f))

        val todayBtn = Button(this@MainActivity).apply {
            text = "Today"
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
            background = shape(Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), 3)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
            setPadding(dp(6f), 0, dp(6f), 0)
            setOnClickListener { gridView.smoothScrollToToday() }
            setOnLongClickListener { showDatePickerJump(); true }
        }
        addView(todayBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply { rightMargin = dp(3f) })

        searchBox = EditText(this@MainActivity).apply {
            hint = "Search..."
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            background = shape(Color.WHITE, Color.parseColor("#444444"), 3)
            setPadding(dp(6f), 0, dp(6f), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    store.searchQuery = s?.toString()?.trim() ?: ""
                    handler.removeCallbacks(searchTask)
                    if (store.searchQuery.isEmpty()) {
                        store.rebuildSearchIndex(resetIndex = true)
                        updateSearchStrip()
                        gridView.invalidate()
                    } else {
                        handler.postDelayed(searchTask, 180)
                    }
                }
            })
        }
        addView(searchBox, LinearLayout.LayoutParams(0, dp(34f), 1f).apply { rightMargin = dp(3f) })

        addView(Button(this@MainActivity).apply {
            text = "Go"
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            background = shape(Color.parseColor("#E2E8F0"), Color.parseColor("#334155"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
            setPadding(dp(5f), 0, dp(5f), 0)
            setOnClickListener { showDatePickerJump() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply { rightMargin = dp(3f) })

        fun zoomBtn(lbl: String, delta: Float) = Button(this@MainActivity).apply {
            text = lbl
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.BLACK)
            background = shape(Color.WHITE, Color.parseColor("#444444"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
            setPadding(0, 0, 0, 0)
            setOnClickListener { gridView.zoomByDelta(delta) }
        }
        addView(zoomBtn("-", -0.2f), LinearLayout.LayoutParams(dp(25f), dp(34f)).apply { rightMargin = dp(2f) })
        addView(zoomBtn("+", 0.2f), LinearLayout.LayoutParams(dp(25f), dp(34f)).apply { rightMargin = dp(3f) })

        listOf(12f to "S", 14f to "M", 16f to "L").forEach { (sz, lbl) ->
            val b = Button(this@MainActivity).apply {
                text = lbl
                textSize = 10.5f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    store.fontSizeSp = sz
                    updateFontUI()
                    gridView.refreshAll()
                    scheduleSave()
                }
            }
            fontBtns.add(sz to b)
            addView(b, LinearLayout.LayoutParams(dp(24f), dp(34f)).apply { rightMargin = dp(2f) })
        }
    }

    private fun buildSearchStrip(): View {
        searchStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#FEF3C7"))
            setPadding(dp(8f), dp(3f), dp(8f), dp(3f))
        }
        matchCountTv = TextView(this).apply {
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#78350F"))
        }
        searchStrip.addView(matchCountTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        fun navBtn(lbl: String, onClick: () -> Unit) = Button(this).apply {
            text = lbl
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#78350F"))
            background = shape(Color.WHITE, Color.parseColor("#B45309"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(26f); minimumHeight = dp(26f)
            setPadding(dp(9f), 0, dp(9f), 0)
            setOnClickListener { onClick() }
        }
        searchStrip.addView(navBtn("<") {
            val m = store.prevMatch(); updateSearchStrip(); gridView.jumpToMatch(m)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26f)).apply { rightMargin = dp(4f) })

        searchStrip.addView(navBtn(">") {
            val m = store.nextMatch(); updateSearchStrip(); gridView.jumpToMatch(m)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26f)).apply { rightMargin = dp(4f) })

        searchStrip.addView(navBtn("X") { searchBox.setText("") },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26f)))
        return searchStrip
    }

    private fun buildBottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#ECECEC"))
        setPadding(dp(5f), dp(5f), dp(5f), dp(5f))

        val r1 = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val boxSz = cmPx(0.5f)
        for (col in boxPalette) {
            val v = View(this@MainActivity).apply {
                setOnClickListener {
                    gridView.applyBoxColorToActive(col)
                    updateColorBoxUI()
                }
            }
            boxViews.add(col to v)
            r1.addView(v, LinearLayout.LayoutParams(boxSz, boxSz).apply { rightMargin = dp(4f) })
        }

        stampBtn = Button(this@MainActivity).apply {
            text = "Stmp"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(31f); minimumHeight = dp(31f)
            setPadding(dp(5f), 0, dp(5f), 0)
            setOnClickListener {
                if (store.readOnlyLock) { toast("Lock OFF karein"); return@setOnClickListener }
                store.stampMode = !store.stampMode
                if (store.stampMode) gridView.hideEditor()
                updateStampUI()
                toast(if (store.stampMode) "Stamp ON: tap cells to color" else "Stamp OFF")
            }
        }
        r1.addView(stampBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)).apply { leftMargin = dp(1f); rightMargin = dp(3f) })

        lockBtn = Button(this@MainActivity).apply {
            text = "Unlock"
            textSize = 9.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(31f); minimumHeight = dp(31f)
            setPadding(dp(5f), 0, dp(5f), 0)
            setOnClickListener {
                store.readOnlyLock = !store.readOnlyLock
                if (store.readOnlyLock) {
                    store.stampMode = false
                    gridView.hideEditor()
                }
                updateLockUI()
                updateStampUI()
                scheduleSave()
                toast(if (store.readOnlyLock) "Read-Only Lock ON" else "Editing Unlocked")
            }
        }
        r1.addView(lockBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)))

        r1.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))

        undoBtn = Button(this@MainActivity).apply {
            text = "↩"
            contentDescription = "Undo"
            textSize = 13.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(31f); minimumHeight = dp(31f)
            setPadding(dp(6f), 0, dp(6f), 0)
            setOnClickListener {
                gridView.commitPendingEdit()
                if (store.undo()) {
                    gridView.refreshAll(true); updateUndoRedoUI(); updateSearchStrip(); scheduleSave()
                }
            }
        }
        r1.addView(undoBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)).apply { rightMargin = dp(2f) })

        redoBtn = Button(this@MainActivity).apply {
            text = "↪"
            contentDescription = "Redo"
            textSize = 13.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(31f); minimumHeight = dp(31f)
            setPadding(dp(6f), 0, dp(6f), 0)
            setOnClickListener {
                gridView.commitPendingEdit()
                if (store.redo()) {
                    gridView.refreshAll(true); updateUndoRedoUI(); updateSearchStrip(); scheduleSave()
                }
            }
        }
        r1.addView(redoBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)).apply { rightMargin = dp(3f) })

        r1.addView(Button(this@MainActivity).apply {
            text = "+Row"
            textSize = 10.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = shape(Color.parseColor("#15803D"), Color.parseColor("#14532D"), 3)
            setPadding(dp(6f), 0, dp(6f), 0)
            minWidth = 0; minimumWidth = 0; minHeight = dp(31f); minimumHeight = dp(31f)
            setOnClickListener { gridView.addRowAndScroll() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)))
        addView(r1)

        val r2 = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(5f), 0, 0)
        }
        boldBtn = Button(this@MainActivity).apply {
            text = "B"
            textSize = 12.5f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(29f); minimumHeight = dp(29f)
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                store.activeBold = !store.activeBold
                updateBoldUI()
                gridView.setStickyBold(store.activeBold)
            }
        }
        r2.addView(boldBtn, LinearLayout.LayoutParams(dp(29f), dp(29f)).apply { rightMargin = dp(5f) })

        inks.forEach { c ->
            val dot = View(this@MainActivity).apply {
                setOnClickListener {
                    store.activeInk = c
                    updateInkUI()
                    gridView.setStickyInk(c)
                }
            }
            inkDots.add(dot)
            r2.addView(dot, LinearLayout.LayoutParams(dp(21f), dp(21f)).apply { rightMargin = dp(4f) })
        }

        r2.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))

        backupTv = TextView(this@MainActivity).apply {
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.DKGRAY)
        }
        r2.addView(backupTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(5f) })

        r2.addView(Button(this@MainActivity).apply {
            text = "Tools"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
            background = shape(Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(28f); minimumHeight = dp(28f)
            setPadding(dp(7f), 0, dp(7f), 0)
            setOnClickListener { showToolsMenu() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28f)))

        addView(r2)
    }

    private fun updateColorBoxUI() {
        boxViews.forEach { (col, v) ->
            val selected = col == store.activeBoxColor
            v.background = shape(
                bg = col,
                stroke = if (selected) Color.BLACK else Color.parseColor("#555555"),
                w = if (selected) 6 else 2,
                r = 3f
            )
        }
    }

    private fun updateStampUI() {
        val active = store.stampMode
        stampBtn.background = shape(
            bg = if (active) Color.parseColor("#0F172A") else Color.WHITE,
            stroke = if (active) Color.BLACK else Color.parseColor("#444444"),
            w = 2
        )
        stampBtn.setTextColor(if (active) Color.WHITE else Color.BLACK)
    }

    private fun updateLockUI() {
        val locked = store.readOnlyLock
        lockBtn.text = if (locked) "Lock" else "Edit"
        lockBtn.background = shape(
            bg = if (locked) Color.parseColor("#DC2626") else Color.WHITE,
            stroke = if (locked) Color.parseColor("#991B1B") else Color.parseColor("#444444"),
            w = 2
        )
        lockBtn.setTextColor(if (locked) Color.WHITE else Color.BLACK)
    }

    private fun updateUndoRedoUI() {
        val u = store.canUndo()
        val r = store.canRedo()
        undoBtn.background = shape(if (u) Color.WHITE else Color.parseColor("#E2E8F0"), if (u) Color.parseColor("#444444") else Color.parseColor("#94A3B8"), 2)
        undoBtn.setTextColor(if (u) Color.BLACK else Color.parseColor("#94A3B8"))
        redoBtn.background = shape(if (r) Color.WHITE else Color.parseColor("#E2E8F0"), if (r) Color.parseColor("#444444") else Color.parseColor("#94A3B8"), 2)
        redoBtn.setTextColor(if (r) Color.BLACK else Color.parseColor("#94A3B8"))
    }

    private fun updateFontUI() {
        fontBtns.forEach { (sz, b) ->
            val active = sz == store.fontSizeSp
            b.background = shape(if (active) Color.BLACK else Color.WHITE, if (active) Color.BLACK else Color.parseColor("#444444"), 2)
            b.setTextColor(if (active) Color.WHITE else Color.BLACK)
        }
    }

    private fun updateBoldUI() {
        val active = store.activeBold
        boldBtn.background = shape(if (active) Color.BLACK else Color.WHITE, if (active) Color.BLACK else Color.parseColor("#444444"), 2)
        boldBtn.setTextColor(if (active) Color.WHITE else Color.BLACK)
    }

    private fun updateInkUI() {
        inkDots.forEachIndexed { idx, v ->
            val c = inks[idx]
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
                setStroke(if (c == store.activeInk) 6 else 2, if (c == store.activeInk) Color.BLACK else Color.parseColor("#555555"))
            }
        }
    }
}
