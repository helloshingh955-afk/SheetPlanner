package com.abhishek.sheetplanner

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Editable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextWatcher
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.OverScroller
import java.util.Calendar
import java.util.LinkedHashMap
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

private data class CachedLayout(
    val text: String,
    val widthPx: Int,
    val textSizePx: Float,
    val bold: Boolean,
    val align: Layout.Alignment,
    val layout: StaticLayout
)

class PlannerGridView(
    context: Context,
    private val store: PlannerStore,
    private val onStateChanged: () -> Unit,
    private val onCellLongPress: (colOffset: Int, row: Int) -> Unit,
    private val onDateHeaderLongPress: (colOffset: Int) -> Unit,
    private val onTimeHeaderLongPress: () -> Unit,
    private val onSearchUpdated: () -> Unit
) : FrameLayout(context) {

    // Double-precision column scroll offset (0.0 = Today)
    private var scrollXCol = 0.0
    private var scrollYPos = 0f

    private var activeCol = 0
    private var activeRow = 0
    private var hasActiveCell = false

    private var pendingEditKey: String? = null
    private var pendingEditStart = CellSnapshot()
    private var suppressEditorCallback = false

    // Sparse height storage + prefix sum array
    private var rowHeights = FloatArray(1)
    private var rowPrefixSum = FloatArray(2)

    // True access-ordered LRU layout cache (evicts oldest entry, never clears everything!)
    private val maxLayoutCache = 800
    private val layoutCache = LinkedHashMap<String, CachedLayout>(256, 0.75f, true)
    private val headerCache = LinkedHashMap<Int, HeaderLabel>(128, 0.75f, true)
    private val maxHeaderCache = 400

    // Pre-allocated frame scratch buffers for zero-GC onDraw
    private var visColEpoch = IntArray(32)
    private var visColPrefix = Array(32) { "" }
    private var visColHeaders = arrayOfNulls<HeaderLabel>(32)
    private var gridLinesBuf = FloatArray(512)
    private val highlightPath = Path()
    private val scrollbarRect = RectF()
    private var lastScrollTimeMs = 0L

    private val timeRegex = Regex("^\\s*(\\d{1,2})(?::(\\d{2}))?\\s*([aApP][mM])?\\b")

    // Touch / Fling / Axis Lock
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var isDragging = false
    private var axisLock = 0
    private var flingAnchorCol = 0.0
    private var flingAnchorY = 0f
    private var isAnimatingScroll = false
    private var stoppedFlingOnDown = false
    private var lastScaleEndTime = 0L
    private val flingRangePx = 100000

    // Paints (zero allocation in onDraw)
    private val bgPaint = Paint().apply { style = Paint.Style.FILL }
    private val borderPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#333333")
    }
    private val monthDividerPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#0F172A")
    }
    private val activeBorderPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#1D4ED8")
    }
    private val matchPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#F59E0B")
    }
    private val activeMatchPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#DC2626")
    }
    private val searchWordPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#FDE047")
    }
    private val timeLinePaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#EF4444")
    }
    private val timeDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#EF4444")
    }
    private val scrollbarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.argb(125, 30, 41, 59)
    }
    private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
    }
    private val headerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        isFakeBoldText = true
        color = Color.BLACK
        textAlign = Paint.Align.CENTER
    }
    private val statPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
        isFakeBoldText = true
        textAlign = Paint.Align.CENTER
    }
    private val monthTopPaint = Paint().apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#0F766E")
    }

    private val searchRefreshRunnable = Runnable {
        if (store.searchQuery.isNotEmpty()) {
            store.rebuildSearchIndex(resetIndex = false)
            onSearchUpdated()
            invalidate()
        }
    }
    private val fadeScrollbarRunnable = Runnable { invalidate() }

    private val editor = EditText(context).apply {
        visibility = View.GONE
        background = null
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        isVerticalScrollBarEnabled = false
        includeFontPadding = true
        setLineSpacing(0f, 1.22f)
        gravity = Gravity.TOP or Gravity.START
    }

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.WHITE)

        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressEditorCallback || !hasActiveCell) return
                val key = store.keyFor(activeCol, activeRow)
                val txt = s?.toString() ?: ""
                store.setTextLive(key, txt)
                layoutCache.remove(key)
                updateSingleRowHeight(activeRow)
                positionEditor()
                ensureActiveCellVisible()
                invalidate()
                if (store.searchQuery.isNotEmpty()) {
                    removeCallbacks(searchRefreshRunnable)
                    postDelayed(searchRefreshRunnable, 200)
                }
                onStateChanged()
            }
        })
        addView(editor, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        rebuildRowHeightsAndPrefix()
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun timeColWidth(): Float = max(dp(56f), dp(78f) * store.zoomScale.coerceIn(0.75f, 1.35f))
    private fun headerHeight(): Float = dp(52f)
    private fun colWidth(): Float = max(dp(72f), dp(128f) * store.colWidthScale * store.zoomScale)
    private fun baseRowHeight(): Float = max(dp(44f), dp(62f) * store.zoomScale)

    fun currentLeftColOffset(): Int = floor(scrollXCol).toInt().coerceIn(PlannerStore.MIN_COL_OFFSET, PlannerStore.MAX_COL_OFFSET)

    private fun markScrollActive() {
        lastScrollTimeMs = SystemClock.uptimeMillis()
        removeCallbacks(fadeScrollbarRunnable)
        postDelayed(fadeScrollbarRunnable, 950L)
    }

    private fun getHeaderInfo(epochDay: Int): HeaderLabel {
        val cached = headerCache[epochDay]
        if (cached != null) return cached
        if (headerCache.size >= maxHeaderCache) {
            val it = headerCache.entries.iterator()
            if (it.hasNext()) { it.next(); it.remove() }
        }
        return DateMath.buildHeaderLabel(epochDay).also { headerCache[epochDay] = it }
    }

    private fun getOrBuildLayout(
        cacheKey: String,
        text: String,
        widthPx: Int,
        bold: Boolean,
        align: Layout.Alignment
    ): StaticLayout {
        val szPx = dp(store.fontSizeSp * store.zoomScale)
        val w = widthPx.coerceAtLeast(24)
        val existing = layoutCache[cacheKey]
        if (existing != null &&
            existing.text == text &&
            existing.widthPx == w &&
            existing.textSizePx == szPx &&
            existing.bold == bold &&
            existing.align == align
        ) {
            return existing.layout
        }
        if (layoutCache.size >= maxLayoutCache) {
            val it = layoutCache.entries.iterator()
            if (it.hasNext()) { it.next(); it.remove() }
        }
        textPaint.textSize = szPx
        textPaint.isFakeBoldText = bold
        val built = StaticLayout.Builder.obtain(text, 0, text.length, textPaint, w)
            .setAlignment(align)
            .setLineSpacing(0f, 1.22f)
            .setIncludePad(true)
            .build()
        textPaint.isFakeBoldText = false
        layoutCache[cacheKey] = CachedLayout(text, w, szPx, bold, align, built)
        return built
    }

    private fun measureRowHeight(row: Int): Float {
        val padX = dp(10f).toInt()
        val cellW = (colWidth() - padX).toInt()
        val timeW = (timeColWidth() - padX).toInt()
        var maxH = baseRowHeight()

        val keys = store.getNonEmptyTextKeysInRow(row)
        for (k in keys) {
            val txt = store.cellText[k] ?: continue
            if (txt.isEmpty()) continue
            val isTime = k.startsWith("t_")
            val w = if (isTime) timeW else cellW
            val align = if (isTime) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
            val lay = getOrBuildLayout(k, txt, w, store.cellBold[k] == true, align)
            val needed = lay.height + dp(16f)
            if (needed > maxH) maxH = needed
        }
        return maxH
    }

    private fun rebuildRowHeightsAndPrefix() {
        val n = store.rowCount.coerceAtLeast(1)
        if (rowHeights.size != n) rowHeights = FloatArray(n)
        if (rowPrefixSum.size != n + 1) rowPrefixSum = FloatArray(n + 1)
        rowPrefixSum[0] = 0f
        for (r in 0 until n) {
            val h = measureRowHeight(r)
            rowHeights[r] = h
            rowPrefixSum[r + 1] = rowPrefixSum[r] + h
        }
    }

    private fun updateSingleRowHeight(row: Int) {
        if (row < 0 || row >= store.rowCount || rowHeights.size != store.rowCount) {
            rebuildRowHeightsAndPrefix()
            return
        }
        val newH = measureRowHeight(row)
        val diff = newH - rowHeights[row]
        if (abs(diff) < 0.5f) return
        rowHeights[row] = newH
        for (i in (row + 1)..store.rowCount) rowPrefixSum[i] += diff
    }

    private fun rowTop(row: Int): Float =
        if (row in 0..store.rowCount && rowPrefixSum.size > row) rowPrefixSum[row] else 0f

    private fun rowHeightAt(row: Int): Float =
        if (row in 0 until rowHeights.size) rowHeights[row] else baseRowHeight()

    private fun totalRowsHeight(): Float =
        if (rowPrefixSum.size > store.rowCount) rowPrefixSum[store.rowCount] else 0f

    private fun clampScroll() {
        val cW = colWidth().toDouble()
        val viewW = (width - timeColWidth()).coerceAtLeast(1f).toDouble()
        val maxCol = PlannerStore.MAX_COL_OFFSET - (viewW / cW) + 1.0
        scrollXCol = scrollXCol.coerceIn(PlannerStore.MIN_COL_OFFSET.toDouble(), max(PlannerStore.MIN_COL_OFFSET.toDouble(), maxCol))

        val viewH = (height - headerHeight()).coerceAtLeast(1f)
        val maxY = max(0f, totalRowsHeight() - viewH)
        scrollYPos = scrollYPos.coerceIn(0f, maxY)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        clampScroll()
        if (hasActiveCell && editor.visibility == View.VISIBLE) {
            positionEditor()
            if (h < oldh) ensureActiveCellVisible()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        velocityTracker?.recycle()
        velocityTracker = null
        removeCallbacks(searchRefreshRunnable)
        removeCallbacks(fadeScrollbarRunnable)
    }

    override fun computeScroll() {
        if (isAnimatingScroll && scroller.computeScrollOffset()) {
            val cW = colWidth().toDouble()
            scrollXCol = flingAnchorCol + scroller.currX / cW
            scrollYPos = flingAnchorY + scroller.currY
            clampScroll()
            markScrollActive()
            if (hasActiveCell && editor.visibility == View.VISIBLE) positionEditor()
            postInvalidateOnAnimation()
        } else if (isAnimatingScroll) {
            isAnimatingScroll = false
        }
    }

    private fun stopFling() {
        if (!scroller.isFinished) scroller.abortAnimation()
        isAnimatingScroll = false
    }

    private fun smoothScrollTo(targetCol: Double, targetY: Float, durationMs: Int = 320) {
        stopFling()
        markScrollActive()
        val cW = colWidth().toDouble()
        val viewH = (height - headerHeight()).coerceAtLeast(1f)
        val clampedY = targetY.coerceIn(0f, max(0f, totalRowsHeight() - viewH))
        val clampedCol = targetCol.coerceIn(PlannerStore.MIN_COL_OFFSET.toDouble(), PlannerStore.MAX_COL_OFFSET.toDouble())

        val dxPx = ((clampedCol - scrollXCol) * cW).roundToInt()
        val dyPx = (clampedY - scrollYPos).roundToInt()
        if (abs(dxPx) > width * 6 || abs(dyPx) > height * 6 || (abs(dxPx) < 4 && abs(dyPx) < 4)) {
            scrollXCol = clampedCol
            scrollYPos = clampedY
            clampScroll()
            if (hasActiveCell && editor.visibility == View.VISIBLE) positionEditor()
            invalidate()
            return
        }
        flingAnchorCol = scrollXCol
        flingAnchorY = scrollYPos
        isAnimatingScroll = true
        scroller.startScroll(0, 0, dxPx, dyPx, durationMs)
        postInvalidateOnAnimation()
    }

    fun jumpToTodayInstant() {
        stopFling()
        scrollXCol = 0.0
        scrollYPos = 0f
        clampScroll()
        hideEditor()
        invalidate()
    }

    fun smoothScrollToToday() {
        commitPendingEdit()
        hideEditor()
        smoothScrollTo(0.0, 0f, 340)
    }

    fun jumpToEpochDay(epochDay: Int) {
        commitPendingEdit()
        hideEditor()
        val offset = (epochDay - store.todayEpochDay)
            .coerceIn(PlannerStore.MIN_COL_OFFSET, PlannerStore.MAX_COL_OFFSET)
        smoothScrollTo(offset.toDouble(), scrollYPos, 320)
    }

    fun jumpToMatch(match: SearchMatch?) {
        if (match == null) {
            invalidate()
            return
        }
        commitPendingEdit()
        hideEditor()
        val targetCol = if (match.colOffset == PlannerStore.TIME_COL) scrollXCol else match.colOffset - 0.25
        val targetY = max(0f, rowTop(match.row) - dp(36f))
        smoothScrollTo(targetCol, targetY, 280)
    }

    fun applyZoomAnchored(targetZoom: Float, focusScreenX: Float, focusScreenY: Float) {
        val prevZoom = store.zoomScale
        val nextZoom = NativeEngine.clampZoomSafe(targetZoom)
        if (abs(nextZoom - prevZoom) < 0.002f) return

        val prevTimeW = timeColWidth()
        val hH = headerHeight()
        val fx = (focusScreenX - prevTimeW).coerceAtLeast(0f).toDouble()
        val fy = (focusScreenY - hH).coerceAtLeast(0f)

        val anchorCol = scrollXCol + fx / colWidth().toDouble()
        val prevTotalH = totalRowsHeight().coerceAtLeast(1f)
        val anchorYRatio = (scrollYPos + fy) / prevTotalH

        store.zoomScale = nextZoom
        layoutCache.clear()
        rebuildRowHeightsAndPrefix()

        val newColW = colWidth().toDouble()
        val newTotalH = totalRowsHeight().coerceAtLeast(1f)
        scrollXCol = anchorCol - fx / newColW
        scrollYPos = anchorYRatio * newTotalH - fy
        clampScroll()
        markScrollActive()

        if (hasActiveCell && editor.visibility == View.VISIBLE) {
            editor.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(store.fontSizeSp * store.zoomScale))
            positionEditor()
        }
        invalidate()
    }

    fun zoomByDelta(delta: Float) {
        val cx = timeColWidth() + (width - timeColWidth()) * 0.5f
        val cy = headerHeight() + (height - headerHeight()) * 0.5f
        applyZoomAnchored(store.zoomScale + delta, cx, cy)
        onStateChanged()
    }

    fun resetZoomAnchored(fx: Float, fy: Float) {
        applyZoomAnchored(1.0f, fx, fy)
        onStateChanged()
    }

    fun commitPendingEdit() {
        val key = pendingEditKey ?: return
        val cur = store.getCellSnapshot(key)
        store.recordTextUndoIfChanged(key, pendingEditStart, cur)
        pendingEditStart = cur
    }

    fun addRowAndScroll() {
        if (store.readOnlyLock) return
        commitPendingEdit()
        val newRow = store.addRow()
        rebuildRowHeightsAndPrefix()
        val maxY = max(0f, totalRowsHeight() - (height - headerHeight()))
        scrollYPos = maxY
        val targetCol = if (hasActiveCell && activeCol != PlannerStore.TIME_COL) activeCol else floor(scrollXCol).toInt()
        openCell(targetCol, newRow)
        invalidate()
        onStateChanged()
    }

    fun applyBoxColorToActive(color: Int) {
        store.activeBoxColor = color
        if (store.readOnlyLock) return
        if (!store.stampMode && hasActiveCell) {
            commitPendingEdit()
            val key = store.keyFor(activeCol, activeRow)
            val snap = store.getCellSnapshot(key).copy(bg = color)
            store.setCellSnapshot(key, snap, pushUndo = true)
            pendingEditStart = snap
            invalidate()
            onStateChanged()
        }
    }

    fun setStickyBold(bold: Boolean) {
        store.activeBold = bold
        if (store.readOnlyLock) return
        if (hasActiveCell) {
            commitPendingEdit()
            val key = store.keyFor(activeCol, activeRow)
            val snap = store.getCellSnapshot(key).copy(bold = bold)
            store.setCellSnapshot(key, snap, pushUndo = true)
            pendingEditStart = snap
            layoutCache.remove(key)
            editor.setTypeface(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
            updateSingleRowHeight(activeRow)
            positionEditor()
            invalidate()
            onStateChanged()
        }
    }

    fun setStickyInk(color: Int) {
        store.activeInk = color
        if (store.readOnlyLock) return
        if (hasActiveCell) {
            commitPendingEdit()
            val key = store.keyFor(activeCol, activeRow)
            val snap = store.getCellSnapshot(key).copy(ink = color)
            store.setCellSnapshot(key, snap, pushUndo = true)
            pendingEditStart = snap
            editor.setTextColor(color)
            invalidate()
            onStateChanged()
        }
    }

    fun refreshAll(hideKeyboard: Boolean = false) {
        if (hideKeyboard) {
            commitPendingEdit()
            hideEditor()
        }
        if (activeRow >= store.rowCount) {
            activeRow = (store.rowCount - 1).coerceAtLeast(0)
            hasActiveCell = false
        }
        headerCache.clear()
        layoutCache.clear()
        rebuildRowHeightsAndPrefix()
        clampScroll()
        if (hasActiveCell && editor.visibility == View.VISIBLE && !store.readOnlyLock) {
            val key = store.keyFor(activeCol, activeRow)
            val snap = store.getCellSnapshot(key)
            suppressEditorCallback = true
            editor.setText(snap.text)
            suppressEditorCallback = false
            pendingEditKey = key
            pendingEditStart = snap
            editor.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(store.fontSizeSp * store.zoomScale))
            editor.setTextColor(snap.ink ?: PlannerStore.COLOR_DEFAULT_INK)
            editor.setTypeface(Typeface.MONOSPACE, if (snap.bold == true) Typeface.BOLD else Typeface.NORMAL)
            positionEditor()
        }
        invalidate()
    }

    fun hideEditor() {
        commitPendingEdit()
        pendingEditKey = null
        editor.visibility = View.GONE
        editor.clipBounds = null
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun hitTestCell(x: Float, y: Float): Pair<Int, Int>? {
        val tW = timeColWidth()
        val hH = headerHeight()
        if (y < hH) return null
        val col = if (x < tW) {
            PlannerStore.TIME_COL
        } else {
            floor(scrollXCol + (x - tW) / colWidth().toDouble()).toInt()
                .coerceIn(PlannerStore.MIN_COL_OFFSET, PlannerStore.MAX_COL_OFFSET)
        }
        val contentY = scrollYPos + (y - hH)
        val row = NativeEngine.findRowForYSafe(rowPrefixSum, store.rowCount, contentY)
        return col to row
    }

    private fun ensureActiveCellVisible() {
        if (!hasActiveCell) return
        val hH = headerHeight()
        val rTop = rowTop(activeRow)
        val rBot = rTop + rowHeightAt(activeRow)
        val visBot = scrollYPos + (height - hH)
        if (rBot > visBot - dp(6f)) {
            scrollYPos = rBot - (height - hH) + dp(12f)
            clampScroll()
            positionEditor()
            invalidate()
        } else if (rTop < scrollYPos) {
            scrollYPos = max(0f, rTop - dp(6f))
            clampScroll()
            positionEditor()
            invalidate()
        }
    }

    private fun openCell(col: Int, row: Int) {
        if (store.readOnlyLock) return
        commitPendingEdit()
        activeCol = if (col == PlannerStore.TIME_COL) PlannerStore.TIME_COL
                    else NativeEngine.clampIndexSafe(col, PlannerStore.MIN_COL_OFFSET, PlannerStore.MAX_COL_OFFSET)
        activeRow = NativeEngine.clampIndexSafe(row, 0, store.rowCount - 1)
        hasActiveCell = true

        val key = store.keyFor(activeCol, activeRow)
        var snap = store.getCellSnapshot(key)
        pendingEditKey = key
        pendingEditStart = snap

        if (snap.text.isEmpty() && (snap.bold == null || snap.ink == null)) {
            snap = snap.copy(
                bold = snap.bold ?: store.activeBold,
                ink = snap.ink ?: store.activeInk
            )
            store.setCellSnapshot(key, snap, pushUndo = false)
        }

        suppressEditorCallback = true
        editor.setText(snap.text)
        editor.setSelection(editor.text.length)
        suppressEditorCallback = false

        val pad = dp(5f).toInt()
        editor.setPadding(pad, pad, pad, pad)
        editor.gravity = if (activeCol == PlannerStore.TIME_COL) Gravity.CENTER else (Gravity.TOP or Gravity.START)
        editor.hint = if (activeCol == PlannerStore.TIME_COL) "Time..." else ""
        editor.setTextColor(snap.ink ?: PlannerStore.COLOR_DEFAULT_INK)
        editor.setTypeface(Typeface.MONOSPACE, if (snap.bold == true) Typeface.BOLD else Typeface.NORMAL)
        editor.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(store.fontSizeSp * store.zoomScale))

        updateSingleRowHeight(activeRow)
        ensureActiveCellVisible()
        positionEditor()
        if (editor.visibility == View.VISIBLE) {
            editor.requestFocus()
            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
        }
        invalidate()
    }

    // GPU-only positioning using translationX / translationY — zero layout passes during scrolling!
    private fun positionEditor() {
        val tW = timeColWidth()
        val hH = headerHeight()
        val cW = colWidth()
        val rTop = rowTop(activeRow) - scrollYPos + hH
        val rH = rowHeightAt(activeRow)
        val left = if (activeCol == PlannerStore.TIME_COL) 0f
                   else (tW + ((activeCol - scrollXCol) * cW).toFloat())
        val w = if (activeCol == PlannerStore.TIME_COL) tW else cW

        val completelyOut = (rTop + rH <= hH) || (rTop >= height) ||
            (activeCol != PlannerStore.TIME_COL && (left + w <= tW)) || (left >= width)
        if (completelyOut) {
            editor.visibility = View.GONE
            editor.clipBounds = null
            return
        }

        editor.visibility = View.VISIBLE
        val targetW = w.toInt().coerceAtLeast(40)
        val targetH = rH.toInt().coerceAtLeast(44)
        val lp = editor.layoutParams as LayoutParams
        if (lp.width != targetW || lp.height != targetH || lp.leftMargin != 0 || lp.topMargin != 0) {
            lp.width = targetW
            lp.height = targetH
            lp.leftMargin = 0
            lp.topMargin = 0
            editor.layoutParams = lp
        }
        editor.translationX = left
        editor.translationY = rTop

        val minLeft = if (activeCol == PlannerStore.TIME_COL) 0f else tW
        val clipL = (minLeft - left).toInt().coerceAtLeast(0)
        val clipT = (hH - rTop).toInt().coerceAtLeast(0)
        val clipR = (width - left).toInt().coerceAtMost(targetW)
        val clipB = (height - rTop).toInt().coerceAtMost(targetH)
        editor.clipBounds = if (clipL > 0 || clipT > 0 || clipR < targetW || clipB < targetH) {
            Rect(clipL, clipT, clipR, clipB)
        } else {
            null
        }
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            stopFling()
            applyZoomAnchored(store.zoomScale * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            lastScaleEndTime = SystemClock.uptimeMillis()
            onStateChanged()
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            if (stoppedFlingOnDown) return true
            if (SystemClock.uptimeMillis() - lastScaleEndTime < 140L) return true
            val hit = hitTestCell(e.x, e.y) ?: return true
            if (store.readOnlyLock) {
                hideEditor()
                activeCol = hit.first
                activeRow = hit.second
                hasActiveCell = true
                invalidate()
                return true
            }
            if (store.stampMode) {
                commitPendingEdit()
                hideEditor()
                activeCol = hit.first
                activeRow = hit.second
                hasActiveCell = true
                val key = store.keyFor(hit.first, hit.second)
                val snap = store.getCellSnapshot(key).copy(bg = store.activeBoxColor)
                store.setCellSnapshot(key, snap, pushUndo = true)
                invalidate()
                onStateChanged()
            } else {
                openCell(hit.first, hit.second)
            }
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (e.y < headerHeight()) {
                resetZoomAnchored(e.x, e.y)
                return true
            }
            return false
        }

        override fun onLongPress(e: MotionEvent) {
            if (scaleDetector.isInProgress || isDragging) return
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            val tW = timeColWidth()
            val hH = headerHeight()
            if (e.y < hH) {
                if (e.x < tW) {
                    onTimeHeaderLongPress()
                } else {
                    val col = floor(scrollXCol + (e.x - tW) / colWidth().toDouble()).toInt()
                        .coerceIn(PlannerStore.MIN_COL_OFFSET, PlannerStore.MAX_COL_OFFSET)
                    onDateHeaderLongPress(col)
                }
                return
            }
            val hit = hitTestCell(e.x, e.y) ?: return
            commitPendingEdit()
            activeCol = hit.first
            activeRow = hit.second
            hasActiveCell = true
            hideEditor()
            invalidate()
            onCellLongPress(hit.first, hit.second)
        }
    })

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        return ev.pointerCount >= 2 || scaleDetector.isInProgress
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (velocityTracker == null) velocityTracker = VelocityTracker.obtain()
        velocityTracker?.addMovement(event)
        scaleDetector.onTouchEvent(event)

        val action = event.actionMasked
        if (action == MotionEvent.ACTION_DOWN) {
            stoppedFlingOnDown = isAnimatingScroll || !scroller.isFinished
            stopFling()
            downX = event.x; downY = event.y
            lastX = event.x; lastY = event.y
            isDragging = false
            axisLock = 0
            gestureDetector.onTouchEvent(event)
            return true
        }

        if (event.pointerCount >= 2 || scaleDetector.isInProgress) {
            isDragging = true
            return true
        }

        gestureDetector.onTouchEvent(event)

        when (action) {
            MotionEvent.ACTION_MOVE -> {
                if (SystemClock.uptimeMillis() - lastScaleEndTime < 120L) {
                    lastX = event.x; lastY = event.y
                    return true
                }
                val totalDx = event.x - downX
                val totalDy = event.y - downY
                if (!isDragging && hypot(totalDx.toDouble(), totalDy.toDouble()) > touchSlop) {
                    isDragging = true
                    axisLock = when {
                        abs(totalDx) > abs(totalDy) * 1.6f -> 1
                        abs(totalDy) > abs(totalDx) * 1.6f -> 2
                        else -> 3
                    }
                }
                if (isDragging) {
                    var dx = event.x - lastX
                    var dy = event.y - lastY
                    if (axisLock == 1) dy = 0f
                    if (axisLock == 2) dx = 0f
                    scrollXCol -= dx / colWidth().toDouble()
                    scrollYPos -= dy
                    clampScroll()
                    markScrollActive()
                    if (hasActiveCell && editor.visibility == View.VISIBLE) positionEditor()
                    invalidate()
                }
                lastX = event.x
                lastY = event.y
            }

            MotionEvent.ACTION_UP -> {
                if (isDragging && SystemClock.uptimeMillis() - lastScaleEndTime > 120L) {
                    velocityTracker?.computeCurrentVelocity(1000)
                    var vx = velocityTracker?.xVelocity ?: 0f
                    var vy = velocityTracker?.yVelocity ?: 0f
                    if (axisLock == 1) vy = 0f
                    if (axisLock == 2) vx = 0f
                    if (hypot(vx.toDouble(), vy.toDouble()) > 160.0) {
                        flingAnchorCol = scrollXCol
                        flingAnchorY = scrollYPos
                        isAnimatingScroll = true
                        scroller.fling(
                            0, 0,
                            (-vx).toInt(), (-vy).toInt(),
                            -flingRangePx, flingRangePx,
                            -flingRangePx, flingRangePx
                        )
                        markScrollActive()
                        postInvalidateOnAnimation()
                    }
                }
                velocityTracker?.clear()
                isDragging = false
                axisLock = 0
                stoppedFlingOnDown = false
            }

            MotionEvent.ACTION_CANCEL -> {
                velocityTracker?.clear()
                isDragging = false
                axisLock = 0
                stoppedFlingOnDown = false
            }
        }
        return true
    }

    private fun parseTimeMinutes(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val m = timeRegex.find(text) ?: return null
        var hour = m.groupValues[1].toIntOrNull() ?: return null
        val minStr = m.groupValues[2]
        val ampm = m.groupValues[3].lowercase()
        val hasColon = minStr.isNotEmpty()
        val hasAmPm = ampm.isNotEmpty()
        if (!hasColon && !hasAmPm) return null
        val min = if (hasColon) (minStr.toIntOrNull() ?: return null) else 0
        if (min !in 0..59) return null
        if (hasAmPm) {
            if (hour !in 1..12) return null
            if (ampm == "am") {
                if (hour == 12) hour = 0
            } else {
                if (hour != 12) hour += 12
            }
        } else {
            if (hour !in 0..23) return null
        }
        var total = hour * 60 + min
        if (store.dayCutoffHour > 0 && total < store.dayCutoffHour * 60) {
            total += 1440
        }
        return total
    }

    private fun currentMinutesAdjusted(): Int {
        val cal = Calendar.getInstance()
        var total = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        if (store.dayCutoffHour > 0 && total < store.dayCutoffHour * 60) {
            total += 1440
        }
        return total
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val tW = timeColWidth()
        val hH = headerHeight()
        val cW = colWidth()
        val viewW = width.toFloat()
        val bodyBottom = height.toFloat()

        borderPaint.strokeWidth = max(2f, dp(1.2f))
        monthDividerPaint.strokeWidth = max(4f, dp(2.6f))
        activeBorderPaint.strokeWidth = max(4f, dp(2.3f))
        matchPaint.strokeWidth = max(4f, dp(2.4f))
        activeMatchPaint.strokeWidth = max(5f, dp(3.2f))
        timeLinePaint.strokeWidth = max(3f, dp(1.8f))

        val firstCol = floor(scrollXCol).toInt().coerceAtLeast(PlannerStore.MIN_COL_OFFSET)
        val subOffsetPx = ((scrollXCol - firstCol) * cW).toFloat()
        val visibleCols = ceil((viewW - tW + subOffsetPx) / cW).toInt() + 1
        val lastCol = (firstCol + visibleCols).coerceAtMost(PlannerStore.MAX_COL_OFFSET)
        val visColCount = (lastCol - firstCol + 1).coerceAtLeast(0)

        // Precompute visible column metadata once per frame (eliminates nested date formatting)
        if (visColEpoch.size < visColCount) {
            val cap = max(visColCount, visColEpoch.size * 2)
            visColEpoch = IntArray(cap)
            visColPrefix = Array(cap) { "" }
            visColHeaders = arrayOfNulls(cap)
        }
        for (i in 0 until visColCount) {
            val ed = store.todayEpochDay + firstCol + i
            visColEpoch[i] = ed
            visColPrefix[i] = store.getDateKeyCached(ed) + "_"
            visColHeaders[i] = getHeaderInfo(ed)
        }

        val firstRow = NativeEngine.findRowForYSafe(rowPrefixSum, store.rowCount, scrollYPos)
        val drawStartY = hH - (scrollYPos - rowTop(firstRow))
        val activeMatchKey = store.currentMatch()?.key
        val hasSearch = store.searchQuery.isNotEmpty()
        var gridBottomY = drawStartY
        var visRowCount = 0

        // 1. Date Body Cell Backgrounds, Text, Highlights (clipped right of Time col)
        canvas.save()
        canvas.clipRect(tW, hH, viewW, bodyBottom)
        var curY = drawStartY
        var selectedRectLeft = -1f; var selectedRectTop = -1f; var selectedRectRight = -1f; var selectedRectBot = -1f
        var todayColLeft = -1f

        for (r in firstRow until store.rowCount) {
            val rh = rowHeightAt(r)
            if (curY > bodyBottom) break
            visRowCount++
            val rowStr = r.toString()

            for (i in 0 until visColCount) {
                val c = firstCol + i
                val left = tW + i * cW - subOffsetPx
                val right = left + cW
                if (c == 0) todayColLeft = left
                val key = visColPrefix[i] + rowStr

                val bg = store.cellBg[key]
                if (bg != null && bg != Color.WHITE) {
                    bgPaint.color = bg
                    canvas.drawRect(left, curY, right, curY + rh, bgPaint)
                }

                val isSelected = hasActiveCell && activeCol == c && activeRow == r
                val isEditing = isSelected && editor.visibility == View.VISIBLE
                if (isSelected) {
                    selectedRectLeft = left; selectedRectTop = curY
                    selectedRectRight = right; selectedRectBot = curY + rh
                }

                val txt = store.cellText[key]
                if (!isEditing && !txt.isNullOrEmpty()) {
                    drawCachedCellText(
                        canvas, key, txt, left, curY, cW, rh, false,
                        store.cellInk[key] ?: PlannerStore.COLOR_DEFAULT_INK,
                        store.cellBold[key] == true, hasSearch
                    )
                }

                if (hasSearch && store.searchMatchKeys.contains(key)) {
                    val p = if (key == activeMatchKey) activeMatchPaint else matchPaint
                    canvas.drawRect(left + 2f, curY + 2f, right - 2f, curY + rh - 2f, p)
                }
            }
            curY += rh
        }
        gridBottomY = curY.coerceAtMost(bodyBottom)

        // Single-pass batched gridlines (drastically faster than per-cell drawRect!)
        val linesNeeded = (visColCount + 1 + visRowCount + 1) * 4
        if (gridLinesBuf.size < linesNeeded) gridLinesBuf = FloatArray(linesNeeded * 2)
        var li = 0
        for (i in 0..visColCount) {
            val x = tW + i * cW - subOffsetPx
            gridLinesBuf[li++] = x; gridLinesBuf[li++] = hH
            gridLinesBuf[li++] = x; gridLinesBuf[li++] = gridBottomY
        }
        var ly = drawStartY
        for (step in 0..visRowCount) {
            gridLinesBuf[li++] = tW; gridLinesBuf[li++] = ly
            gridLinesBuf[li++] = viewW; gridLinesBuf[li++] = ly
            if (step < visRowCount && firstRow + step < store.rowCount) {
                ly += rowHeightAt(firstRow + step)
            }
        }
        canvas.drawLines(gridLinesBuf, 0, li, borderPaint)

        // Month dividers (day == 1)
        for (i in 0 until visColCount) {
            if (visColHeaders[i]?.day == 1) {
                val x = tW + i * cW - subOffsetPx
                canvas.drawLine(x, hH, x, gridBottomY, monthDividerPaint)
            }
        }

        // Live current-time indicator inside Today's column (if Time column uses clock formats)
        if (todayColLeft >= tW - cW && todayColLeft <= viewW) {
            val nowMins = currentMinutesAdjusted()
            var lineY = -1f
            var yScan = drawStartY
            for (r in firstRow until store.rowCount) {
                val rh = rowHeightAt(r)
                if (yScan > bodyBottom) break
                val t1 = parseTimeMinutes(store.cellText["t_$r"])
                if (t1 != null) {
                    val t2 = if (r + 1 < store.rowCount) parseTimeMinutes(store.cellText["t_${r + 1}"]) else null
                    if (t2 != null && t2 > t1 && nowMins in t1..t2) {
                        val frac = (nowMins - t1).toFloat() / (t2 - t1).toFloat()
                        lineY = yScan + frac * rh
                        break
                    } else if (t2 == null && nowMins in t1 until (t1 + 60)) {
                        val frac = (nowMins - t1).toFloat() / 60f
                        lineY = yScan + frac * rh
                        break
                    }
                }
                yScan += rh
            }
            if (lineY in hH..bodyBottom) {
                val xStart = max(tW, todayColLeft)
                val xEnd = (todayColLeft + cW).coerceAtMost(viewW)
                if (xEnd > xStart) {
                    canvas.drawLine(xStart, lineY, xEnd, lineY, timeLinePaint)
                    canvas.drawCircle(xStart + dp(3f), lineY, dp(3f), timeDotPaint)
                }
            }
        }

        if (selectedRectRight > selectedRectLeft) {
            canvas.drawRect(selectedRectLeft + 1f, selectedRectTop + 1f, selectedRectRight - 1f, selectedRectBot - 1f, activeBorderPaint)
        }
        canvas.restore()

        // 2. Sticky Time Column ON TOP
        canvas.save()
        canvas.clipRect(0f, hH, tW, bodyBottom)
        curY = drawStartY
        for (r in firstRow until store.rowCount) {
            val rh = rowHeightAt(r)
            if (curY > bodyBottom) break
            val tKey = "t_$r"
            val isSelected = hasActiveCell && activeCol == PlannerStore.TIME_COL && activeRow == r
            val isEditing = isSelected && editor.visibility == View.VISIBLE

            bgPaint.color = store.cellBg[tKey] ?: Color.parseColor("#F3D8FF")
            canvas.drawRect(0f, curY, tW, curY + rh, bgPaint)
            canvas.drawRect(0f, curY, tW, curY + rh, if (isSelected) activeBorderPaint else borderPaint)

            if (!isEditing) {
                val raw = store.cellText[tKey]
                val tTxt = if (raw.isNullOrEmpty()) "Time..." else raw
                val ink = if (raw.isNullOrEmpty()) Color.parseColor("#666666")
                          else (store.cellInk[tKey] ?: PlannerStore.COLOR_DEFAULT_INK)
                drawCachedCellText(canvas, tKey, tTxt, 0f, curY, tW, rh, true, ink, store.cellBold[tKey] == true, hasSearch)
            }
            if (hasSearch && store.searchMatchKeys.contains(tKey)) {
                val p = if (tKey == activeMatchKey) activeMatchPaint else matchPaint
                canvas.drawRect(2f, curY + 2f, tW - 2f, curY + rh - 2f, p)
            }
            curY += rh
        }
        canvas.restore()

        // 3. Sticky Date Headers (auto-compact label when zoomed out narrow)
        val useShort = cW < dp(88f)
        headerPaint.textSize = if (useShort) dp(10f) else dp(11f)
        statPaint.textSize = dp(9.2f)
        canvas.save()
        canvas.clipRect(tW, 0f, viewW, hH)
        for (i in 0 until visColCount) {
            val c = firstCol + i
            val ed = visColEpoch[i]
            val info = visColHeaders[i] ?: continue
            val left = tW + i * cW - subOffsetPx
            val right = left + cW
            val midX = (left + right) * 0.5f
            val isToday = c == 0

            bgPaint.color = when {
                isToday -> Color.parseColor("#BAE6FD")
                info.day == 1 -> Color.parseColor("#A7F3D0")
                else -> Color.parseColor("#BCE8CF")
            }
            canvas.drawRect(left, 0f, right, hH, bgPaint)
            if (info.day == 1) canvas.drawRect(left, 0f, right, dp(3.5f), monthTopPaint)
            canvas.drawRect(left, 0f, right, hH, borderPaint)
            if (info.day == 1) canvas.drawLine(left, 0f, left, hH, monthDividerPaint)

            val dateText = if (useShort) info.line2Short else info.line2
            val stats = store.getColStats(ed)
            if (stats != null && stats[0] > 0) {
                canvas.drawText(info.dayOfWeek, midX, hH * 0.30f, headerPaint)
                canvas.drawText(dateText, midX, hH * 0.60f, headerPaint)
                val total = stats[0]
                val green = stats[1]
                statPaint.color = if (green == total) Color.parseColor("#14532D") else Color.parseColor("#334155")
                canvas.drawText("$green/$total", midX, hH * 0.88f, statPaint)
            } else {
                canvas.drawText(info.dayOfWeek, midX, hH * 0.42f, headerPaint)
                canvas.drawText(dateText, midX, hH * 0.78f, headerPaint)
            }
        }
        canvas.restore()

        // 4. Sticky Top-Left Time Header
        bgPaint.color = Color.parseColor("#E9B9FF")
        canvas.drawRect(0f, 0f, tW, hH, bgPaint)
        canvas.drawRect(0f, 0f, tW, hH, borderPaint)
        headerPaint.textSize = dp(11f)
        canvas.drawText("Time", tW * 0.5f, hH * 0.58f, headerPaint)

        // 5. Auto-fading Scrollbar Indicator
        val nowMs = SystemClock.uptimeMillis()
        val elapsed = nowMs - lastScrollTimeMs
        if (isDragging || isAnimatingScroll || elapsed < 900L) {
            val alpha = if (isDragging || isAnimatingScroll || elapsed < 500L) 125
                        else ((900L - elapsed) * 125 / 400L).toInt().coerceIn(0, 125)
            scrollbarPaint.alpha = alpha
            val totalH = totalRowsHeight()
            val visH = bodyBottom - hH
            if (totalH > visH + 4f && visH > dp(40f)) {
                val thumbH = max(dp(26f), (visH / totalH) * visH)
                val maxScroll = max(1f, totalH - visH)
                val thumbTop = hH + (scrollYPos / maxScroll) * (visH - thumbH)
                val wBar = dp(3.5f)
                scrollbarRect.set(viewW - wBar - dp(2f), thumbTop, viewW - dp(2f), thumbTop + thumbH)
                canvas.drawRoundRect(scrollbarRect, wBar, wBar, scrollbarPaint)
            }
            if (!isDragging && !isAnimatingScroll && elapsed < 900L) {
                postInvalidateDelayed(40L)
            }
        }
    }

    private fun drawCachedCellText(
        canvas: Canvas,
        cacheKey: String,
        text: String,
        left: Float,
        top: Float,
        w: Float,
        h: Float,
        isTime: Boolean,
        ink: Int,
        bold: Boolean,
        hasSearch: Boolean
    ) {
        val pad = dp(5f)
        val align = if (isTime) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
        val isHint = isTime && text == "Time..."
        val keyForCache = if (isHint) "__TIME_HINT__" else cacheKey
        val layout = getOrBuildLayout(keyForCache, text, (w - pad * 2f).toInt(), bold, align)
        textPaint.color = ink
        canvas.save()
        canvas.clipRect(left + 1f, top + 1f, left + w - 1f, top + h - 1f)
        val yOffset = if (isTime && layout.height < h) (h - layout.height) * 0.5f else pad
        canvas.translate(left + pad, top + yOffset)

        // Exact matching word yellow highlight (works for English & Hindi Unicode)
        if (hasSearch && !isHint && store.searchMatchKeys.contains(cacheKey)) {
            val q = store.searchQuery
            val maxLen = layout.text.length
            var from = 0
            while (from < text.length && from < maxLen) {
                val idx = text.indexOf(q, from, ignoreCase = true)
                if (idx < 0) break
                val end = (idx + q.length).coerceAtMost(maxLen)
                if (end > idx) {
                    highlightPath.reset()
                    layout.getSelectionPath(idx, end, highlightPath)
                    canvas.drawPath(highlightPath, searchWordPaint)
                }
                from = (idx + q.length).coerceAtLeast(idx + 1)
            }
        }

        layout.draw(canvas)
        canvas.restore()
    }

    // Export 7 days starting from startColOffset as a crisp offscreen PNG Bitmap
    fun renderWeekBitmap(startColOffset: Int): Bitmap? {
        return try {
            val days = 7
            val densityScale = 1.0f
            val tW = dp(78f) * densityScale
            val cW = dp(136f) * densityScale
            val hH = dp(48f) * densityScale
            val baseRH = dp(52f) * densityScale
            val pad = dp(5f)
            val exportPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.MONOSPACE
                textSize = dp(12.5f)
            }
            val expRowH = FloatArray(store.rowCount)
            var totalH = hH
            for (r in 0 until store.rowCount) {
                var rh = baseRH
                for (d in -1 until days) {
                    val col = if (d < 0) PlannerStore.TIME_COL else startColOffset + d
                    val txt = store.cellText[store.keyFor(col, r)] ?: ""
                    if (txt.isEmpty()) continue
                    val w = ((if (d < 0) tW else cW) - pad * 2f).toInt().coerceAtLeast(24)
                    val lay = StaticLayout.Builder.obtain(txt, 0, txt.length, exportPaint, w)
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setLineSpacing(0f, 1.2f)
                        .build()
                    val need = lay.height + dp(14f)
                    if (need > rh) rh = need
                }
                expRowH[r] = rh
                totalH += rh
            }
            val totalW = (tW + days * cW).toInt().coerceAtLeast(100)
            val cappedH = totalH.toInt().coerceIn(100, 4096)
            val bmp = Bitmap.createBitmap(totalW, cappedH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bmp)
            canvas.drawColor(Color.WHITE)
            val scaleY = if (totalH > 4096f) 4096f / totalH else 1f
            canvas.scale(1f, scaleY)

            val bPaint = Paint().apply { style = Paint.Style.FILL }
            val sPaint = Paint().apply { style = Paint.Style.STROKE; color = Color.parseColor("#333333"); strokeWidth = 2f }
            val hdrPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                typeface = Typeface.MONOSPACE; isFakeBoldText = true; color = Color.BLACK
                textAlign = Paint.Align.CENTER; textSize = dp(11f)
            }

            // Header
            bPaint.color = Color.parseColor("#E9B9FF")
            canvas.drawRect(0f, 0f, tW, hH, bPaint)
            canvas.drawRect(0f, 0f, tW, hH, sPaint)
            canvas.drawText("Time", tW * 0.5f, hH * 0.6f, hdrPaint)

            for (d in 0 until days) {
                val ed = store.todayEpochDay + startColOffset + d
                val info = DateMath.buildHeaderLabel(ed)
                val left = tW + d * cW
                bPaint.color = if (startColOffset + d == 0) Color.parseColor("#BAE6FD") else Color.parseColor("#BCE8CF")
                canvas.drawRect(left, 0f, left + cW, hH, bPaint)
                canvas.drawRect(left, 0f, left + cW, hH, sPaint)
                canvas.drawText(info.dayOfWeek, left + cW * 0.5f, hH * 0.42f, hdrPaint)
                canvas.drawText(info.line2, left + cW * 0.5f, hH * 0.78f, hdrPaint)
            }

            var y = hH
            for (r in 0 until store.rowCount) {
                val rh = expRowH[r]
                // Time col
                val tKey = store.keyFor(PlannerStore.TIME_COL, r)
                bPaint.color = store.cellBg[tKey] ?: Color.parseColor("#F3D8FF")
                canvas.drawRect(0f, y, tW, y + rh, bPaint)
                canvas.drawRect(0f, y, tW, y + rh, sPaint)
                val tTxt = store.cellText[tKey] ?: ""
                if (tTxt.isNotEmpty()) {
                    exportPaint.color = store.cellInk[tKey] ?: PlannerStore.COLOR_DEFAULT_INK
                    exportPaint.isFakeBoldText = store.cellBold[tKey] == true
                    val lay = StaticLayout.Builder.obtain(tTxt, 0, tTxt.length, exportPaint, (tW - pad * 2).toInt().coerceAtLeast(24))
                        .setAlignment(Layout.Alignment.ALIGN_CENTER).setLineSpacing(0f, 1.2f).build()
                    canvas.save()
                    canvas.translate(pad, y + ((rh - lay.height) * 0.5f).coerceAtLeast(pad))
                    lay.draw(canvas)
                    canvas.restore()
                }

                for (d in 0 until days) {
                    val left = tW + d * cW
                    val key = store.keyFor(startColOffset + d, r)
                    bPaint.color = store.cellBg[key] ?: Color.WHITE
                    canvas.drawRect(left, y, left + cW, y + rh, bPaint)
                    canvas.drawRect(left, y, left + cW, y + rh, sPaint)
                    val txt = store.cellText[key] ?: ""
                    if (txt.isNotEmpty()) {
                        exportPaint.color = store.cellInk[key] ?: PlannerStore.COLOR_DEFAULT_INK
                        exportPaint.isFakeBoldText = store.cellBold[key] == true
                        val lay = StaticLayout.Builder.obtain(txt, 0, txt.length, exportPaint, (cW - pad * 2).toInt().coerceAtLeast(24))
                            .setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 1.2f).build()
                        canvas.save()
                        canvas.clipRect(left + 1f, y + 1f, left + cW - 1f, y + rh - 1f)
                        canvas.translate(left + pad, y + pad)
                        lay.draw(canvas)
                        canvas.restore()
                    }
                }
                y += rh
            }
            bmp
        } catch (_: Throwable) {
            null
        }
    }
}
