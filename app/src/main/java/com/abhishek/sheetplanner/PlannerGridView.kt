package com.abhishek.sheetplanner

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.text.Editable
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
import kotlin.math.ceil
import kotlin.math.max

class PlannerGridView(
    context: Context,
    private val store: PlannerStore,
    private val onStateChanged: () -> Unit
) : FrameLayout(context) {

    private var scrollXPos = 0f
    private var scrollYPos = 0f
    private var activeCol = 0
    private var activeRow = 0
    private var hasActiveCell = false

    private val rowHeights = HashMap<Int, Float>()

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val borderPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#333333")
    }
    private val matchPaint = Paint().apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#D97706")
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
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
        gravity = Gravity.TOP or Gravity.START
    }

    private var suppressEditorCallback = false

    init {
        setWillNotDraw(false)
        setBackgroundColor(Color.WHITE)

        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, after: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressEditorCallback || !hasActiveCell) return
                val key = store.keyFor(activeCol, activeRow)
                val txt = s?.toString() ?: ""
                store.cellText[key] = txt
                recomputeRowHeight(activeRow)
                invalidate()
                onStateChanged()
            }
        })
        addView(editor, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
    }

    private fun dp(v: Float): Float =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, resources.displayMetrics)

    private fun timeColWidth(): Float = dp(78f)
    private fun headerHeight(): Float = dp(46f)
    private fun colWidth(): Float = max(dp(72f), dp(124f) * store.zoomScale)
    private fun baseRowHeight(): Float = max(dp(36f), dp(48f) * store.zoomScale)

    private fun getRowHeight(row: Int): Float = max(baseRowHeight(), rowHeights[row] ?: baseRowHeight())

    private fun recomputeRowHeight(row: Int) {
        val spPx = dp(store.fontSizeSp * store.zoomScale)
        val lineH = spPx * 1.32f
        val charsPerLine = max(6, ((colWidth() - dp(10f)) / max(6f, spPx * 0.62f)).toInt())
        var maxLines = 1
        for (c in -1 until store.dateKeys.size) {
            val txt = store.cellText[store.keyFor(c, row)] ?: ""
            if (txt.isEmpty()) continue
            val lines = txt.split('\n').sumOf { line -> max(1, ceil(line.length.toFloat() / charsPerLine).toInt()) }
            if (lines > maxLines) maxLines = lines
        }
        rowHeights[row] = max(baseRowHeight(), maxLines * lineH + dp(12f))
    }

    private fun rowTop(row: Int): Float {
        var y = 0f
        for (r in 0 until row) y += getRowHeight(r)
        return y
    }

    private fun totalRowsHeight(): Float = rowTop(store.rowCount)

    private fun totalColsWidth(): Float = store.dateKeys.size * colWidth()

    fun scrollToToday() {
        scrollXPos = max(0f, store.todayIndex * colWidth())
        scrollYPos = 0f
        hideEditor()
        invalidate()
    }

    fun addRowAndScroll() {
        store.rowCount++
        val maxY = max(0f, totalRowsHeight() - (height - headerHeight()))
        scrollYPos = maxY
        openCell(if (hasActiveCell) activeCol else store.todayIndex, store.rowCount - 1)
        invalidate()
        onStateChanged()
    }

    fun applyBoxColorToActive(color: Int) {
        store.activeBoxColor = color
        if (hasActiveCell) {
            store.cellBg[store.keyFor(activeCol, activeRow)] = color
            invalidate()
            onStateChanged()
        }
    }

    fun setStickyBold(bold: Boolean) {
        store.activeBold = bold
        if (hasActiveCell) {
            val k = store.keyFor(activeCol, activeRow)
            store.cellBold[k] = bold
            editor.setTypeface(Typeface.MONOSPACE, if (bold) Typeface.BOLD else Typeface.NORMAL)
            invalidate()
            onStateChanged()
        }
    }

    fun setStickyInk(color: Int) {
        store.activeInk = color
        if (hasActiveCell) {
            val k = store.keyFor(activeCol, activeRow)
            store.cellInk[k] = color
            editor.setTextColor(color)
            invalidate()
            onStateChanged()
        }
    }

    fun refreshStyle() {
        rowHeights.clear()
        for (r in 0 until store.rowCount) recomputeRowHeight(r)
        if (hasActiveCell) positionEditor()
        invalidate()
    }

    fun hideEditor() {
        editor.visibility = View.GONE
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    private fun openCell(col: Int, row: Int) {
        activeCol = NativeEngine.clampIndexSafe(col, -1, store.dateKeys.size - 1)
        activeRow = NativeEngine.clampIndexSafe(row, 0, store.rowCount - 1)
        hasActiveCell = true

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

        editor.gravity = if (activeCol < 0) Gravity.CENTER else (Gravity.TOP or Gravity.START)
        editor.hint = if (activeCol < 0) "Time..." else ""
        editor.setTextColor(store.cellInk[key] ?: Color.parseColor("#111111"))
        editor.setTypeface(Typeface.MONOSPACE, if (store.cellBold[key] == true) Typeface.BOLD else Typeface.NORMAL)
        editor.setTextSize(TypedValue.COMPLEX_UNIT_PX, dp(store.fontSizeSp * store.zoomScale))

        positionEditor()
        editor.visibility = View.VISIBLE
        editor.requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(editor, InputMethodManager.SHOW_IMPLICIT)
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

        val lp = editor.layoutParams as LayoutParams
        lp.width = w.toInt().coerceAtLeast(40)
        lp.height = rH.toInt().coerceAtLeast(36)
        lp.leftMargin = left.toInt()
        lp.topMargin = rTop.toInt()
        editor.layoutParams = lp
    }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val prevZoom = store.zoomScale
            val nextZoom = NativeEngine.clampZoomSafe(prevZoom * detector.scaleFactor)
            if (nextZoom != prevZoom) {
                val ratio = nextZoom / prevZoom
                store.zoomScale = nextZoom
                scrollXPos = max(0f, scrollXPos * ratio)
                scrollYPos = max(0f, scrollYPos * ratio)
                refreshStyle()
            }
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val tW = timeColWidth()
            val hH = headerHeight()
            if (e.y < hH) return true

            val col = if (e.x < tW) -1 else ((e.x - tW + scrollXPos) / colWidth()).toInt()
            var acc = hH - scrollYPos
            var row = 0
            while (row < store.rowCount - 1) {
                val rh = getRowHeight(row)
                if (e.y < acc + rh) break
                acc += rh
                row++
            }
            openCell(col, row)
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent?, dx: Float, dy: Float): Boolean {
            val maxX = max(0f, totalColsWidth() - (width - timeColWidth()))
            val maxY = max(0f, totalRowsHeight() - (height - headerHeight()))
            scrollXPos = (scrollXPos + dx).coerceIn(0f, maxX)
            scrollYPos = (scrollYPos + dy).coerceIn(0f, maxY)
            if (editor.visibility == View.VISIBLE) positionEditor()
            invalidate()
            return true
        }
    })

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.pointerCount >= 2) {
            scaleDetector.onTouchEvent(event)
            return true
        }
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val tW = timeColWidth()
        val hH = headerHeight()
        val cW = colWidth()
        val stroke = max(2f, dp(1.2f))
        borderPaint.strokeWidth = stroke
        matchPaint.strokeWidth = max(4f, dp(2.5f))

        val bodyTop = hH
        val bodyBottom = height.toFloat()

        // Visible column range
        val firstCol = ((scrollXPos) / cW).toInt().coerceAtLeast(0)
        val lastCol = (((scrollXPos + width - tW) / cW).toInt() + 1).coerceAtMost(store.dateKeys.size - 1)

        // Visible row range
        var yAcc = 0f
        var firstRow = 0
        while (firstRow < store.rowCount && yAcc + getRowHeight(firstRow) < scrollYPos) {
            yAcc += getRowHeight(firstRow)
            firstRow++
        }
        var lastRow = firstRow
        var yDraw = bodyTop - (scrollYPos - yAcc)
        val drawStartY = yDraw

        val fontPx = dp(store.fontSizeSp * store.zoomScale)
        textPaint.textSize = fontPx
        headerPaint.textSize = dp(11.5f)

        // Draw body cells (virtualized)
        var curY = drawStartY
        for (r in firstRow until store.rowCount) {
            val rh = getRowHeight(r)
            if (curY > bodyBottom) break
            lastRow = r

            // Time column cell
            val tKey = store.keyFor(-1, r)
            bgPaint.color = store.cellBg[tKey] ?: Color.parseColor("#F3D8FF")
            canvas.drawRect(0f, curY, tW, curY + rh, bgPaint)
            canvas.drawRect(0f, curY, tW, curY + rh, borderPaint)
            drawCellText(canvas, store.cellText[tKey] ?: "Time...", store.cellText[tKey] == null,
                0f, curY, tW, rh, true, store.cellInk[tKey] ?: Color.parseColor("#555555"), store.cellBold[tKey] == true)

            // Date columns
            for (c in firstCol..lastCol) {
                val left = tW + c * cW - scrollXPos
                val right = left + cW
                val key = store.keyFor(c, r)
                val isActive = hasActiveCell && activeCol == c && activeRow == r && editor.visibility == View.VISIBLE
                bgPaint.color = if (isActive) Color.WHITE else (store.cellBg[key] ?: Color.WHITE)
                canvas.drawRect(left, curY, right, curY + rh, bgPaint)
                canvas.drawRect(left, curY, right, curY + rh, borderPaint)

                val txt = store.cellText[key] ?: ""
                if (!isActive && txt.isNotEmpty()) {
                    drawCellText(canvas, txt, false, left, curY, cW, rh, false,
                        store.cellInk[key] ?: Color.parseColor("#111111"), store.cellBold[key] == true)
                }

                if (store.searchQuery.isNotEmpty() && NativeEngine.containsIgnoreCaseSafe(txt, store.searchQuery)) {
                    canvas.drawRect(left + 2f, curY + 2f, right - 2f, curY + rh - 2f, matchPaint)
                }
            }
            curY += rh
        }

        // Draw sticky date header strip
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

        // Draw sticky Time header
        bgPaint.color = Color.parseColor("#E9B9FF")
        canvas.drawRect(0f, 0f, tW, hH, bgPaint)
        canvas.drawRect(0f, 0f, tW, hH, borderPaint)
        canvas.drawText("Time", tW * 0.5f, hH * 0.62f, headerPaint)

        // Keep unused warning quiet
        if (lastRow < firstRow) canvas.drawRect(Rect(), borderPaint)
    }

    private fun drawCellText(
        canvas: Canvas,
        text: String,
        isHint: Boolean,
        left: Float,
        top: Float,
        w: Float,
        h: Float,
        isTime: Boolean,
        ink: Int,
        bold: Boolean
    ) {
        textPaint.color = ink
        textPaint.isFakeBoldText = bold
        val padX = dp(5f)
        val lineH = textPaint.textSize * 1.32f
        val lines = text.split('\n')
        var y = top + dp(4f) + textPaint.textSize
        for (line in lines) {
            if (y > top + h) break
            val x = if (isTime) left + w * 0.5f else left + padX
            textPaint.textAlign = if (isTime) Paint.Align.CENTER else Paint.Align.LEFT
            val clipped = if (isHint) line else trimToWidth(line, w - padX * 2f)
            canvas.drawText(clipped, x, y, textPaint)
            y += lineH
        }
        textPaint.isFakeBoldText = false
    }

    private fun trimToWidth(s: String, maxW: Float): String {
        if (maxW <= 0f || textPaint.measureText(s) <= maxW) return s
        var end = s.length
        while (end > 1 && textPaint.measureText(s, 0, end) > maxW) end--
        return s.substring(0, end)
    }
}
