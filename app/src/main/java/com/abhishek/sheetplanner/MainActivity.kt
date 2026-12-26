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
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.concurrent.Executors

class MainActivity : Activity() {

    companion object {
        private const val REQ_OPEN_MENU = 1000
        private const val REQ_EXPORT_PNG = 1003
    }

    private lateinit var store: PlannerStore
    private lateinit var gridView: PlannerGridView
    private lateinit var searchBox: EditText
    private lateinit var searchStrip: LinearLayout
    private lateinit var matchCountTv: TextView
    private lateinit var chipStrip: LinearLayout
    private lateinit var chipsRow: LinearLayout
    private lateinit var stampBtn: Button
    private lateinit var lockBtn: Button
    private lateinit var undoBtn: Button
    private lateinit var redoBtn: Button
    private lateinit var boldBtn: Button
    private lateinit var backupTv: TextView

    private val boxViews = ArrayList<Pair<Int, View>>()
    private val inkDots = ArrayList<View>()
    private val fontBtns = ArrayList<Pair<Float, Button>>()

    private var lastActiveCol = 0
    private var lastActiveRow = 0
    private var lastHasActiveCell = false
    private var seenUiVersion = 0
    private var pendingPngStartCol = 0

    private val handler = Handler(Looper.getMainLooper())
    private val safExecutor = Executors.newSingleThreadExecutor()

    // 1.6s dirty-flag debounce so typing never triggers continuous JSON writes
    private val saveTask = Runnable {
        store.saveStateAsync(force = false) { status ->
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
        store = AppStore.get(this)
        seenUiVersion = store.uiVersion
        BackupScheduler.scheduleNextMonthly(this)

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
            onSearchUpdated = { updateSearchStrip() },
            onActiveCellChanged = { hasCell, col, row ->
                lastHasActiveCell = hasCell
                lastActiveCol = col
                lastActiveRow = row
                updateChipStripVisibility(hasCell && !store.readOnlyLock && !store.stampMode)
            }
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        root.addView(buildTopBar())
        root.addView(buildSearchStrip())
        root.addView(gridView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildChipStrip())
        root.addView(buildBottomBar())
        setContentView(root)

        syncAllUI()
        updateStatusText("Ready")
        root.post { gridView.jumpToTodayInstant() }
    }

    override fun onResume() {
        super.onResume()
        val dateChanged = store.refreshTodayIfDateChanged()
        val versionChanged = seenUiVersion != store.uiVersion
        if (dateChanged || versionChanged) {
            seenUiVersion = store.uiVersion
            rebuildChipButtons()
            syncAllUI()
            gridView.refreshAll(false)
        }

        val jc = store.pendingJumpCol
        val jr = store.pendingJumpRow
        if (jc != null && jr != null) {
            store.pendingJumpCol = null
            store.pendingJumpRow = null
            gridView.jumpToCell(jc, jr, openEditor = false)
        }

        // Catch-up check for 12th monthly backup (single integer check on normal days — zero load)
        if (store.isMonthlyBackupDueNow()) {
            store.runBackupOverrideAsync(DateMath.currentYearMonth()) { ok, _ ->
                if (ok) updateStatusText("12th Bkp")
            }
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(saveTask)
        gridView.commitPendingEdit()
        store.saveStateAsync(force = false)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacks(saveTask)
        handler.removeCallbacks(searchTask)
        safExecutor.shutdown()
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveTask)
        handler.postDelayed(saveTask, 1600L)
    }

    private fun updateStatusText(base: String) {
        val prefix = if (store.dayCutoffHour > 0) "${store.dayCutoffHour}AM|" else ""
        backupTv.text = "$prefix$base"
    }

    private fun openMenuActivity() {
        gridView.commitPendingEdit()
        val intent = Intent(this, MenuActivity::class.java).apply {
            putExtra(MenuActivity.EXTRA_ACTIVE_COL, lastActiveCol)
            putExtra(MenuActivity.EXTRA_ACTIVE_ROW, lastActiveRow)
            putExtra(MenuActivity.EXTRA_HAS_ACTIVE, lastHasActiveCell)
            putExtra(MenuActivity.EXTRA_LEFT_COL, gridView.currentLeftColOffset())
        }
        startActivityForResult(intent, REQ_OPEN_MENU)
    }

    private fun showDatePickerJump() {
        val c = DateMath.civilFromDays(store.todayEpochDay)
        DatePickerDialog(this, { _, y, m, d ->
            gridView.jumpToEpochDay(DateMath.daysFromCivil(y, m + 1, d))
        }, c[0], c[1] - 1, c[2]).show()
    }

    private fun showRevisionPushDialog(col: Int, row: Int) {
        val options = arrayOf(
            "+1 day", "+3 days", "+7 days", "+15 days", "+30 days",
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
                } else toast("Cell mein pehle task likhein")
            }
            .show()
    }

