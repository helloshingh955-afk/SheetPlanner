package com.abhishek.sheetplanner

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class MenuActivity : Activity(), TextToSpeech.OnInitListener {

    companion object {
        const val EXTRA_ACTIVE_COL = "active_col"
        const val EXTRA_ACTIVE_ROW = "active_row"
        const val EXTRA_HAS_ACTIVE = "has_active"
        const val EXTRA_LEFT_COL = "left_col"

        const val EXTRA_ACTION = "menu_action"
        const val ACTION_EXPORT_PNG = "export_png"
        const val EXTRA_PNG_COL = "png_col"

        private const val REQ_EXPORT_SAF = 2001
        private const val REQ_IMPORT_SAF = 2002
    }

    private lateinit var store: PlannerStore
    private val handler = Handler(Looper.getMainLooper())
    private val safExecutor = Executors.newSingleThreadExecutor()

    private var activeCol = 0
    private var activeRow = 0
    private var hasActive = false
    private var leftCol = 0

    // Dynamic UI refs
    private var pendingDays = 7
    private lateinit var pendingContainer: LinearLayout
    private val pendingTabBtns = ArrayList<Pair<Int, Button>>()
    private lateinit var reportTv: TextView
    private lateinit var backupInfoTv: TextView
    private lateinit var trashBtn: Button
    private lateinit var chipsContainer: LinearLayout
    private val cutoffBtns = ArrayList<Pair<Int, Button>>()
    private var repeatMode = 0 // 0=Daily, 1=Mon-Fri, 2=Weekly
    private var repeatSpan = 14
    private val repeatModeBtns = ArrayList<Pair<Int, Button>>()
    private val repeatSpanBtns = ArrayList<Pair<Int, Button>>()

    // Lazy Android TTS
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var pendingSpeakText: String? = null
    private var ttsSpeed = 1.0f
    private var ttsPitch = 1.0f
    private var ttsDayOffset = 0
    private val ttsDayBtns = ArrayList<Pair<Int, Button>>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = AppStore.get(this)

        activeCol = intent.getIntExtra(EXTRA_ACTIVE_COL, 0)
        activeRow = intent.getIntExtra(EXTRA_ACTIVE_ROW, 0)
        hasActive = intent.getBooleanExtra(EXTRA_HAS_ACTIVE, false)
        leftCol = intent.getIntExtra(EXTRA_LEFT_COL, 0)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#F1F5F9"))
        }

        root.addView(buildHeaderBar())

        val scroll = ScrollView(this).apply {
            isFillViewport = true
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10f), dp(8f), dp(10f), dp(18f))
        }

        body.addView(buildPendingCard())
        body.addView(buildProgressCard())
        body.addView(buildTtsCard())
        body.addView(buildRepeatCard())
        body.addView(buildChipsCard())
        body.addView(buildDisplayCard())
        body.addView(buildBackupCard())

        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)

        refreshAllCards()
    }

    override fun onPause() {
        super.onPause()
        store.saveStateAsync(force = false)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            tts?.stop()
            tts?.shutdown()
        } catch (_: Throwable) {}
        tts = null
        safExecutor.shutdown()
    }

    private fun dp(v: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics).toInt()

    private fun shape(bg: Int, stroke: Int, w: Int = 2, r: Float = 8f): GradientDrawable =
        GradientDrawable().apply {
            setColor(bg)
            setStroke(w, stroke)
            cornerRadius = r
        }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = shape(Color.WHITE, Color.parseColor("#CBD5E1"), 2, dp(8f).toFloat())
        setPadding(dp(10f), dp(9f), dp(10f), dp(10f))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(9f) }
    }

    private fun sectionTitle(txt: String): TextView = TextView(this).apply {
        text = txt
        textSize = 12.5f
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(Color.parseColor("#0F172A"))
        setPadding(0, 0, 0, dp(6f))
    }

    private fun smallBtn(
        label: String,
        bg: Int = Color.WHITE,
        stroke: Int = Color.parseColor("#64748B"),
        fg: Int = Color.parseColor("#0F172A"),
        onClick: () -> Unit
    ): Button = Button(this).apply {
        text = label
        textSize = 10.5f
        isAllCaps = false
        setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(fg)
        background = shape(bg, stroke, 2, dp(5f).toFloat())
        minWidth = 0; minimumWidth = 0
        minHeight = dp(32f); minimumHeight = dp(32f)
        setPadding(dp(9f), 0, dp(9f), 0)
        setOnClickListener { onClick() }
    }

    private fun buildHeaderBar(): View = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setBackgroundColor(Color.parseColor("#E2E8F0"))
        setPadding(dp(8f), dp(6f), dp(8f), dp(6f))

        addView(smallBtn("← Sheet", Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), Color.parseColor("#1E3A8A")) {
            finish()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)).apply { rightMargin = dp(10f) })

        addView(TextView(this@MenuActivity).apply {
            text = "Planner Menu"
            textSize = 14f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(Color.parseColor("#0F172A"))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        addView(TextView(this@MenuActivity).apply {
            text = "v8.0 Ultra"
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#475569"))
        })
    }

    // 1. Pending Focus View
    private fun buildPendingCard(): View = card().apply {
        val topRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        topRow.addView(sectionTitle("Pending Focus (Red / Yellow)"), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        addView(topRow)

        val tabRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6f))
        }
        listOf(1 to "Today", 7 to "7 Days", 30 to "30 Days").forEach { (days, lbl) ->
            val b = smallBtn(lbl) {
                pendingDays = days
                updatePendingTabsUI()
                rebuildPendingList()
            }
            pendingTabBtns.add(days to b)
            tabRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(29f)).apply { rightMargin = dp(5f) })
        }
        addView(tabRow)

        pendingContainer = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.VERTICAL
        }
        addView(pendingContainer)
    }

    private fun updatePendingTabsUI() {
        pendingTabBtns.forEach { (days, b) ->
            val active = days == pendingDays
            b.background = shape(
                if (active) Color.parseColor("#0F172A") else Color.WHITE,
                if (active) Color.parseColor("#0F172A") else Color.parseColor("#64748B"),
                2, dp(5f).toFloat()
            )
            b.setTextColor(if (active) Color.WHITE else Color.parseColor("#0F172A"))
        }
    }

    private fun rebuildPendingList() {
        pendingContainer.removeAllViews()
        val items = store.getPendingFocusItems(pendingDays)
        if (items.isEmpty()) {
            pendingContainer.addView(TextView(this).apply {
                text = "Koi Red / Yellow pending task nahi hai."
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#15803D"))
                setPadding(dp(2f), dp(4f), dp(2f), dp(2f))
            })
            return
        }

        val shown = items.take(40)
        shown.forEach { item ->
            val rowBg = if (item.bg == PlannerStore.COLOR_RED) Color.parseColor("#FEF2F2") else Color.parseColor("#FFFBEB")
            val rowStroke = if (item.bg == PlannerStore.COLOR_RED) Color.parseColor("#FCA5A5") else Color.parseColor("#FCD34D")
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = shape(rowBg, rowStroke, 2, dp(5f).toFloat())
                setPadding(dp(7f), dp(5f), dp(5f), dp(5f))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(4f) }
            }

            val dayTag = when (item.colOffset) {
                0 -> "Today"
                -1 -> "Yesterday"
                else -> DateMath.shortDate(item.epochDay)
            }
            val meta = if (item.timeLabel.isNotBlank()) "$dayTag • ${item.timeLabel}" else dayTag

            val txtBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setOnClickListener {
                    store.pendingJumpCol = item.colOffset
                    store.pendingJumpRow = item.row
                    finish()
                }
            }
            txtBox.addView(TextView(this).apply {
                text = meta
                textSize = 9.5f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#475569"))
            })
            txtBox.addView(TextView(this).apply {
                text = item.text
                textSize = 11f
                setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
                setTextColor(Color.parseColor("#0F172A"))
                maxLines = 2
            })
            row.addView(txtBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = dp(5f) })

            row.addView(smallBtn("Go", Color.WHITE, Color.parseColor("#64748B"), Color.parseColor("#0F172A")) {
                store.pendingJumpCol = item.colOffset
                store.pendingJumpRow = item.row
                finish()
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28f)).apply { rightMargin = dp(3f) })

            if (!store.readOnlyLock) {
                row.addView(smallBtn("Done", Color.parseColor("#DCFCE7"), Color.parseColor("#15803D"), Color.parseColor("#14532D")) {
                    val snap = store.getCellSnapshot(item.packedKey).copy(bg = PlannerStore.COLOR_GREEN)
                    store.setCellSnapshot(item.packedKey, snap, pushUndo = true)
                    refreshAllCards()
                }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(28f)))
            }
            pendingContainer.addView(row)
        }
        if (items.size > shown.size) {
            pendingContainer.addView(TextView(this).apply {
                text = "+${items.size - shown.size} more pending items"
                textSize = 10f
                typeface = Typeface.MONOSPACE
                setTextColor(Color.parseColor("#64748B"))
                setPadding(dp(2f), dp(2f), 0, 0)
            })
        }
    }

    // 2. Progress Report & Streaks
    private fun buildProgressCard(): View = card().apply {
        addView(sectionTitle("Progress Report & Streak"))
        reportTv = TextView(this@MenuActivity).apply {
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#1E293B"))
            setLineSpacing(dp(2f).toFloat(), 1.15f)
        }
        addView(reportTv)
    }

    private fun refreshProgressCard() {
        val rep = store.computeProgressReport()
        fun hrsLine(s: RangeStats): String {
            return if (s.totalMins > 0) {
                " | Hrs ${PlannerStore.formatHoursShort(s.greenMins).ifEmpty { "0m" }}/${PlannerStore.formatHoursShort(s.totalMins)}"
            } else ""
        }
        reportTv.text = buildString {
            append("TODAY (${DateMath.shortDate(store.todayEpochDay)})\n")
            append("G:${rep.today.green}  R:${rep.today.red}  Y:${rep.today.yellow}  (${rep.today.percent}%)${hrsLine(rep.today)}\n\n")
            append("LAST 7 DAYS\n")
            append("G:${rep.last7.green}  R:${rep.last7.red}  Y:${rep.last7.yellow}  (${rep.last7.percent}%)${hrsLine(rep.last7)}\n\n")
            append("LAST 30 DAYS\n")
            append("G:${rep.last30.green}  R:${rep.last30.red}  Y:${rep.last30.yellow}  (${rep.last30.percent}%)${hrsLine(rep.last30)}\n\n")
            append("Active Green Streak: ${rep.greenStreak}d  |  All-Green: ${rep.perfectStreak}d")
        }
    }

    // 3. Built-in TTS Read-Day
    private fun buildTtsCard(): View = card().apply {
        addView(sectionTitle("Read Day Aloud (TTS)"))

        val dayRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6f))
        }
        listOf(0 to "Today", leftCol to "Screen Day", 1 to "Tomorrow").distinctBy { it.second }.forEach { (off, lbl) ->
            val b = smallBtn(lbl) {
                ttsDayOffset = off
                updateTtsDayUI()
            }
            ttsDayBtns.add(off to b)
            dayRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(29f)).apply { rightMargin = dp(4f) })
        }
        addView(dayRow)
        updateTtsDayUI()

        val speedTv = TextView(this@MenuActivity).apply {
            text = "Speed: 1.0x"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
        }
        val speedBar = SeekBar(this@MenuActivity).apply {
            max = 14 // 0.6..2.0
            progress = 4
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    ttsSpeed = (6 + progress) / 10f
                    speedTv.text = "Speed: ${ttsSpeed}x"
                    tts?.setSpeechRate(ttsSpeed)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        val pitchTv = TextView(this@MenuActivity).apply {
            text = "Pitch: 1.0x"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
        }
        val pitchBar = SeekBar(this@MenuActivity).apply {
            max = 9 // 0.6..1.5
            progress = 4
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    ttsPitch = (6 + progress) / 10f
                    pitchTv.text = "Pitch: ${ttsPitch}x"
                    tts?.setPitch(ttsPitch)
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        addView(speedTv); addView(speedBar)
        addView(pitchTv); addView(pitchBar)

        val ctrlRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(4f), 0, 0)
        }
        ctrlRow.addView(smallBtn("Play Read-Day", Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), Color.parseColor("#1E3A8A")) {
            val txt = store.buildDaySpeechText(ttsDayOffset)
            speakText(txt)
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)).apply { rightMargin = dp(6f) })

        ctrlRow.addView(smallBtn("Stop", Color.parseColor("#FEE2E2"), Color.parseColor("#DC2626"), Color.parseColor("#991B1B")) {
            pendingSpeakText = null
            tts?.stop()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)))
        addView(ctrlRow)
    }

    private fun updateTtsDayUI() {
        ttsDayBtns.forEachIndexed { idx, (off, b) ->
            val active = (off == ttsDayOffset && !(idx == 1 && ttsDayOffset == 0 && ttsDayBtns.first().first == 0)) ||
                (idx == 0 && ttsDayOffset == 0)
            b.background = shape(
                if (active) Color.parseColor("#0F172A") else Color.WHITE,
                if (active) Color.parseColor("#0F172A") else Color.parseColor("#64748B"),
                2, dp(5f).toFloat()
            )
            b.setTextColor(if (active) Color.WHITE else Color.parseColor("#0F172A"))
        }
    }

    private fun speakText(text: String) {
        if (tts == null) {
            pendingSpeakText = text
            tts = TextToSpeech(this, this)
            toast("Starting TTS...")
            return
        }
        if (!ttsReady) {
            pendingSpeakText = text
            return
        }
        speakNow(text)
    }

    private fun speakNow(text: String) {
        try {
            val engine = tts ?: return
            engine.setSpeechRate(ttsSpeed)
            engine.setPitch(ttsPitch)
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "sheet_tts_day")
        } catch (_: Throwable) {
            toast("TTS playback error")
        }
    }

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            ttsReady = false
            toast("TTS engine available nahi hai")
            return
        }
        val engine = tts ?: return
        ttsReady = true
        try {
            val voices = engine.voices
            if (!voices.isNullOrEmpty()) {
                val male = voices.firstOrNull { v ->
                    val n = v.name.lowercase(Locale.US)
                    val lang = v.locale?.language ?: ""
                    (lang == "hi" || lang == "en") &&
                        (n.contains("male") || n.contains("-ind-") || n.contains("him")) &&
                        !n.contains("female")
                } ?: voices.firstOrNull { v ->
                    val n = v.name.lowercase(Locale.US)
                    val lang = v.locale?.language ?: ""
                    (lang == "hi" || lang == "en") && n.contains("male") && !n.contains("female")
                }
                if (male != null) engine.voice = male
            }
        } catch (_: Throwable) {}
        val queued = pendingSpeakText
        pendingSpeakText = null
        if (!queued.isNullOrEmpty()) speakNow(queued)
    }

    // 4. Repeat Task Generator
    private fun buildRepeatCard(): View = card().apply {
        addView(sectionTitle("Repeat Selected Task"))
        val validCell = hasActive && activeCol != PlannerStore.TIME_COL
        val cellText = if (validCell) store.getCellSnapshot(store.keyFor(activeCol, activeRow)).text.trim() else ""

        addView(TextView(this@MenuActivity).apply {
            text = if (validCell && cellText.isNotEmpty()) {
                "Cell (${DateMath.shortDate(store.todayEpochDay + activeCol)}, R${activeRow + 1}): \"$cellText\""
            } else {
                "Pehle sheet par kisi task cell par tap karein (ya long-press → Repeat)."
            }
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 0, 0, dp(6f))
        })

        val modeRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(5f))
        }
        listOf(0 to "Daily", 1 to "Mon–Fri", 2 to "Weekly").forEach { (m, lbl) ->
            val b = smallBtn(lbl) {
                repeatMode = m
                updateRepeatUI()
            }
            repeatModeBtns.add(m to b)
            modeRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(29f)).apply { rightMargin = dp(4f) })
        }
        addView(modeRow)

        val spanRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6f))
        }
        listOf(7 to "7d", 14 to "14d", 30 to "30d", 60 to "60d").forEach { (d, lbl) ->
            val b = smallBtn(lbl) {
                repeatSpan = d
                updateRepeatUI()
            }
            repeatSpanBtns.add(d to b)
            spanRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(29f)).apply { rightMargin = dp(4f) })
        }
        addView(spanRow)
        updateRepeatUI()

        addView(smallBtn("Generate Repeat Copies", Color.parseColor("#DCFCE7"), Color.parseColor("#15803D"), Color.parseColor("#14532D")) {
            if (store.readOnlyLock) {
                toast("Sheet locked hai — Lock OFF karein")
                return@smallBtn
            }
            if (!validCell || cellText.isEmpty()) {
                toast("Pehle sheet par koi task cell select karein")
                return@smallBtn
            }
            val n = store.repeatTask(activeCol, activeRow, repeatMode, repeatSpan)
            refreshAllCards()
            toast(if (n > 0) "$n empty slots filled" else "Agle cells pehle se bhare hain")
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)))
    }

    private fun updateRepeatUI() {
        repeatModeBtns.forEach { (m, b) ->
            val act = m == repeatMode
            b.background = shape(if (act) Color.parseColor("#0F172A") else Color.WHITE, if (act) Color.parseColor("#0F172A") else Color.parseColor("#64748B"), 2, dp(5f).toFloat())
            b.setTextColor(if (act) Color.WHITE else Color.parseColor("#0F172A"))
        }
        repeatSpanBtns.forEach { (d, b) ->
            val act = d == repeatSpan
            b.background = shape(if (act) Color.parseColor("#0F172A") else Color.WHITE, if (act) Color.parseColor("#0F172A") else Color.parseColor("#64748B"), 2, dp(5f).toFloat())
            b.setTextColor(if (act) Color.WHITE else Color.parseColor("#0F172A"))
        }
    }

    // 5. Quick Chips Manager
    private fun buildChipsCard(): View = card().apply {
        addView(sectionTitle("Quick Subject Chips (tap chip to remove)"))
        val hsv = HorizontalScrollView(this@MenuActivity).apply { isHorizontalScrollBarEnabled = false }
        chipsContainer = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6f))
        }
        hsv.addView(chipsContainer)
        addView(hsv)

        val addRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val input = EditText(this@MenuActivity).apply {
            hint = "New chip (e.g. Polity)"
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            setTextColor(Color.BLACK)
            setHintTextColor(Color.DKGRAY)
            background = shape(Color.parseColor("#F8FAFC"), Color.parseColor("#64748B"), 2, dp(5f).toFloat())
            setPadding(dp(8f), dp(4f), dp(8f), dp(4f))
        }
        addRow.addView(input, LinearLayout.LayoutParams(0, dp(34f), 1f).apply { rightMargin = dp(6f) })
        addRow.addView(smallBtn("+ Add", Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), Color.parseColor("#1E3A8A")) {
            val word = input.text.toString().trim()
            if (word.isEmpty()) return@smallBtn
            if (store.quickChips.any { it.equals(word, ignoreCase = true) }) {
                toast("Already added")
                return@smallBtn
            }
            store.quickChips.add(word)
            store.markDirty()
            store.bumpUiVersion()
            input.setText("")
            rebuildChipsList()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(34f)))
        addView(addRow)
    }

    private fun rebuildChipsList() {
        chipsContainer.removeAllViews()
        store.quickChips.forEach { chip ->
            val b = smallBtn("$chip ×", Color.parseColor("#F1F5F9"), Color.parseColor("#94A3B8"), Color.parseColor("#0F172A")) {
                store.quickChips.remove(chip)
                store.markDirty()
                store.bumpUiVersion()
                rebuildChipsList()
            }
            chipsContainer.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(29f)).apply { rightMargin = dp(5f) })
        }
    }

    // 6. Display, Sliders, Pin Row 1, Cutoff & Export PNG
    private fun buildDisplayCard(): View = card().apply {
        addView(sectionTitle("Display, Layout & Cutoff"))

        val fontTv = TextView(this@MenuActivity).apply {
            text = "Font Size: ${store.fontSizeSp.toInt()} sp"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
        }
        val fontBar = SeekBar(this@MenuActivity).apply {
            max = 12 // 10..22
            progress = (store.fontSizeSp.toInt() - 10).coerceIn(0, 12)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    store.fontSizeSp = (10 + progress).toFloat()
                    fontTv.text = "Font Size: ${store.fontSizeSp.toInt()} sp"
                    store.markDirty()
                    store.bumpUiVersion()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }

        val widthTv = TextView(this@MenuActivity).apply {
            text = "Column Width: ${(store.colWidthScale * 100).toInt()}%"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
        }
        val widthBar = SeekBar(this@MenuActivity).apply {
            max = 130 // 70%..200%
            progress = ((store.colWidthScale - 0.7f) * 100f).toInt().coerceIn(0, 130)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    store.colWidthScale = (70 + progress) / 100f
                    widthTv.text = "Column Width: ${(store.colWidthScale * 100).toInt()}%"
                    store.markDirty()
                    store.bumpUiVersion()
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
        }
        addView(fontTv); addView(fontBar)
        addView(widthTv); addView(widthBar)

        val freezeRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4f), 0, dp(6f))
        }
        freezeRow.addView(TextView(this@MenuActivity).apply {
            text = "Freeze / Pin Row 1 (Goal Row)"
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#0F172A"))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        freezeRow.addView(Switch(this@MenuActivity).apply {
            isChecked = store.freezeFirstRow
            setOnCheckedChangeListener { _, checked ->
                store.freezeFirstRow = checked
                store.markDirty()
                store.bumpUiVersion()
            }
        })
        addView(freezeRow)

        addView(TextView(this@MenuActivity).apply {
            text = "Day Start Cutoff:"
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 0, 0, dp(4f))
        })
        val cutoffRow = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(8f))
        }
        listOf(0 to "12 AM", 4 to "4 AM", 5 to "5 AM", 6 to "6 AM").forEach { (h, lbl) ->
            val b = smallBtn(lbl) {
                store.setDayCutoff(h)
                updateCutoffUI()
                refreshAllCards()
                toast("Day starts at $lbl")
            }
            cutoffBtns.add(h to b)
            cutoffRow.addView(b, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(29f)).apply { rightMargin = dp(4f) })
        }
        addView(cutoffRow)
        updateCutoffUI()

        val actRow = LinearLayout(this@MenuActivity).apply { orientation = LinearLayout.HORIZONTAL }
        actRow.addView(smallBtn("Reset Zoom 1.0x") {
            store.zoomScale = 1.0f
            store.markDirty()
            store.bumpUiVersion()
            toast("Zoom reset to 1.0x")
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)).apply { rightMargin = dp(6f) })

        actRow.addView(smallBtn("Export Week PNG", Color.parseColor("#EDE9FE"), Color.parseColor("#6D28D9"), Color.parseColor("#4C1D95")) {
            setResult(RESULT_OK, Intent().apply {
                putExtra(EXTRA_ACTION, ACTION_EXPORT_PNG)
                putExtra(EXTRA_PNG_COL, leftCol)
            })
            finish()
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)))
        addView(actRow)
    }

    private fun updateCutoffUI() {
        cutoffBtns.forEach { (h, b) ->
            val act = h == store.dayCutoffHour
            b.background = shape(if (act) Color.parseColor("#0F172A") else Color.WHITE, if (act) Color.parseColor("#0F172A") else Color.parseColor("#64748B"), 2, dp(5f).toFloat())
            b.setTextColor(if (act) Color.WHITE else Color.parseColor("#0F172A"))
        }
    }

    // 7. Single-File Overriding Monthly Backup (12th 12:00 AM + Manual) & Recycle Bin
    private fun buildBackupCard(): View = card().apply {
        addView(sectionTitle("Backup (Monthly 12th 12:00 AM Override)"))

        backupInfoTv = TextView(this@MenuActivity).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#334155"))
            setPadding(0, 0, 0, dp(7f))
        }
        addView(backupInfoTv)

        val r1 = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(5f))
        }
        r1.addView(smallBtn("Backup Now (Override)", Color.parseColor("#DCFCE7"), Color.parseColor("#15803D"), Color.parseColor("#14532D")) {
            store.runBackupOverrideAsync(markMonthlyYm = null) { _, msg ->
                refreshBackupInfo()
                toast(msg)
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)).apply { rightMargin = dp(5f) })

        r1.addView(smallBtn("Quick Restore", Color.parseColor("#DBEAFE"), Color.parseColor("#1D4ED8"), Color.parseColor("#1E3A8A")) {
            if (store.quickRestore()) {
                refreshAllCards()
                toast("Backup restored")
            } else {
                toast("Backup file nahi mili")
            }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(32f)))
        addView(r1)

        val r2 = LinearLayout(this@MenuActivity).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, dp(6f))
        }
        r2.addView(smallBtn("Export JSON (SAF)") { launchExportSaf() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)).apply { rightMargin = dp(5f) })
        r2.addView(smallBtn("Import JSON (SAF)") { launchImportSaf() },
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)))
        addView(r2)

        trashBtn = smallBtn("Recycle Bin (0)", Color.parseColor("#FEF3C7"), Color.parseColor("#B45309"), Color.parseColor("#78350F")) {
            showRecycleBinDialog()
        }
        addView(trashBtn, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(31f)))
    }

    private fun refreshBackupInfo() {
        val nextMs = BackupScheduler.nextTwelfthMidnightMillis()
        val nextStr = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.US).format(Date(nextMs))
        backupInfoTv.text = "Last Backup: ${store.backupStatusLabel()}\nNext Auto: $nextStr\nFile: ${PlannerStore.BACKUP_FILENAME} (single override)"
        trashBtn.text = "Recycle Bin (${store.trash.size})"
    }

    private fun showRecycleBinDialog() {
        if (store.trash.isEmpty()) {
            toast("Recycle Bin khali hai (30-day retention)")
            return
        }
        val labels = store.trash.map { tr ->
            val daysAgo = ((System.currentTimeMillis() - tr.deletedAt) / 86400000L).toInt()
            val age = if (daysAgo == 0) "today" else "${daysAgo}d ago"
            "[${tr.type.uppercase(Locale.US)}] ${tr.label} ($age)"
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
                            refreshAllCards()
                            toast(msg ?: "Restore failed")
                        } else {
                            store.deleteTrashEntry(entry.id)
                            refreshBackupInfo()
                            toast("Deleted permanently")
                        }
                    }
                    .show()
            }
            .setNeutralButton("Empty Bin") { _, _ ->
                store.emptyTrash()
                refreshBackupInfo()
                toast("Recycle Bin cleared")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun launchExportSaf() {
        try {
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/json"
                putExtra(Intent.EXTRA_TITLE, PlannerStore.BACKUP_FILENAME)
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

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return

        if (requestCode == REQ_EXPORT_SAF) {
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
        } else if (requestCode == REQ_IMPORT_SAF) {
            safExecutor.execute {
                val content = try {
                    contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                } catch (_: Throwable) { null }
                handler.post {
                    if (!content.isNullOrEmpty() && store.importFromJson(content)) {
                        refreshAllCards()
                        toast("Backup imported")
                    } else toast("Invalid backup file")
                }
            }
        }
    }

    private fun refreshAllCards() {
        updatePendingTabsUI()
        rebuildPendingList()
        refreshProgressCard()
        rebuildChipsList()
        updateCutoffUI()
        refreshBackupInfo()
    }
}
