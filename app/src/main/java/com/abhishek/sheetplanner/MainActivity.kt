package com.abhishek.sheetplanner

import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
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
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {

    private lateinit var store: PlannerStore
    private lateinit var gridView: PlannerGridView
    private lateinit var boldBtn: Button
    private lateinit var backupTv: TextView
    private val inkDots = ArrayList<View>()
    private val fontBtns = ArrayList<Pair<Float, Button>>()

    private val handler = Handler(Looper.getMainLooper())
    private val saveTask = Runnable {
        val d = store.save(false)
        backupTv.text = "Backup: $d"
    }
    private val searchTask = Runnable {
        gridView.scrollToFirstSearchMatch()
    }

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
            onStateChanged = { scheduleSave() },
            onCellLongPress = { col, row -> showCellMenu(col, row) }
        )

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.WHITE)
        }
        root.addView(buildTopBar())
        root.addView(gridView, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        root.addView(buildBottomBar())
        setContentView(root)

        root.post { gridView.scrollToToday() }
        backupTv.text = "Backup: ready"
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(saveTask)
        gridView.hideEditor()
        val d = store.save(true)
        backupTv.text = "Backup: $d"
    }

    private fun scheduleSave() {
        handler.removeCallbacks(saveTask)
        handler.postDelayed(saveTask, 280)
    }

    private fun showCellMenu(col: Int, row: Int) {
        val key = store.keyFor(col, row)
        val options = if (col < 0) {
            arrayOf("Copy Cell", "Paste Cell", "Clear Cell", "Delete Row")
        } else {
            arrayOf("Copy Cell", "Paste Cell", "Clear Cell")
        }

        AlertDialog.Builder(this)
            .setItems(options) { _, which ->
                when (which) {
                    0 -> {
                        val txt = store.cellText[key] ?: ""
                        store.copiedCell = CellSnapshot(
                            text = txt,
                            bg = store.cellBg[key],
                            ink = store.cellInk[key],
                            bold = store.cellBold[key]
                        )
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        cm?.setPrimaryClip(ClipData.newPlainText("SheetCell", txt))
                        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
                    }
                    1 -> {
                        val snap = store.copiedCell
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                        val clipTxt = cm?.primaryClip?.getItemAt(0)?.coerceToText(this)?.toString()
                        if (snap != null) {
                            store.pushUndo()
                            store.cellText[key] = snap.text
                            if (snap.bg != null) store.cellBg[key] = snap.bg else store.cellBg.remove(key)
                            if (snap.ink != null) store.cellInk[key] = snap.ink else store.cellInk.remove(key)
                            if (snap.bold != null) store.cellBold[key] = snap.bold else store.cellBold.remove(key)
                            gridView.refreshAll(true)
                            scheduleSave()
                        } else if (!clipTxt.isNullOrEmpty()) {
                            store.pushUndo()
                            store.cellText[key] = clipTxt
                            gridView.refreshAll(true)
                            scheduleSave()
                        } else {
                            Toast.makeText(this, "Clipboard khali hai", Toast.LENGTH_SHORT).show()
                        }
                    }
                    2 -> {
                        store.pushUndo()
                        store.cellText.remove(key)
                        store.cellBg.remove(key)
                        store.cellInk.remove(key)
                        store.cellBold.remove(key)
                        gridView.refreshAll(true)
                        scheduleSave()
                    }
                    3 -> {
                        if (store.deleteRow(row)) {
                            gridView.refreshAll(true)
                            scheduleSave()
                            Toast.makeText(this, "Row deleted (Undo available)", Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(this, "Kam se kam 1 row zaroori hai", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
            .show()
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

    private fun buildTopBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#ECECEC"))
        setPadding(dp(6f), dp(5f), dp(6f), dp(5f))

        val todayBtn = Button(this@MainActivity).apply {
            text = "Today"
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
            background = shape(Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), 3)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
            setPadding(dp(7f), 0, dp(7f), 0)
            setOnClickListener { gridView.scrollToToday() }
        }
        addView(todayBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply { rightMargin = dp(4f) })

        val search = EditText(this@MainActivity).apply {
            hint = "Search..."
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            background = shape(Color.WHITE, Color.parseColor("#444444"), 3)
            setPadding(dp(8f), 0, dp(8f), 0)
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    store.searchQuery = s?.toString()?.trim() ?: ""
                    handler.removeCallbacks(searchTask)
                    handler.postDelayed(searchTask, 220)
                }
            })
        }
        addView(search, LinearLayout.LayoutParams(0, dp(34f), 1f).apply { rightMargin = dp(4f) })

        fun zoomBtn(lbl: String, delta: Float) = Button(this@MainActivity).apply {
            text = lbl
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.BLACK)
            background = shape(Color.WHITE, Color.parseColor("#444444"), 3)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
            setPadding(0, 0, 0, 0)
            setOnClickListener { gridView.zoomByDelta(delta) }
        }
        addView(zoomBtn("-", -0.2f), LinearLayout.LayoutParams(dp(28f), dp(34f)).apply { rightMargin = dp(2f) })
        addView(zoomBtn("+", 0.2f), LinearLayout.LayoutParams(dp(28f), dp(34f)).apply { rightMargin = dp(4f) })

        listOf(12f to "S", 14f to "M", 16f to "L").forEach { (sz, lbl) ->
            val b = Button(this@MainActivity).apply {
                text = lbl
                textSize = 11f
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
            addView(b, LinearLayout.LayoutParams(dp(28f), dp(34f)).apply { rightMargin = dp(2f) })
        }
        updateFontUI()
    }

    private fun buildBottomBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(Color.parseColor("#ECECEC"))
        setPadding(dp(8f), dp(6f), dp(8f), dp(6f))

        val r1 = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        r1.addView(TextView(this@MainActivity).apply {
            text = "Box: "
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.DKGRAY)
        })
        val boxSz = cmPx(0.5f)
        intArrayOf(
            Color.parseColor("#D4EDDA"),
            Color.parseColor("#F8D7DA"),
            Color.parseColor("#FFF3CD"),
            Color.WHITE
        ).forEach { col ->
            r1.addView(View(this@MainActivity).apply {
                background = shape(col, Color.parseColor("#222222"), 3, 2f)
                setOnClickListener { gridView.applyBoxColorToActive(col) }
            }, LinearLayout.LayoutParams(boxSz, boxSz).apply { rightMargin = dp(8f) })
        }

        r1.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))

        r1.addView(Button(this@MainActivity).apply {
            text = "Undo"
            textSize = 11f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.BLACK)
            background = shape(Color.WHITE, Color.parseColor("#444444"), 3)
            setPadding(dp(8f), 0, dp(8f), 0)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
            setOnClickListener {
                if (store.undo()) {
                    gridView.refreshAll(true)
                    scheduleSave()
                } else {
                    Toast.makeText(this@MainActivity, "Nothing to undo", Toast.LENGTH_SHORT).show()
                }
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply { rightMargin = dp(6f) })

        r1.addView(Button(this@MainActivity).apply {
            text = "+ Row"
            textSize = 12f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.WHITE)
            background = shape(Color.parseColor("#15803D"), Color.parseColor("#14532D"), 3)
            setPadding(dp(10f), 0, dp(10f), 0)
            minWidth = 0; minimumWidth = 0; minHeight = dp(34f); minimumHeight = dp(34f)
            setOnClickListener { gridView.addRowAndScroll() }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)))
        addView(r1)

        val r2 = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6f), 0, 0)
        }
        boldBtn = Button(this@MainActivity).apply {
            text = "B"
            textSize = 13f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            minWidth = 0; minimumWidth = 0; minHeight = dp(32f); minimumHeight = dp(32f)
            setPadding(0, 0, 0, 0)
            setOnClickListener {
                store.activeBold = !store.activeBold
                updateBoldUI()
                gridView.setStickyBold(store.activeBold)
            }
        }
        updateBoldUI()
        r2.addView(boldBtn, LinearLayout.LayoutParams(dp(34f), dp(32f)).apply { rightMargin = dp(8f) })

        inks.forEach { c ->
            val dot = View(this@MainActivity).apply {
                setOnClickListener {
                    store.activeInk = c
                    updateInkUI()
                    gridView.setStickyInk(c)
                }
            }
            inkDots.add(dot)
            r2.addView(dot, LinearLayout.LayoutParams(dp(22f), dp(22f)).apply { rightMargin = dp(6f) })
        }
        updateInkUI()

        r2.addView(View(this@MainActivity), LinearLayout.LayoutParams(0, 1, 1f))

        backupTv = TextView(this@MainActivity).apply {
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.DKGRAY)
        }
        r2.addView(backupTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { rightMargin = dp(6f) })

        r2.addView(Button(this@MainActivity).apply {
            text = "Restore"
            textSize = 10f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#1E3A8A"))
            background = shape(Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), 2)
            minWidth = 0; minimumWidth = 0; minHeight = dp(28f); minimumHeight = dp(28f)
            setPadding(dp(6f), 0, dp(6f), 0)
            setOnClickListener {
                if (store.restoreFromBackup()) {
                    updateFontUI()
                    updateBoldUI()
                    updateInkUI()
                    gridView.refreshAll(true)
                    Toast.makeText(this@MainActivity, "Backup restored", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this@MainActivity, "Backup file nahi mili", Toast.LENGTH_SHORT).show()
                }
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28f)))

        addView(r2)
    }

    private fun updateFontUI() {
        fontBtns.forEach { (sz, b) ->
            val active = sz == store.fontSizeSp
            b.background = shape(if (active) Color.BLACK else Color.WHITE, if (active) Color.BLACK else Color.parseColor("#444444"), 3)
            b.setTextColor(if (active) Color.WHITE else Color.BLACK)
        }
    }

    private fun updateBoldUI() {
        val active = store.activeBold
        boldBtn.background = shape(if (active) Color.BLACK else Color.WHITE, if (active) Color.BLACK else Color.parseColor("#444444"), 3)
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