    private fun showRepeatQuickDialog(col: Int, row: Int) {
        val options = arrayOf(
            "Daily (next 14 days)",
            "Daily (next 30 days)",
            "Mon–Fri (next 30 days)",
            "Weekly (next 8 weeks)"
        )
        AlertDialog.Builder(this)
            .setTitle("Repeat Task")
            .setItems(options) { _, which ->
                val (mode, span) = when (which) {
                    0 -> 0 to 14
                    1 -> 0 to 30
                    2 -> 1 to 30
                    else -> 2 to 56
                }
                val n = store.repeatTask(col, row, mode, span)
                if (n > 0) {
                    gridView.refreshAll(true)
                    updateUndoRedoUI()
                    scheduleSave()
                    toast("$n empty slots filled")
                } else toast("Task khali hai ya slots bhare hue hain")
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
                "Copy Cell", "Paste Cell", "Clear Cell",
                "Insert Row Above", "Move Row Up", "Move Row Down", "Delete Row (Trash)"
            )
        } else {
            arrayOf(
                "Copy Cell", "Paste Cell",
                "Push Revision (+1/+3/+7/+15/+30d)",
                "Repeat Task...",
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
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                        }
                        4 -> {
                            if (store.moveRow(row, -1)) {
                                gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            } else toast("Upar koi row nahi hai")
                        }
                        5 -> {
                            if (store.moveRow(row, 1)) {
                                gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            } else toast("Niche koi row nahi hai")
                        }
                        6 -> {
                            if (store.deleteRow(row)) {
                                gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                                toast("Row Recycle Bin mein gaya")
                            } else toast("Kam se kam 1 row zaroori hai")
                        }
                    }
                } else {
                    when (which) {
                        0 -> copyCellAction(key)
                        1 -> pasteCellAction(key)
                        2 -> showRevisionPushDialog(col, row)
                        3 -> showRepeatQuickDialog(col, row)
                        4 -> clearCellAction(key)
                    }
                }
            }
            .show()
    }

    private fun copyCellAction(key: Long) {
        val snap = store.getCellSnapshot(key)
        store.copiedCell = snap
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("SheetCell", snap.text))
        toast("Copied")
    }

    private fun pasteCellAction(key: Long) {
        val snap = store.copiedCell
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipTxt = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
        if (snap != null && (clipTxt == null || clipTxt == snap.text)) {
            store.setCellSnapshot(key, snap, pushUndo = true)
            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
        } else if (!clipTxt.isNullOrEmpty()) {
            store.setCellSnapshot(key, store.getCellSnapshot(key).copy(text = clipTxt), pushUndo = true)
            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
        } else toast("Clipboard khali hai")
    }

    private fun clearCellAction(key: Long) {
        store.setCellSnapshot(key, CellSnapshot(), pushUndo = true)
        gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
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
        val pinLabel = if (store.freezeFirstRow) "Unpin Row 1" else "Pin Row 1 (Goal Row)"
        val items = arrayOf(
            "Save Time Template",
            "Apply Time Template (${store.timeTemplate.size})",
            pinLabel,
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
                        if (store.readOnlyLock) toast("Lock OFF karein")
                        else if (store.applyTimeTemplate()) {
                            gridView.refreshAll(true); updateUndoRedoUI(); scheduleSave()
                            toast("Template applied")
                        } else toast("Pehle Time Template save karein")
                    }
                    2 -> {
                        store.freezeFirstRow = !store.freezeFirstRow
                        store.markDirty()
                        gridView.refreshAll(false)
                        scheduleSave()
                        toast(if (store.freezeFirstRow) "Row 1 pinned" else "Row 1 unpinned")
                    }
                    3 -> showDatePickerJump()
                    4 -> gridView.resetZoomAnchored(gridView.width * 0.5f, gridView.height * 0.5f)
                }
            }
            .show()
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

        if (requestCode == REQ_OPEN_MENU && data != null) {
            if (data.getStringExtra(MenuActivity.EXTRA_ACTION) == MenuActivity.ACTION_EXPORT_PNG) {
                val col = data.getIntExtra(MenuActivity.EXTRA_PNG_COL, gridView.currentLeftColOffset())
                launchExportPngSaf(col)
            }
            return
        }

        if (requestCode == REQ_EXPORT_PNG) {
            val uri = data?.data ?: return
            val bmp = gridView.renderWeekBitmap(pendingPngStartCol) ?: run {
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

    private fun updateChipStripVisibility(show: Boolean) {
        chipStrip.visibility = if (show && !store.readOnlyLock && !store.stampMode) View.VISIBLE else View.GONE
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
            textSize = 10.5f
            isAllCaps = false
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
            background = shape(Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), 3)
            minWidth = 0; minimumWidth = 0; minHeight = dp(33f); minimumHeight = dp(33f)
            setPadding(dp(6f), 0, dp(6f), 0)
            setOnClickListener { gridView.smoothScrollToToday() }
            setOnLongClickListener { showDatePickerJump(); true }
        }
        addView(todayBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(33f)).apply { rightMargin = dp(3f) })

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
        addView(searchBox, LinearLayout.LayoutParams(0, dp(33f), 1f).apply { rightMargin = dp(3f) })

        addView(Button(this@MainActivity).apply {
            text = "Go"
            textSize = 10.5f
            isAllCaps = false
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
            background = shape(Color.parseColor("#E2E8F0"), Color.parseColor("#334155"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(33f); minimumHeight = dp(33f)
            setPadding(dp(5f), 0, dp(5f), 0)
            setOnClickListener { showDatePickerJump() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(33f)).apply { rightMargin = dp(3f) })

        fun zoomBtn(lbl: String, delta: Float) = Button(this@MainActivity).apply {
            text = lbl
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.BLACK)
            background = shape(Color.WHITE, Color.parseColor("#444444"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(33f); minimumHeight = dp(33f)
            setPadding(0, 0, 0, 0)
            setOnClickListener { gridView.zoomByDelta(delta) }
        }
        addView(zoomBtn("-", -0.2f), LinearLayout.LayoutParams(dp(24f), dp(33f)).apply { rightMargin = dp(2f) })
        addView(zoomBtn("+", 0.2f), LinearLayout.LayoutParams(dp(24f), dp(33f)).apply { rightMargin = dp(3f) })

        listOf(12f to "S", 14f to "M", 16f to "L").forEach { (sz, lbl) ->
            val b = Button(this@MainActivity).apply {
                text = lbl
                textSize = 10.5f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                minWidth = 0; minimumWidth = 0; minHeight = dp(33f); minimumHeight = dp(33f)
                setPadding(0, 0, 0, 0)
                setOnClickListener {
                    store.fontSizeSp = sz
                    store.markDirty()
                    updateFontUI()
                    gridView.refreshAll()
                    scheduleSave()
                }
            }
            fontBtns.add(sz to b)
            addView(b, LinearLayout.LayoutParams(dp(23f), dp(33f)).apply { rightMargin = dp(2f) })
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

    // Hidden during browsing; shows Quick Chips + Next/Down/Done only while editing a cell
    private fun buildChipStrip(): View {
        chipStrip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setBackgroundColor(Color.parseColor("#F1F5F9"))
            setPadding(dp(4f), dp(3f), dp(4f), dp(3f))
        }

        val hsv = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        hsv.addView(chipsRow)
        chipStrip.addView(hsv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(4f) })
        rebuildChipButtons()

        fun navKey(lbl: String, bg: Int, fg: Int, onClick: () -> Unit) = Button(this).apply {
            text = lbl
            textSize = 11.5f
            isAllCaps = false
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(fg)
            background = shape(bg, Color.parseColor("#64748B"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(27f); minimumHeight = dp(27f)
            setPadding(dp(7f), 0, dp(7f), 0)
            setOnClickListener { onClick() }
        }
        chipStrip.addView(navKey("→", Color.WHITE, Color.BLACK) {
            gridView.moveActiveCell(1, 0)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(27f)).apply { rightMargin = dp(2f) })

        chipStrip.addView(navKey("↓", Color.WHITE, Color.BLACK) {
            gridView.moveActiveCell(0, 1)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(27f)).apply { rightMargin = dp(2f) })

        chipStrip.addView(navKey("✓", Color.parseColor("#DCFCE7"), Color.parseColor("#14532D")) {
            gridView.hideEditor()
            updateChipStripVisibility(false)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(27f)))

        return chipStrip
    }

    private fun rebuildChipButtons() {
        chipsRow.removeAllViews()
        store.quickChips.forEach { chip ->
            val b = Button(this).apply {
                text = chip
                textSize = 10f
                isAllCaps = false
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
                background = shape(Color.WHITE, Color.parseColor("#94A3B8"), 2, dp(4f).toFloat())
                minWidth = 0; minimumWidth = 0; minHeight = dp(26f); minimumHeight = dp(26f)
                setPadding(dp(7f), 0, dp(7f), 0)
                setOnClickListener { gridView.insertChipText(chip) }
            }
            chipsRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(26f)).apply { rightMargin = dp(4f) })
        }
    }

    private fun buildBottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#ECECEC"))
        setPadding(dp(5f), dp(4f), dp(5f), dp(4f))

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
            r1.addView(v, LinearLayout.LayoutParams(boxSz, boxSz).apply { rightMargin = dp(3f) })
        }

        stampBtn = Button(this@MainActivity).apply {
            text = "Stmp"
            textSize = 9.5f
            isAllCaps = false
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(30f); minimumHeight = dp(30f)
            setPadding(dp(5f), 0, dp(5f), 0)
            setOnClickListener {
                if (store.readOnlyLock) { toast("Lock OFF karein"); return@setOnClickListener }
                store.stampMode = !store.stampMode
                if (store.stampMode) {
                    gridView.hideEditor()
                    updateChipStripVisibility(false)
                }
                updateStampUI()
                toast(if (store.stampMode) "Stamp ON: tap cells to color" else "Stamp OFF")
            }
        }
        r1.addView(stampBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30f)).apply { leftMargin = dp(1f); rightMargin = dp(3f) })

        lockBtn = Button(this@MainActivity).apply {
            text = "Edit"
            textSize = 9.5f
            isAllCaps = false
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(30f); minimumHeight = dp(30f)
            setPadding(dp(5f), 0, dp(5f), 0)
            setOnClickListener {
                store.readOnlyLock = !store.readOnlyLock
                store.markDirty()
                if (store.readOnlyLock) {
                    store.stampMode = false
                    gridView.hideEditor()
                    updateChipStripVisibility(false)
                }
                updateLockUI()
                updateStampUI()
                scheduleSave()
                toast(if (store.readOnlyLock) "Read-Only Lock ON" else "Editing Unlocked")
            }
        }
        r1.addView(lockBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30f)))

        r1.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))

        undoBtn = Button(this@MainActivity).apply {
            text = "↩"
            contentDescription = "Undo"
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(30f); minimumHeight = dp(30f)
            setPadding(dp(6f), 0, dp(6f), 0)
            setOnClickListener {
                gridView.commitPendingEdit()
                if (store.undo()) {
                    gridView.refreshAll(true); updateUndoRedoUI(); updateSearchStrip(); scheduleSave()
                }
            }
        }
        r1.addView(undoBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30f)).apply { rightMargin = dp(2f) })

        redoBtn = Button(this@MainActivity).apply {
            text = "↪"
            contentDescription = "Redo"
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(30f); minimumHeight = dp(30f)
            setPadding(dp(6f), 0, dp(6f), 0)
            setOnClickListener {
                gridView.commitPendingEdit()
                if (store.redo()) {
                    gridView.refreshAll(true); updateUndoRedoUI(); updateSearchStrip(); scheduleSave()
                }
            }
        }
        r1.addView(redoBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30f)).apply { rightMargin = dp(3f) })

        r1.addView(Button(this@MainActivity).apply {
            text = "+Row"
            textSize = 10f
            isAllCaps = false
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = shape(Color.parseColor("#15803D"), Color.parseColor("#14532D"), 3)
            setPadding(dp(6f), 0, dp(6f), 0)
            minWidth = 0; minimumWidth = 0; minHeight = dp(30f); minimumHeight = dp(30f)
            setOnClickListener { gridView.addRowAndScroll() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(30f)))
        addView(r1)

        val r2 = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, 0)
        }
        boldBtn = Button(this@MainActivity).apply {
            text = "B"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(28f); minimumHeight = dp(28f)
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                store.activeBold = !store.activeBold
                updateBoldUI()
                gridView.setStickyBold(store.activeBold)
            }
        }
        r2.addView(boldBtn, LinearLayout.LayoutParams(dp(28f), dp(28f)).apply { rightMargin = dp(5f) })

        inks.forEach { c ->
            val dot = View(this@MainActivity).apply {
                setOnClickListener {
                    store.activeInk = c
                    updateInkUI()
                    gridView.setStickyInk(c)
                }
            }
            inkDots.add(dot)
            r2.addView(dot, LinearLayout.LayoutParams(dp(20f), dp(20f)).apply { rightMargin = dp(4f) })
        }

        r2.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))

        backupTv = TextView(this@MainActivity).apply {
            textSize = 9.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.DKGRAY)
        }
        r2.addView(backupTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6f) })

        r2.addView(Button(this@MainActivity).apply {
            text = "☰ Menu"
            textSize = 10.5f
            isAllCaps = false
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
            background = shape(Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(28f); minimumHeight = dp(28f)
            setPadding(dp(8f), 0, dp(8f), 0)
            setOnClickListener { openMenuActivity() }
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
