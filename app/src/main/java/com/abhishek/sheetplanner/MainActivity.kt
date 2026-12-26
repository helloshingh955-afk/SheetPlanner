package com.abhishek.sheetplanner

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private val daysBefore = 30
    private val daysAfter = 60
    private val dateKeys = mutableListOf<String>()
    private val dateLabels = mutableListOf<Pair<String, String>>()
    private var todayIndex = daysBefore

    private var rowCount = 14
    private var fontSizeSp = 14f
    private var zoomScale = 1.0f
    private var activeKey: String? = null

    // Sticky formatting state (stays active until changed)
    private var activeBold = false
    private var activeInk = Color.parseColor("#111111")
    private var activeBoxColor = Color.parseColor("#D4EDDA")
    private var searchQuery = ""

    private val cellText = HashMap<String, String>()
    private val cellBg = HashMap<String, Int>()
    private val cellInk = HashMap<String, Int>()
    private val cellBold = HashMap<String, Boolean>()

    private val editMap = HashMap<String, EditText>()
    private val headerHScroll by lazy { HorizontalScrollView(this) }
    private val bodyHScroll by lazy { HorizontalScrollView(this) }
    private val bodyVScroll by lazy { ScrollView(this) }
    private val timeColContainer by lazy { LinearLayout(this) }
    private val headerRow by lazy { LinearLayout(this) }
    private val gridRowsContainer by lazy { LinearLayout(this) }
    private lateinit var backupStatus: TextView
    private lateinit var boldBtn: Button
    private lateinit var scaleDetector: ScaleGestureDetector

    private val handler = Handler(Looper.getMainLooper())
    private val saveRunnable = Runnable { saveAndBackup(false) }

    private val inkPalette = listOf(
        Color.parseColor("#111111"),
        Color.parseColor("#0F2942"),
        Color.parseColor("#14532D"),
        Color.parseColor("#7F1D1D"),
        Color.parseColor("#4C1D95")
    )

    private val inkViews = mutableListOf<View>()
    private val fontBtns = mutableListOf<Pair<Float, Button>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        buildDates()
        loadData()

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val newZoom = NativeEngine.clampZoom(zoomScale * detector.scaleFactor)
                if (kotlin.math.abs(newZoom - zoomScale) > 0.01f) {
                    zoomScale = newZoom
                    applyZoomAndFonts()
                }
                return true
            }
        })

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }

        root.addView(buildTopBar())
        root.addView(buildHeaderStrip())
        root.addView(buildGridArea(), LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildBottomBar())

        setContentView(root)
        populateGrid()
        syncHorizontalScroll()

        root.post { scrollToToday() }
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.pointerCount >= 2) {
            scaleDetector.onTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(saveRunnable)
        saveAndBackup(true)
    }

    private fun dp(value: Number): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun cmToPx(cm: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_MM, cm * 10f, resources.displayMetrics).toInt()

    private fun boxDrawable(bgColor: Int, borderColor: Int = Color.parseColor("#444444"), widthPx: Int = 2): GradientDrawable =
        GradientDrawable().apply {
            setColor(bgColor)
            setStroke(widthPx, borderColor)
        }

    private fun buildDates() {
        val cal = Calendar.getInstance()
        cal.set(Calendar.HOUR_OF_DAY, 0)
        cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0)
        cal.set(Calendar.MILLISECOND, 0)

        val keyFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val dayFmt = SimpleDateFormat("EEE", Locale.US)
        val dateFmt = SimpleDateFormat("d MMM", Locale.US)

        val start = cal.clone() as Calendar
        start.add(Calendar.DAY_OF_YEAR, -daysBefore)
        for (i in 0..(daysBefore + daysAfter)) {
            dateKeys.add(keyFmt.format(start.time))
            dateLabels.add(dayFmt.format(start.time) to dateFmt.format(start.time))
            start.add(Calendar.DAY_OF_YEAR, 1)
        }
        todayIndex = daysBefore
    }

    private fun buildTopBar(): View {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#ECECEC"))
            setPadding(dp(6), dp(5), dp(6), dp(5))
        }

        val todayBtn = Button(this).apply {
            text = "Today"
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
            background = boxDrawable(Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), 3).apply { cornerRadius = dp(3).toFloat() }
            setPadding(dp(8), dp(2), dp(8), dp(2))
            minWidth = 0; minimumWidth = 0; minHeight = dp(34); minimumHeight = dp(34)
            setOnClickListener { scrollToToday() }
        }
        bar.addView(todayBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)).apply { rightMargin = dp(5) })

        val searchBox = EditText(this).apply {
            hint = "Search..."
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            background = boxDrawable(Color.WHITE, Color.parseColor("#444444"), 3).apply { cornerRadius = dp(3).toFloat() }
            setPadding(dp(8), dp(2), dp(8), dp(2))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim() ?: ""
                    runSearchHighlight()
                }
            })
        }
        bar.addView(searchBox, LinearLayout.LayoutParams(0, dp(34), 1f).apply { rightMargin = dp(5) })

        val zOut = makeMiniBtn("-") {
            zoomScale = NativeEngine.clampZoom(zoomScale - 0.15f)
            applyZoomAndFonts()
        }
        val zIn = makeMiniBtn("+") {
            zoomScale = NativeEngine.clampZoom(zoomScale + 0.15f)
            applyZoomAndFonts()
        }
        bar.addView(zOut, LinearLayout.LayoutParams(dp(30), dp(34)).apply { rightMargin = dp(3) })
        bar.addView(zIn, LinearLayout.LayoutParams(dp(30), dp(34)).apply { rightMargin = dp(4) })

        listOf(12f to "S", 14f to "M", 16f to "L").forEach { (sz, lbl) ->
            val btn = makeMiniBtn(lbl) {
                fontSizeSp = sz
                updateFontBtnStyles()
                applyZoomAndFonts()
                scheduleSave()
            }
            fontBtns.add(sz to btn)
            bar.addView(btn, LinearLayout.LayoutParams(dp(30), dp(34)).apply { rightMargin = dp(2) })
        }
        updateFontBtnStyles()

        return bar
    }

    private fun makeMiniBtn(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.BLACK)
            background = boxDrawable(Color.WHITE, Color.parseColor("#444444"), 3).apply { cornerRadius = dp(3).toFloat() }
            setPadding(0, 0, 0, 0)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34); minimumHeight = dp(34)
            setOnClickListener { onClick() }
        }

    private fun updateFontBtnStyles() {
        fontBtns.forEach { (sz, btn) ->
            if (sz == fontSizeSp) {
                btn.background = boxDrawable(Color.BLACK, Color.BLACK, 3).apply { cornerRadius = dp(3).toFloat() }
                btn.setTextColor(Color.WHITE)
            } else {
                btn.background = boxDrawable(Color.WHITE, Color.parseColor("#444444"), 3).apply { cornerRadius = dp(3).toFloat() }
                btn.setTextColor(Color.BLACK)
            }
        }
    }

    private fun buildHeaderStrip(): View {
        val strip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val timeHeader = TextView(this).apply {
            text = "Time"
            gravity = Gravity.CENTER
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.BLACK)
            background = boxDrawable(Color.parseColor("#E9B9FF"), Color.parseColor("#222222"), 3)
        }
        strip.addView(timeHeader, LinearLayout.LayoutParams(dp(78), dp(46)))

        headerRow.orientation = LinearLayout.HORIZONTAL
        dateLabels.forEachIndexed { idx, (day, dStr) ->
            val tv = TextView(this).apply {
                text = "$day\n$dStr"
                gravity = Gravity.CENTER
                textSize = 11.5f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.BLACK)
                val bg = if (idx == todayIndex) Color.parseColor("#BAE6FD") else Color.parseColor("#BCE8CF")
                val brd = if (idx == todayIndex) Color.parseColor("#0369A1") else Color.parseColor("#222222")
                background = boxDrawable(bg, brd, 3)
            }
            headerRow.addView(tv, LinearLayout.LayoutParams(colWidthPx(), dp(46)))
        }
        headerHScroll.isHorizontalScrollBarEnabled = false
        headerHScroll.addView(headerRow)
        strip.addView(headerHScroll, LinearLayout.LayoutParams(0, dp(46), 1f))
        return strip
    }

    private fun buildGridArea(): View {
        val outer = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }

        timeColContainer.orientation = LinearLayout.VERTICAL
        gridRowsContainer.orientation = LinearLayout.VERTICAL

        val contentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        contentRow.addView(timeColContainer, LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT))

        bodyHScroll.isHorizontalScrollBarEnabled = true
        bodyHScroll.addView(gridRowsContainer)
        contentRow.addView(bodyHScroll, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        bodyVScroll.addView(contentRow)
        outer.addView(bodyVScroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        return outer
    }

    private fun syncHorizontalScroll() {
        var syncing = false
        bodyHScroll.setOnScrollChangeListener { _, scrollX, _, _, _ ->
            if (!syncing) {
                syncing = true
                headerHScroll.scrollTo(scrollX, 0)
                syncing = false
            }
        }
        headerHScroll.setOnScrollChangeListener { _, scrollX, _, _, _ ->
            if (!syncing) {
                syncing = true
                bodyHScroll.scrollTo(scrollX, 0)
                syncing = false
            }
        }
    }

    private fun colWidthPx(): Int = (dp(122) * zoomScale).toInt().coerceAtLeast(dp(64))

    private fun populateGrid() {
        timeColContainer.removeAllViews()
        gridRowsContainer.removeAllViews()
        editMap.clear()
        for (r in 0 until rowCount) {
            addRowViews(r)
        }
    }

    private fun addRowViews(r: Int) {
        val tKey = "t_$r"
        val timeEt = createCellEditText(tKey, true)
        timeColContainer.addView(timeEt, LinearLayout.LayoutParams(dp(78), ViewGroup.LayoutParams.WRAP_CONTENT))

        val rowLayout = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val w = colWidthPx()
        for (c in dateKeys.indices) {
            val key = "${dateKeys[c]}_$r"
            val et = createCellEditText(key, false)
            rowLayout.addView(et, LinearLayout.LayoutParams(w, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        gridRowsContainer.addView(rowLayout, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun createCellEditText(key: String, isTime: Boolean): EditText {
        val defaultBg = if (isTime) Color.parseColor("#F3D8FF") else Color.WHITE
        val et = EditText(this).apply {
            setText(cellText[key] ?: "")
            hint = if (isTime) "Time..." else ""
            setHintTextColor(Color.parseColor("#666666"))
            gravity = if (isTime) Gravity.CENTER else (Gravity.TOP or Gravity.START)
            setTextIsSelectable(true)
            minHeight = (dp(48) * zoomScale).toInt().coerceAtLeast(dp(32))
            setPadding(dp(5), dp(4), dp(5), dp(4))
            textSize = fontSizeSp * zoomScale
            setTextColor(cellInk[key] ?: Color.parseColor("#111111"))
            setTypeface(Typeface.MONOSPACE, if (cellBold[key] == true) Typeface.BOLD else Typeface.NORMAL)
            background = boxDrawable(cellBg[key] ?: defaultBg, Color.parseColor("#444444"), 2)

            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) {
                    activeKey = key
                    // Apply sticky bold & ink if cell is currently empty
                    if (text.isNullOrEmpty()) {
                        cellBold[key] = activeBold
                        cellInk[key] = activeInk
                        setTypeface(Typeface.MONOSPACE, if (activeBold) Typeface.BOLD else Typeface.NORMAL)
                        setTextColor(activeInk)
                    }
                }
            }

            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    cellText[key] = s?.toString() ?: ""
                    scheduleSave()
                }
            })
        }
        editMap[key] = et
        return et
    }

    private fun applyZoomAndFonts() {
        val w = colWidthPx()
        for (i in 0 until headerRow.childCount) {
            val lp = headerRow.getChildAt(i).layoutParams
            lp.width = w
            headerRow.getChildAt(i).layoutParams = lp
        }
        for (r in 0 until gridRowsContainer.childCount) {
            val rowLayout = gridRowsContainer.getChildAt(r) as LinearLayout
            for (c in 0 until rowLayout.childCount) {
                val cell = rowLayout.getChildAt(c) as EditText
                val lp = cell.layoutParams
                lp.width = w
                cell.layoutParams = lp
                cell.textSize = fontSizeSp * zoomScale
                cell.minHeight = (dp(48) * zoomScale).toInt().coerceAtLeast(dp(32))
            }
        }
        for (r in 0 until timeColContainer.childCount) {
            val tCell = timeColContainer.getChildAt(r) as EditText
            tCell.textSize = fontSizeSp * zoomScale
            tCell.minHeight = (dp(48) * zoomScale).toInt().coerceAtLeast(dp(32))
        }
    }

    private fun runSearchHighlight() {
        val q = searchQuery
        var firstFound: EditText? = null
        editMap.forEach { (key, et) ->
            val defaultBg = if (key.startsWith("t_")) Color.parseColor("#F3D8FF") else Color.WHITE
            val bg = cellBg[key] ?: defaultBg
            val matched = q.isNotEmpty() && NativeEngine.containsIgnoreCase(et.text?.toString() ?: "", q)
            et.background = if (matched) {
                boxDrawable(bg, Color.parseColor("#D97706"), 6)
            } else {
                boxDrawable(bg, Color.parseColor("#444444"), 2)
            }
            if (matched && firstFound == null) firstFound = et
        }
        firstFound?.let { target ->
            target.requestFocus()
        }
    }

    private fun buildBottomBar(): View {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#ECECEC"))
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        val row1 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val boxLbl = TextView(this).apply {
            text = "Box: "
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.DKGRAY)
        }
        row1.addView(boxLbl)

        val boxSz = cmToPx(0.5f)
        listOf("#D4EDDA", "#F8D7DA", "#FFF3CD", "#FFFFFF").forEach { hex ->
            val colorInt = Color.parseColor(hex)
            val v = View(this).apply {
                background = boxDrawable(colorInt, Color.parseColor("#222222"), 3).apply { cornerRadius = dp(2).toFloat() }
                setOnClickListener {
                    activeBoxColor = colorInt
                    activeKey?.let { k ->
                        cellBg[k] = colorInt
                        editMap[k]?.background = boxDrawable(colorInt, Color.parseColor("#444444"), 2)
                        scheduleSave()
                    }
                }
            }
            row1.addView(v, LinearLayout.LayoutParams(boxSz, boxSz).apply { rightMargin = dp(8) })
        }

        val spacer = View(this)
        row1.addView(spacer, LinearLayout.LayoutParams(0, 1, 1f))

        val addRowBtn = Button(this).apply {
            text = "+ Row"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = boxDrawable(Color.parseColor("#15803D"), Color.parseColor("#14532D"), 3).apply { cornerRadius = dp(3).toFloat() }
            setPadding(dp(12), dp(2), dp(12), dp(2))
            minHeight = dp(34); minimumHeight = dp(34)
            setOnClickListener {
                addRowViews(rowCount)
                rowCount++
                scheduleSave()
                bodyVScroll.post { bodyVScroll.fullScroll(View.FOCUS_DOWN) }
            }
        }
        row1.addView(addRowBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34)))
        container.addView(row1)

        val row2 = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, 0)
        }

        boldBtn = Button(this).apply {
            text = "B"
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(32); minimumHeight = dp(32)
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                activeBold = !activeBold
                updateBoldBtnUI()
                activeKey?.let { k ->
                    cellBold[k] = activeBold
                    editMap[k]?.setTypeface(Typeface.MONOSPACE, if (activeBold) Typeface.BOLD else Typeface.NORMAL)
                    scheduleSave()
                }
            }
        }
        updateBoldBtnUI()
        row2.addView(boldBtn, LinearLayout.LayoutParams(dp(34), dp(32)).apply { rightMargin = dp(8) })

        inkPalette.forEach { colorInt ->
            val dot = View(this).apply {
                setOnClickListener {
                    activeInk = colorInt
                    updateInkSelectionUI()
                    activeKey?.let { k ->
                        cellInk[k] = colorInt
                        editMap[k]?.setTextColor(colorInt)
                        scheduleSave()
                    }
                }
            }
            inkViews.add(dot)
            row2.addView(dot, LinearLayout.LayoutParams(dp(22), dp(22)).apply { rightMargin = dp(7) })
        }
        updateInkSelectionUI()

        val sp2 = View(this)
        row2.addView(sp2, LinearLayout.LayoutParams(0, 1, 1f))

        backupStatus = TextView(this).apply {
            text = "Backup: ready"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.DKGRAY)
        }
        row2.addView(backupStatus)
        container.addView(row2)
        return container
    }

    private fun updateBoldBtnUI() {
        if (activeBold) {
            boldBtn.background = boxDrawable(Color.BLACK, Color.BLACK, 3).apply { cornerRadius = dp(3).toFloat() }
            boldBtn.setTextColor(Color.WHITE)
        } else {
            boldBtn.background = boxDrawable(Color.WHITE, Color.parseColor("#444444"), 3).apply { cornerRadius = dp(3).toFloat() }
            boldBtn.setTextColor(Color.BLACK)
        }
    }

    private fun updateInkSelectionUI() {
        inkViews.forEachIndexed { idx, v ->
            val c = inkPalette[idx]
            v.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(c)
                setStroke(if (c == activeInk) 6 else 2, if (c == activeInk) Color.BLACK else Color.parseColor("#555555"))
            }
        }
    }

    private fun scrollToToday() {
        val targetX = (todayIndex * colWidthPx()).coerceAtLeast(0)
        bodyHScroll.scrollTo(targetX, 0)
        headerHScroll.scrollTo(targetX, 0)
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveRunnable)
        handler.postDelayed(saveRunnable, 300)
    }

    private fun saveAndBackup(forceBackup: Boolean) {
        try {
            val root = JSONObject()
            root.put("rows", rowCount)
            root.put("font", fontSizeSp.toDouble())
            root.put("bold", activeBold)
            root.put("ink", activeInk)
            val txtObj = JSONObject()
            cellText.forEach { (k, v) -> if (v.isNotEmpty()) txtObj.put(k, v) }
            val bgObj = JSONObject()
            cellBg.forEach { (k, v) -> bgObj.put(k, v) }
            val inkObj = JSONObject()
            cellInk.forEach { (k, v) -> inkObj.put(k, v) }
            val boldObj = JSONObject()
            cellBold.forEach { (k, v) -> if (v) boldObj.put(k, true) }

            root.put("text", txtObj)
            root.put("bg", bgObj)
            root.put("inkMap", inkObj)
            root.put("boldMap", boldObj)

            val jsonStr = root.toString()
            val localFile = File(filesDir, "SheetPlanner_daily_backup.json")
            localFile.writeText(jsonStr)

            if (forceBackup) {
                try {
                    val dlDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (dlDir != null && (dlDir.exists() || dlDir.mkdirs())) {
                        File(dlDir, "SheetPlanner_daily_backup.json").writeText(jsonStr)
                    }
                } catch (_: Exception) {}
            }
            val dStr = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            backupStatus.text = "Backup: $dStr"
        } catch (_: Exception) {}
    }

    private fun loadData() {
        try {
            val localFile = File(filesDir, "SheetPlanner_daily_backup.json")
            val dlFile = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "SheetPlanner_daily_backup.json")
            val src = when {
                localFile.exists() -> localFile
                dlFile.exists() -> dlFile
                else -> return
            }
            val root = JSONObject(src.readText())
            rowCount = root.optInt("rows", 14).coerceAtLeast(14)
            fontSizeSp = root.optDouble("font", 14.0).toFloat()
            activeBold = root.optBoolean("bold", false)
            activeInk = root.optInt("ink", Color.parseColor("#111111"))

            root.optJSONObject("text")?.let { o -> o.keys().forEach { k -> cellText[k] = o.optString(k) } }
            root.optJSONObject("bg")?.let { o -> o.keys().forEach { k -> cellBg[k] = o.optInt(k) } }
            root.optJSONObject("inkMap")?.let { o -> o.keys().forEach { k -> cellInk[k] = o.optInt(k) } }
            root.optJSONObject("boldMap")?.let { o -> o.keys().forEach { k -> cellBold[k] = o.optBoolean(k) } }
        } catch (_: Exception) {}
    }
}
