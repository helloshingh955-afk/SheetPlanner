package com.abhishek.sheetplanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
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
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.OverScroller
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

    // Double-precision column scroll offset (0.0 = Today) -> zero Float jitter across ±100 years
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

    // Caches
    private val headerCache = HashMap<Int, HeaderLabel>()
    private val layoutCache = HashMap<String, CachedLayout>()
    private val maxLayoutCache = 600
    private val maxHeaderCache = 400

    // Touch / Fling / Axis Lock
    private val scroller = OverScroller(context)
    private var velocityTracker: VelocityTracker? = null
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private var downX = 0f
    private var downY = 0f
    private var lastX = 0f
    private var lastY = 0f
    private var isDragging = false
    private var axisLock = 0 // 0=none, 1=horizontal, 2=vertical, 3=free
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
    private fun colWidth(): Float = max(dp(76f), dp(128f) * store.zoomScale)
    private fun baseRowHeight(): Float = max(dp(44f), dp(62f) * store.zoomScale)

    private fun getHeaderInfo(epochDay: Int): HeaderLabel {
        val cached = headerCache[epochDay]
        if (cached != null) return cached
        if (headerCache.size > maxHeaderCache) headerCache.clear()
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
        if (layoutCache.size > maxLayoutCache) layoutCache.clear()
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
        for (i in (row + 1)..store.rowCount) {
            rowPrefixSum[i] += diff
        }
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
    }

    override fun computeScroll() {
        if (isAnimatingScroll && scroller.computeScrollOffset()) {
            val cW = colWidth().toDouble()
            val nextCol = flingAnchorCol + scroller.currX / cW
            val nextY = flingAnchorY + scroller.currY
            scrollXCol = nextCol
            scrollYPos = nextY
            clampScroll()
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
        if (hasActiveCell && editor.visibility == View.VISIBLE) {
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
        val lp = editor.layoutParams as LayoutParams
        val targetW = w.toInt().coerceAtLeast(40)
        val targetH = rH.toInt().coerceAtLeast(44)
        lp.width = targetW
        lp.height = targetH
        lp.leftMargin = left.toInt()
        lp.topMargin = rTop.toInt()
        editor.layoutParams = lp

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
        if (ev.pointerCount >= 2 || scaleDetector.isInProgress) {
            return true
        }
        return false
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

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val tW = timeColWidth()
        val hH = headerHeight()
        val cW = colWidth()

        borderPaint.strokeWidth = max(2f, dp(1.2f))
        monthDividerPaint.strokeWidth = max(4f, dp(2.6f))
        activeBorderPaint.strokeWidth = max(4f, dp(2.3f))
        matchPaint.strokeWidth = max(4f, dp(2.4f))
        activeMatchPaint.strokeWidth = max(5f, dp(3.2f))

        val bodyBottom = height.toFloat()
        val firstCol = floor(scrollXCol).toInt().coerceAtLeast(PlannerStore.MIN_COL_OFFSET)
        val subOffsetPx = ((scrollXCol - firstCol) * cW).toFloat()
        val visibleCols = ceil((width - tW + subOffsetPx) / cW).toInt() + 1
        val lastCol = (firstCol + visibleCols).coerceAtMost(PlannerStore.MAX_COL_OFFSET)

        val firstRow = NativeEngine.findRowForYSafe(rowPrefixSum, store.rowCount, scrollYPos)
        val drawStartY = hH - (scrollYPos - rowTop(firstRow))

        val activeMatchKey = store.currentMatch()?.key

        // 1. Date Body Cells (strictly clipped right of Time column)
        canvas.save()
        canvas.clipRect(tW, hH, width.toFloat(), bodyBottom)
        var curY = drawStartY
        for (r in firstRow until store.rowCount) {
            val rh = rowHeightAt(r)
            if (curY > bodyBottom) break
            for (c in firstCol..lastCol) {
                val epochDay = store.todayEpochDay + c
                val left = tW + (c - firstCol) * cW - subOffsetPx
                val right = left + cW
                val key = "${DateMath.epochDayToKey(epochDay)}_$r"
                val isSelected = hasActiveCell && activeCol == c && activeRow == r
                val isEditing = isSelected && editor.visibility == View.VISIBLE

                bgPaint.color = store.cellBg[key] ?: Color.WHITE
                canvas.drawRect(left, curY, right, curY + rh, bgPaint)
                canvas.drawRect(left, curY, right, curY + rh, if (isSelected) activeBorderPaint else borderPaint)

                if (getHeaderInfo(epochDay).day == 1) {
                    canvas.drawLine(left, curY, left, curY + rh, monthDividerPaint)
                }

                val txt = store.cellText[key] ?: ""
                if (!isEditing && txt.isNotEmpty()) {
                    drawCachedCellText(
                        canvas, key, txt, left, curY, cW, rh, false,
                        store.cellInk[key] ?: PlannerStore.COLOR_DEFAULT_INK,
                        store.cellBold[key] == true
                    )
                }

                if (store.searchMatchKeys.contains(key)) {
                    val p = if (key == activeMatchKey) activeMatchPaint else matchPaint
                    canvas.drawRect(left + 2f, curY + 2f, right - 2f, curY + rh - 2f, p)
                }
            }
            curY += rh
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
                drawCachedCellText(canvas, tKey, tTxt, 0f, curY, tW, rh, true, ink, store.cellBold[tKey] == true)
            }
            if (store.searchMatchKeys.contains(tKey)) {
                val p = if (tKey == activeMatchKey) activeMatchPaint else matchPaint
                canvas.drawRect(2f, curY + 2f, tW - 2f, curY + rh - 2f, p)
            }
            curY += rh
        }
        canvas.restore()

        // 3. Sticky Date Headers + Month Badge + Daily Completion Counter (green/total)
        headerPaint.textSize = dp(11f)
        statPaint.textSize = dp(9.2f)
        canvas.save()
        canvas.clipRect(tW, 0f, width.toFloat(), hH)
        for (c in firstCol..lastCol) {
            val epochDay = store.todayEpochDay + c
            val info = getHeaderInfo(epochDay)
            val left = tW + (c - firstCol) * cW - subOffsetPx
            val right = left + cW
            val midX = (left + right) * 0.5f
            val isToday = c == 0

            bgPaint.color = when {
                isToday -> Color.parseColor("#BAE6FD")
                info.day == 1 -> Color.parseColor("#A7F3D0")
                else -> Color.parseColor("#BCE8CF")
            }
            canvas.drawRect(left, 0f, right, hH, bgPaint)
            if (info.day == 1) {
                canvas.drawRect(left, 0f, right, dp(3.5f), monthTopPaint)
            }
            canvas.drawRect(left, 0f, right, hH, borderPaint)
            if (info.day == 1) {
                canvas.drawLine(left, 0f, left, hH, monthDividerPaint)
            }

            val stats = store.getColStats(epochDay)
            if (stats != null && stats[0] > 0) {
                canvas.drawText(info.dayOfWeek, midX, hH * 0.30f, headerPaint)
                canvas.drawText(info.line2, midX, hH * 0.60f, headerPaint)
                val total = stats[0]
                val green = stats[1]
                statPaint.color = if (green == total) Color.parseColor("#14532D") else Color.parseColor("#334155")
                canvas.drawText("$green/$total", midX, hH * 0.88f, statPaint)
            } else {
                canvas.drawText(info.dayOfWeek, midX, hH * 0.42f, headerPaint)
                canvas.drawText(info.line2, midX, hH * 0.78f, headerPaint)
            }
        }
        canvas.restore()

        // 4. Sticky Top-Left Time Header
        bgPaint.color = Color.parseColor("#E9B9FF")
        canvas.drawRect(0f, 0f, tW, hH, bgPaint)
        canvas.drawRect(0f, 0f, tW, hH, borderPaint)
        canvas.drawText("Time", tW * 0.5f, hH * 0.58f, headerPaint)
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
        bold: Boolean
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
        layout.draw(canvas)
        canvas.restore()
    }
}
