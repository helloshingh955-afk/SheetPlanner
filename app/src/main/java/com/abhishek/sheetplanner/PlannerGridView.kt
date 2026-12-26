package com.abhishek.sheetplanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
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
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import kotlin.math.max

class PlannerGridView(
    context: Context,
    private val store: PlannerStore,
    private val onStateChanged: () -> Unit,
    private val onCellLongPress: (col: Int, row: Int) -> Unit
) : FrameLayout(context) {

    private var scrollXPos = 0f
    private var scrollYPos = 0f
    private var activeCol = 0
    private var activeRow = 0
    private var hasActiveCell = false
    private var editorUndoCaptured = false
    private var lastScaleEndTime = 0L

    private val rowHeights = HashMap<Int, Float>()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#333333")
    }
    private val activeBorderPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#1D4ED8")
    }
    private val matchPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#D97706")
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

    private val editor = EditText(context).apply {
        visibility = View.GONE
        background = null
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        isVerticalScrollBarEnabled = false
        gravity = Gravity.TOP or Gravity.START
    }

    private var suppressEditorCallback = false

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.WHITE)

        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressEditorCallback || !hasActiveCell) return
                if (!editorUndoCaptured) {
                    store.pushUndo()
                    editorUndoCaptured = true
                }
                val key = store.keyFor(activeCol, activeRow)
                store.cellText[key] = s?.toString() ?: ""
                recomputeRowHeight(activeRow)
                positionEditor()
                invalidate()
                onStateChanged()
            }
        })
        addView(editor, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        recomputeAllRowHeights()
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun timeColWidth(): Float = max(dp(56f), dp(78f) * store.zoomScale.coerceIn(0.75f, 1.35f))
    private fun headerHeight(): Float = dp(46f)
    private fun colWidth(): Float = max(dp(76f), dp(128f) * store.zoomScale)
    private fun baseRowHeight(): Float = max(dp(44f), dp(62f) * store.zoomScale)

    private fun getRowHeight(row: Int): Float = max(baseRowHeight(), rowHeights[row] ?: baseRowHeight())

    private fun buildLayout(text: String, availWidthPx: Int, bold: Boolean, align: Layout.Alignment): StaticLayout {
        textPaint.textSize = dp(store.fontSizeSp * store.zoomScale)
        textPaint.isFakeBoldText = bold
        val w = availWidthPx.coerceAtLeast(24)
        return StaticLayout.Builder.obtain(text, 0, text.length, textPaint, w)
            .setAlignment(align)
            .setLineSpacing(0f, 1.22f)
            .setIncludePad(true)
            .build()
    }

    private fun recomputeRowHeight(row: Int) {
        val padX = dp(10f).toInt()
        val cellW = (colWidth() - padX).toInt()
        val timeW = (timeColWidth() - padX).toInt()
        var maxH = baseRowHeight()

        for (c in -1 until store.dateKeys.size) {
            val key = store.keyFor(c, row)
            val txt = store.cellText[key] ?: ""
            if (txt.isEmpty()) continue
            val w = if (c < 0) timeW else cellW
            val layout = buildLayout(txt, w, store.cellBold[key] == true, Layout.Alignment.ALIGN_NORMAL)
            val needed = layout.height + dp(16f)
            if (needed > maxH) maxH = needed
        }
        rowHeights[row] = maxH
    }

    private fun recomputeAllRowHeights() {
        rowHeights.clear()
        for (r in 0 until store.rowCount) recomputeRowHeight(r)
    }

    private fun rowTop(row: Int): Float {
        var y = 0f
        for (r in 0 until row) y += getRowHeight(r)
        return y
    }

    private fun totalRowsHeight(): Float = rowTop(store.rowCount)
    private fun totalColsWidth(): Float = store.dateKeys.size * colWidth()

    private fun clampScroll() {
        val viewW = (width - timeColWidth()).coerceAtLeast(1f)
        val viewH = (height - headerHeight()).coerceAtLeast(1f)
        val maxX = max(0f, totalColsWidth() - viewW)
        val maxY = max(0f, totalRowsHeight() - viewH)
        scrollXPos = scrollXPos.coerceIn(0f, maxX)
        scrollYPos = scrollYPos.coerceIn(0f, maxY)
    }

    fun applyZoomAnchored(targetZoom: Float, focusScreenX: Float, focusScreenY: Float) {
        val prevZoom = store.zoomScale
        val nextZoom = NativeEngine.clampZoomSafe(targetZoom)
        if (nextZoom == prevZoom) return

        val prevTimeW = timeColWidth()
        val hH = headerHeight()
        val fx = (focusScreenX - prevTimeW).coerceAtLeast(0f)
        val fy = (focusScreenY - hH).coerceAtLeast(0f)

        val prevColW = colWidth()
        val contentColPos = (scrollXPos + fx) / prevColW
        val prevTotalH = totalRowsHeight().coerceAtLeast(1f)
        val contentYRatio = (scrollYPos + fy) / prevTotalH

        store.zoomScale = nextZoom
        recomputeAllRowHeights()

        val newColW = colWidth()
        val newTotalH = totalRowsHeight().coerceAtLeast(1f)
        scrollXPos = contentColPos * newColW - fx
        scrollYPos = contentYRatio * newTotalH - fy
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
    }

    fun scrollToToday() {
        scrollXPos = max(0f, store.todayIndex * colWidth())
        scrollYPos = 0f
        clampScroll()
        hideEditor()
        invalidate()
    }

    fun scrollToFirstSearchMatch() {
        val q = store.searchQuery
        if (q.isEmpty()) {
            invalidate()
            return
        }
        for (r in 0 until store.rowCount) {
            for (c in -1 until store.dateKeys.size) {
                val txt = store.cellText[store.keyFor(c, r)] ?: ""
                if (txt.isNotEmpty() && NativeEngine.containsIgnoreCaseSafe(txt, q)) {
                    if (c >= 0) scrollXPos = max(0f, c * colWidth() - colWidth() * 0.3f)
                    scrollYPos = max(0f, rowTop(r) - dp(40f))
                    clampScroll()
                    hideEditor()
                    invalidate()
                    return
                }
            }
        }
        invalidate()
    }

    fun addRowAndScroll() {
        store.pushUndo()
        store.rowCount++
        recomputeRowHeight(store.rowCount - 1)
        val maxY = max(0f, totalRowsHeight() - (height - headerHeight()))
        scrollYPos = maxY
        openCell(if (hasActiveCell) activeCol else store.todayIndex, store.rowCount - 1)
        invalidate()
        onStateChanged()
    }

    fun applyBoxColorToActive(color: Int) {
        store.activeBoxColor = color
        if (hasActiveCell) {
            store.pushUndo()
            store.cellBg[store.keyFor(activeCol, activeRow)] = color
            invalidate()
            onStateChanged()
        }
    }

    fun setStickyBold(bold: Boolean) {
        store.activeBold = bold
        if (hasActiveCell) {
            store.pushUndo()
            val k = store.keyFor(activeCol, activeRow)
            store.cellBold[k] = bold
            editor.setTypeface(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
            recomputeRowHeight(activeRow)
            positionEditor()
            invalidate()
            onStateChanged()
        }
    }

    fun setStickyInk(color: Int) {
        store.activeInk = color
        if (hasActiveCell) {
            store.pushUndo()
            val k = store.keyFor(activeCol, activeRow)
            store.cellInk[k] = color
            editor.setTextColor(color)
            invalidate()
            onStateChanged()
        }
    }

    fun refreshAll(hideKeyboard: Boolean = false) {
        if (hideKeyboard) hideEditor()
        if (activeRow >= store.rowCount) {
            activeRow = (store.rowCount - 1).coerceAtLeast(0)
            hasActiveCell = false
        }
        recomputeAllRowHeights()
        clampScroll()
        if (hasActiveCell && editor.visibility == View.VISIBLE) {
            val key = store.keyFor(activeCol, activeRow)
            suppressEditorCallback = true
            editor.setText(store.cellText[key] ?: "")
            suppressEditorCallback = false
            editor.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(store.fontSizeSp * store.zoomScale))
            editor.setTextColor(store.cellInk[key] ?: Color.parseColor("#111111"))
            editor.setTypeface(Typeface.MONOSPACE, if (store.cellBold[key] == true) Typeface.BOLD else Typeface.NORMAL)
            positionEditor()
        }
        invalidate()
    }

    fun hideEditor() {
        editor.visibility = View.GONE
        editorUndoCaptured = false
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun cellAtPoint(x: Float, y: Float): Pair<Int, Int>? {
        val tW = timeColWidth()
        val hH = headerHeight()
        if (y < hH) return null
        val col = if (x < tW) -1 else ((x - tW + scrollXPos) / colWidth()).toInt()
        var acc = hH - scrollYPos
        var row = 0
        while (row < store.rowCount - 1) {
            val rh = getRowHeight(row)
            if (y < acc + rh) break
            acc += rh
            row++
        }
        return NativeEngine.clampIndexSafe(col, -1, store.dateKeys.size - 1) to
            NativeEngine.clampIndexSafe(row, 0, store.rowCount - 1)
    }

    private fun openCell(col: Int, row: Int) {
        activeCol = NativeEngine.clampIndexSafe(col, -1, store.dateKeys.size - 1)
        activeRow = NativeEngine.clampIndexSafe(row, 0, store.rowCount - 1)
        hasActiveCell = true
        editorUndoCaptured = false

        val key = store.keyFor(activeCol, activeRow)
        val existing = store.cellText[key] ?: ""
        if (existing.isEmpty()) {
            store.cellBold[key] = store.activeBold
            store.cellInk[key] = store.activeInk
        }

        suppressEditorCallback = true
        editor.setText(existing)
        editor.setSelection(editor.text.length)
        suppressEditorCallback = false

        val pad = dp(5f).toInt()
        editor.setPadding(pad, pad, pad, pad)
        editor.gravity = if (activeCol < 0) Gravity.CENTER else (Gravity.TOP or Gravity.START)
        editor.hint = if (activeCol < 0) "Time..." else ""
        editor.setTextColor(store.cellInk[key] ?: Color.parseColor("#111111"))
        editor.setTypeface(Typeface.MONOSPACE, if (store.cellBold[key] == true) Typeface.BOLD else Typeface.NORMAL)
        editor.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(store.fontSizeSp * store.zoomScale))

        recomputeRowHeight(activeRow)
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
        val rH = getRowHeight(activeRow)
        val left = if (activeCol < 0) 0f else (tW + activeCol * cW - scrollXPos)
        val w = if (activeCol < 0) tW else cW

        // Hide overlay if cell scrolls behind sticky header or Time column
        val clippedOut = rTop < hH - 2f || rTop > height || (activeCol >= 0 && left < tW - 2f) || left > width
        if (clippedOut) {
            editor.visibility = View.GONE
            return
        }

        editor.visibility = View.VISIBLE
        val lp = editor.layoutParams as LayoutParams
        lp.width = w.toInt().coerceAtLeast(40)
        lp.height = rH.toInt().coerceAtLeast(44)
        lp.leftMargin = left.toInt()
        lp.topMargin = rTop.toInt()
        editor.layoutParams = lp
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            applyZoomAnchored(store.zoomScale * detector.scaleFactor, detector.focusX, detector.focusY)
            return true
        }

        override fun onScaleEnd(detector: ScaleGestureDetector) {
            lastScaleEndTime = SystemClock.uptimeMillis()
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val hit = cellAtPoint(e.x, e.y) ?: return true
            openCell(hit.first, hit.second)
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (scaleDetector.isInProgress) return
            val hit = cellAtPoint(e.x, e.y) ?: return
            activeCol = hit.first
            activeRow = hit.second
            hasActiveCell = true
            hideEditor()
            invalidate()
            onCellLongPress(hit.first, hit.second)
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaleDetector.isInProgress || SystemClock.uptimeMillis() - lastScaleEndTime < 140L) {
                return true
            }
            scrollXPos += dx
            scrollYPos += dy
            clampScroll()
            if (hasActiveCell && editor.visibility == View.VISIBLE) positionEditor()
            invalidate()
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        if (!scaleDetector.isInProgress && event.pointerCount == 1) {
            gestureDetector.onTouchEvent(event)
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val tW = timeColWidth()
        val hH = headerHeight()
        val cW = colWidth()
        borderPaint.strokeWidth = max(2f, dp(1.2f))
        activeBorderPaint.strokeWidth = max(4f, dp(2.2f))
        matchPaint.strokeWidth = max(4f, dp(2.5f))

        val bodyBottom = height.toFloat()
        val firstCol = (scrollXPos / cW).toInt().coerceAtLeast(0)
        val lastCol = (((scrollXPos + width - tW) / cW).toInt() + 1).coerceAtMost(store.dateKeys.size - 1)

        var yAcc = 0f
        var firstRow = 0
        while (firstRow < store.rowCount && yAcc + getRowHeight(firstRow) < scrollYPos) {
            yAcc += getRowHeight(firstRow)
            firstRow++
        }
        val drawStartY = hH - (scrollYPos - yAcc)
        headerPaint.textSize = dp(11.5f)

        // 1. Date Body Cells
        canvas.save()
        canvas.clipRect(tW, hH, width.toFloat(), bodyBottom)
        var curY = drawStartY
        for (r in firstRow until store.rowCount) {
            val rh = getRowHeight(r)
            if (curY > bodyBottom) break
            for (c in firstCol..lastCol) {
                val left = tW + c * cW - scrollXPos
                val right = left + cW
                val key = store.keyFor(c, r)
                val isSelected = hasActiveCell && activeCol == c && activeRow == r
                val isEditing = isSelected && editor.visibility == View.VISIBLE
                bgPaint.color = store.cellBg[key] ?: Color.WHITE
                canvas.drawRect(left, curY, right, curY + rh, bgPaint)
                canvas.drawRect(left, curY, right, curY + rh, if (isSelected) activeBorderPaint else borderPaint)

                val txt = store.cellText[key] ?: ""
                if (!isEditing && txt.isNotEmpty()) {
                    drawWrappedText(canvas, txt, left, curY, cW, rh, false,
                        store.cellInk[key] ?: Color.parseColor("#111111"), store.cellBold[key] == true)
                }
                if (store.searchQuery.isNotEmpty() && NativeEngine.containsIgnoreCaseSafe(txt, store.searchQuery)) {
                    canvas.drawRect(left + 2f, curY + 2f, right - 2f, curY + rh - 2f, matchPaint)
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
            val rh = getRowHeight(r)
            if (curY > bodyBottom) break
            val tKey = store.keyFor(-1, r)
            val isSelected = hasActiveCell && activeCol == -1 && activeRow == r
            val isEditing = isSelected && editor.visibility == View.VISIBLE
            bgPaint.color = store.cellBg[tKey] ?: Color.parseColor("#F3D8FF")
            canvas.drawRect(0f, curY, tW, curY + rh, bgPaint)
            canvas.drawRect(0f, curY, tW, curY + rh, if (isSelected) activeBorderPaint else borderPaint)
            if (!isEditing) {
                val tTxt = store.cellText[tKey] ?: "Time..."
                val ink = if (store.cellText[tKey].isNullOrEmpty()) Color.parseColor("#666666")
                          else (store.cellInk[tKey] ?: Color.parseColor("#111111"))
                drawWrappedText(canvas, tTxt, 0f, curY, tW, rh, true, ink, store.cellBold[tKey] == true)
            }
            curY += rh
        }
        canvas.restore()

        // 3. Sticky Date Headers
        canvas.save()
        canvas.clipRect(tW, 0f, width.toFloat(), hH)
        for (c in firstCol..lastCol) {
            val left = tW + c * cW - scrollXPos
            val right = left + cW
            val isToday = c == store.todayIndex
            bgPaint.color = if (isToday) Color.parseColor("#BAE6FD") else Color.parseColor("#BCE8CF")
            canvas.drawRect(left, 0f, right, hH, bgPaint)
            canvas.drawRect(left, 0f, right, hH, borderPaint)
            canvas.drawText(store.dateTop[c], (left + right) * 0.5f, hH * 0.42f, headerPaint)
            canvas.drawText(store.dateBot[c], (left + right) * 0.5f, hH * 0.80f, headerPaint)
        }
        canvas.restore()

        // 4. Sticky Top-Left Time Header
        bgPaint.color = Color.parseColor("#E9B9FF")
        canvas.drawRect(0f, 0f, tW, hH, bgPaint)
        canvas.drawRect(0f, 0f, tW, hH, borderPaint)
        canvas.drawText("Time", tW * 0.5f, hH * 0.62f, headerPaint)
    }

    private fun drawWrappedText(
        canvas: Canvas,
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
        textPaint.color = ink
        val align = if (isTime) Layout.Alignment.ALIGN_CENTER else Layout.Alignment.ALIGN_NORMAL
        val layout = buildLayout(text, (w - pad * 2f).toInt(), bold, align)
        canvas.save()
        canvas.clipRect(left + 1f, top + 1f, left + w - 1f, top + h - 1f)
        val yOffset = if (isTime && layout.height < h) (h - layout.height) * 0.5f else pad
        canvas.translate(left + pad, top + yOffset)
        layout.draw(canvas)
        canvas.restore()
        textPaint.isFakeBoldText = false
    }
}
