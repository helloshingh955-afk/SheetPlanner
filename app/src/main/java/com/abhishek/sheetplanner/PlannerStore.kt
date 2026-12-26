package com.abhishek.sheetplanner

import android.content.Context
import android.graphics.Color
import android.os.Environment
import android.os.Handler
import android.os.Looper
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

data class CellSnapshot(
    val text: String = "",
    val bg: Int? = null,
    val ink: Int? = null,
    val bold: Boolean? = null
) {
    fun isBlank(): Boolean = text.isEmpty() && bg == null && ink == null && bold == null
}

data class SearchMatch(
    val colOffset: Int,
    val row: Int,
    val key: String
)

private sealed class UndoOp {
    data class CellChange(val key: String, val oldSnap: CellSnapshot, val newSnap: CellSnapshot) : UndoOp()
    data class BatchChange(
        val changes: List<CellChange>,
        val oldRowCount: Int,
        val newRowCount: Int
    ) : UndoOp()
    data class RowAdd(val rowIndex: Int) : UndoOp()
    data class RowDelete(val rowIndex: Int, val removed: List<Pair<String, CellSnapshot>>) : UndoOp()
}

class PlannerStore(private val context: Context) {

    companion object {
        const val TIME_COL = Int.MIN_VALUE
        const val MIN_COL_OFFSET = -36500
        const val MAX_COL_OFFSET = 36500
        const val BACKUP_FILENAME = "SheetPlanner_daily_backup.json"

        val COLOR_GREEN: Int = Color.parseColor("#D4EDDA")
        val COLOR_RED: Int = Color.parseColor("#F8D7DA")
        val COLOR_YELLOW: Int = Color.parseColor("#FFF3CD")
        val COLOR_WHITE: Int = Color.WHITE
        val COLOR_DEFAULT_INK: Int = Color.parseColor("#111111")
    }

    var todayEpochDay: Int = DateMath.todayEpochDay()
        private set

    var rowCount = 14
    var fontSizeSp = 14f
    var zoomScale = 1.0f
    var activeBold = false
    var activeInk = COLOR_DEFAULT_INK
    var activeBoxColor = COLOR_GREEN
    var stampMode = false
    var searchQuery = ""

    var copiedCell: CellSnapshot? = null
    var copiedDay: HashMap<Int, CellSnapshot>? = null
    var copiedDayLabel: String = ""
    val timeTemplate = HashMap<Int, CellSnapshot>()

    val cellText = HashMap<String, String>()
    val cellBg = HashMap<String, Int>()
    val cellInk = HashMap<String, Int>()
    val cellBold = HashMap<String, Boolean>()

    // Sparse indices for O(active) height calculation & O(1) header stats
    private val rowTextKeys = HashMap<Int, HashSet<String>>()
    private val colKeys = HashMap<Int, HashSet<String>>()
    private val colStats = HashMap<Int, IntArray>() // epochDay -> [total, green]

    // Pre-indexed Unicode search
    val searchMatches = ArrayList<SearchMatch>()
    val searchMatchKeys = HashSet<String>()
    var currentMatchIdx = -1

    // Delta-based Undo / Redo stacks
    private val undoStack = ArrayDeque<UndoOp>()
    private val redoStack = ArrayDeque<UndoOp>()
    private val maxUndo = 100

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        loadInternalOrDownloads()
    }

    fun refreshTodayIfDateChanged(): Boolean {
        val nowDay = DateMath.todayEpochDay()
        if (nowDay != todayEpochDay) {
            todayEpochDay = nowDay
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
            return true
        }
        return false
    }

    fun keyFor(colOffset: Int, row: Int): String =
        if (colOffset == TIME_COL) "t_$row"
        else "${DateMath.epochDayToKey(todayEpochDay + colOffset)}_$row"

    fun parseRowFromKey(key: String): Int {
        val sep = key.lastIndexOf('_')
        if (sep <= 0) return -1
        return key.substring(sep + 1).toIntOrNull() ?: -1
    }

    fun parseEpochDayFromKey(key: String): Int {
        if (key.startsWith("t_")) return Int.MIN_VALUE
        val sep = key.lastIndexOf('_')
        if (sep <= 0) return Int.MIN_VALUE
        return DateMath.parseDateKeyToEpochDay(key.substring(0, sep))
    }

    fun keyToColOffset(key: String): Int? {
        if (key.startsWith("t_")) return TIME_COL
        val ed = parseEpochDayFromKey(key)
        return if (ed == Int.MIN_VALUE) null else (ed - todayEpochDay)
    }

    fun getNonEmptyTextKeysInRow(row: Int): Set<String> = rowTextKeys[row] ?: emptySet()

    fun getColStats(epochDay: Int): IntArray? = colStats[epochDay]

    fun getCellSnapshot(key: String): CellSnapshot = CellSnapshot(
        text = cellText[key] ?: "",
        bg = cellBg[key],
        ink = cellInk[key],
        bold = cellBold[key]
    )

    private fun applySnapshotRaw(key: String, snap: CellSnapshot) {
        if (snap.text.isEmpty()) cellText.remove(key) else cellText[key] = snap.text
        if (snap.bg == null) cellBg.remove(key) else cellBg[key] = snap.bg
        if (snap.ink == null) cellInk.remove(key) else cellInk[key] = snap.ink
        if (snap.bold == null) cellBold.remove(key) else cellBold[key] = snap.bold

        val r = parseRowFromKey(key)
        if (r >= 0) {
            val set = rowTextKeys[r]
            if (snap.text.isEmpty()) {
                set?.remove(key)
                if (set != null && set.isEmpty()) rowTextKeys.remove(r)
            } else {
                (set ?: HashSet<String>().also { rowTextKeys[r] = it }).add(key)
            }
        }

        val ed = parseEpochDayFromKey(key)
        if (ed != Int.MIN_VALUE) {
            val set = colKeys[ed]
            if (snap.text.isEmpty() && snap.bg == null) {
                set?.remove(key)
                if (set != null && set.isEmpty()) colKeys.remove(ed)
            } else {
                (set ?: HashSet<String>().also { colKeys[ed] = it }).add(key)
            }
            recomputeColStat(ed)
        }
    }

    private fun recomputeColStat(epochDay: Int) {
        val keys = colKeys[epochDay]
        if (keys.isNullOrEmpty()) {
            colStats.remove(epochDay)
            return
        }
        var total = 0
        var green = 0
        for (k in keys) {
            val hasText = !(cellText[k].isNullOrBlank())
            val bg = cellBg[k]
            val hasStatusBg = (bg == COLOR_GREEN || bg == COLOR_RED || bg == COLOR_YELLOW)
            if (hasText || hasStatusBg) total++
            if (bg == COLOR_GREEN) green++
        }
        if (total == 0 && green == 0) colStats.remove(epochDay)
        else colStats[epochDay] = intArrayOf(total, green)
    }

    private fun rebuildSparseIndices() {
        rowTextKeys.clear()
        colKeys.clear()
        colStats.clear()

        for ((k, v) in cellText) {
            if (v.isEmpty()) continue
            val r = parseRowFromKey(k)
            if (r >= 0) rowTextKeys.getOrPut(r) { HashSet() }.add(k)
            val ed = parseEpochDayFromKey(k)
            if (ed != Int.MIN_VALUE) colKeys.getOrPut(ed) { HashSet() }.add(k)
        }
        for (k in cellBg.keys) {
            val ed = parseEpochDayFromKey(k)
            if (ed != Int.MIN_VALUE) colKeys.getOrPut(ed) { HashSet() }.add(k)
        }
        for (ed in colKeys.keys) {
            recomputeColStat(ed)
        }
    }

    private fun pushUndoOp(op: UndoOp) {
        if (undoStack.size >= maxUndo) undoStack.removeFirst()
        undoStack.addLast(op)
        redoStack.clear()
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun setTextLive(key: String, text: String) {
        val snap = getCellSnapshot(key).copy(text = text)
        applySnapshotRaw(key, snap)
    }

    fun recordTextUndoIfChanged(key: String, oldSnap: CellSnapshot, newSnap: CellSnapshot) {
        if (oldSnap != newSnap) {
            pushUndoOp(UndoOp.CellChange(key, oldSnap, newSnap))
        }
    }

    fun setCellSnapshot(key: String, newSnap: CellSnapshot, pushUndo: Boolean = true) {
        val oldSnap = getCellSnapshot(key)
        if (oldSnap == newSnap) return
        if (pushUndo) pushUndoOp(UndoOp.CellChange(key, oldSnap, newSnap))
        applySnapshotRaw(key, newSnap)
    }

    fun addRow(): Int {
        val newIdx = rowCount
        rowCount++
        pushUndoOp(UndoOp.RowAdd(newIdx))
        return newIdx
    }

    fun deleteRow(rowIndex: Int): Boolean {
        if (rowCount <= 1 || rowIndex < 0 || rowIndex >= rowCount) return false
        val allKeys = HashSet<String>()
        allKeys.addAll(cellText.keys)
        allKeys.addAll(cellBg.keys)
        allKeys.addAll(cellInk.keys)
        allKeys.addAll(cellBold.keys)

        val removed = ArrayList<Pair<String, CellSnapshot>>()
        val toShift = ArrayList<Triple<String, String, CellSnapshot>>()

        for (k in allKeys) {
            val sep = k.lastIndexOf('_')
            if (sep <= 0) continue
            val prefix = k.substring(0, sep)
            val r = k.substring(sep + 1).toIntOrNull() ?: continue
            val snap = getCellSnapshot(k)
            if (snap.isBlank()) continue
            if (r == rowIndex) {
                removed.add(k to snap)
            } else if (r > rowIndex) {
                toShift.add(Triple(k, "${prefix}_${r - 1}", snap))
            }
        }

        // Clear old entries being removed or shifted
        for ((k, _) in removed) applySnapshotRaw(k, CellSnapshot())
        for ((oldK, _, _) in toShift) applySnapshotRaw(oldK, CellSnapshot())
        for ((_, newK, snap) in toShift) applySnapshotRaw(newK, snap)

        rowCount--
        rebuildSparseIndices()
        pushUndoOp(UndoOp.RowDelete(rowIndex, removed))
        return true
    }

    private fun insertBlankRowAt(rowIndex: Int, restored: List<Pair<String, CellSnapshot>>) {
        val allKeys = HashSet<String>()
        allKeys.addAll(cellText.keys)
        allKeys.addAll(cellBg.keys)
        allKeys.addAll(cellInk.keys)
        allKeys.addAll(cellBold.keys)

        val toShift = ArrayList<Triple<String, String, CellSnapshot>>()
        for (k in allKeys) {
            val sep = k.lastIndexOf('_')
            if (sep <= 0) continue
            val prefix = k.substring(0, sep)
            val r = k.substring(sep + 1).toIntOrNull() ?: continue
            if (r >= rowIndex) {
                val snap = getCellSnapshot(k)
                if (!snap.isBlank()) {
                    toShift.add(Triple(k, "${prefix}_${r + 1}", snap))
                }
            }
        }
        for ((oldK, _, _) in toShift) applySnapshotRaw(oldK, CellSnapshot())
        for ((_, newK, snap) in toShift) applySnapshotRaw(newK, snap)
        for ((k, snap) in restored) applySnapshotRaw(k, snap)
        rowCount++
        rebuildSparseIndices()
    }

    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val op = undoStack.removeLast()
        when (op) {
            is UndoOp.CellChange -> applySnapshotRaw(op.key, op.oldSnap)
            is UndoOp.BatchChange -> {
                for (ch in op.changes.asReversed()) applySnapshotRaw(ch.key, ch.oldSnap)
                rowCount = op.oldRowCount.coerceAtLeast(1)
            }
            is UndoOp.RowAdd -> {
                val allKeys = HashSet<String>().apply {
                    addAll(cellText.keys); addAll(cellBg.keys); addAll(cellInk.keys); addAll(cellBold.keys)
                }
                for (k in allKeys) {
                    if (parseRowFromKey(k) == op.rowIndex) applySnapshotRaw(k, CellSnapshot())
                }
                rowCount = (rowCount - 1).coerceAtLeast(1)
            }
            is UndoOp.RowDelete -> insertBlankRowAt(op.rowIndex, op.removed)
        }
        redoStack.addLast(op)
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        return true
    }

    fun redo(): Boolean {
        if (redoStack.isEmpty()) return false
        val op = redoStack.removeLast()
        when (op) {
            is UndoOp.CellChange -> applySnapshotRaw(op.key, op.newSnap)
            is UndoOp.BatchChange -> {
                rowCount = max(rowCount, op.newRowCount)
                for (ch in op.changes) applySnapshotRaw(ch.key, ch.newSnap)
            }
            is UndoOp.RowAdd -> {
                rowCount = max(rowCount, op.rowIndex + 1)
            }
            is UndoOp.RowDelete -> {
                // Re-apply delete without touching redo stack
                val allKeys = HashSet<String>().apply {
                    addAll(cellText.keys); addAll(cellBg.keys); addAll(cellInk.keys); addAll(cellBold.keys)
                }
                val removed = ArrayList<Pair<String, CellSnapshot>>()
                val toShift = ArrayList<Triple<String, String, CellSnapshot>>()
                for (k in allKeys) {
                    val sep = k.lastIndexOf('_')
                    if (sep <= 0) continue
                    val prefix = k.substring(0, sep)
                    val r = k.substring(sep + 1).toIntOrNull() ?: continue
                    val snap = getCellSnapshot(k)
                    if (snap.isBlank()) continue
                    if (r == op.rowIndex) removed.add(k to snap)
                    else if (r > op.rowIndex) toShift.add(Triple(k, "${prefix}_${r - 1}", snap))
                }
                for ((k, _) in removed) applySnapshotRaw(k, CellSnapshot())
                for ((oldK, _, _) in toShift) applySnapshotRaw(oldK, CellSnapshot())
                for ((_, newK, snap) in toShift) applySnapshotRaw(newK, snap)
                rowCount = (rowCount - 1).coerceAtLeast(1)
                rebuildSparseIndices()
            }
        }
        undoStack.addLast(op)
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        return true
    }

    fun copyFullDay(colOffset: Int): Int {
        val epochDay = todayEpochDay + colOffset
        val keys = colKeys[epochDay]?.toList() ?: emptyList()
        val copy = HashMap<Int, CellSnapshot>()
        for (k in keys) {
            val r = parseRowFromKey(k)
            val snap = getCellSnapshot(k)
            if (r >= 0 && !snap.isBlank()) copy[r] = snap
        }
        copiedDay = copy
        copiedDayLabel = DateMath.shortDate(epochDay)
        return copy.size
    }

    fun pasteDay(targetColOffset: Int, dayData: Map<Int, CellSnapshot>? = copiedDay): Boolean {
        if (dayData.isNullOrEmpty()) return false
        val oldRows = rowCount
        var maxRow = rowCount - 1
        for (r in dayData.keys) if (r > maxRow) maxRow = r
        val newRows = maxRow + 1

        val changes = ArrayList<UndoOp.CellChange>()
        for ((r, snap) in dayData) {
            val k = keyFor(targetColOffset, r)
            val oldSnap = getCellSnapshot(k)
            if (oldSnap != snap) {
                changes.add(UndoOp.CellChange(k, oldSnap, snap))
                applySnapshotRaw(k, snap)
            }
        }
        if (changes.isEmpty()) return false
        rowCount = newRows
        pushUndoOp(UndoOp.BatchChange(changes, oldRows, newRows))
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        return true
    }

    fun clearFullDay(colOffset: Int): Boolean {
        val epochDay = todayEpochDay + colOffset
        val keys = colKeys[epochDay]?.toList() ?: return false
        val changes = ArrayList<UndoOp.CellChange>()
        for (k in keys) {
            val oldSnap = getCellSnapshot(k)
            if (!oldSnap.isBlank()) {
                changes.add(UndoOp.CellChange(k, oldSnap, CellSnapshot()))
                applySnapshotRaw(k, CellSnapshot())
            }
        }
        if (changes.isEmpty()) return false
        pushUndoOp(UndoOp.BatchChange(changes, rowCount, rowCount))
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        return true
    }

    fun saveTimeColumnAsTemplate(): Int {
        timeTemplate.clear()
        for (r in 0 until rowCount) {
            val snap = getCellSnapshot(keyFor(TIME_COL, r))
            if (!snap.isBlank()) timeTemplate[r] = snap
        }
        return timeTemplate.size
    }

    fun applyTimeTemplate(): Boolean {
        if (timeTemplate.isEmpty()) return false
        val oldRows = rowCount
        var maxRow = rowCount - 1
        for (r in timeTemplate.keys) if (r > maxRow) maxRow = r
        val newRows = maxRow + 1
        val changes = ArrayList<UndoOp.CellChange>()
        for ((r, snap) in timeTemplate) {
            val k = keyFor(TIME_COL, r)
            val oldSnap = getCellSnapshot(k)
            if (oldSnap != snap) {
                changes.add(UndoOp.CellChange(k, oldSnap, snap))
                applySnapshotRaw(k, snap)
            }
        }
        if (changes.isEmpty()) return false
        rowCount = newRows
        pushUndoOp(UndoOp.BatchChange(changes, oldRows, newRows))
        return true
    }

    fun rebuildSearchIndex(resetIndex: Boolean) {
        searchMatches.clear()
        searchMatchKeys.clear()
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            currentMatchIdx = -1
            return
        }
        for ((k, v) in cellText) {
            if (v.isNotEmpty() && v.contains(q, ignoreCase = true)) {
                val col = keyToColOffset(k) ?: continue
                val row = parseRowFromKey(k)
                if (row < 0) continue
                searchMatches.add(SearchMatch(col, row, k))
                searchMatchKeys.add(k)
            }
        }
        searchMatches.sortWith(compareBy({ if (it.colOffset == TIME_COL) Int.MIN_VALUE else it.colOffset }, { it.row }))
        currentMatchIdx = when {
            searchMatches.isEmpty() -> -1
            resetIndex || currentMatchIdx < 0 -> 0
            currentMatchIdx >= searchMatches.size -> searchMatches.size - 1
            else -> currentMatchIdx
        }
    }

    fun currentMatch(): SearchMatch? =
        if (currentMatchIdx in searchMatches.indices) searchMatches[currentMatchIdx] else null

    fun nextMatch(): SearchMatch? {
        if (searchMatches.isEmpty()) return null
        currentMatchIdx = (currentMatchIdx + 1) % searchMatches.size
        return searchMatches[currentMatchIdx]
    }

    fun prevMatch(): SearchMatch? {
        if (searchMatches.isEmpty()) return null
        currentMatchIdx = (currentMatchIdx - 1 + searchMatches.size) % searchMatches.size
        return searchMatches[currentMatchIdx]
    }

    private data class SaveBundle(
        val rows: Int,
        val font: Double,
        val zoom: Double,
        val bold: Boolean,
        val ink: Int,
        val box: Int,
        val textCopy: HashMap<String, String>,
        val bgCopy: HashMap<String, Int>,
        val inkCopy: HashMap<String, Int>,
        val boldCopy: HashMap<String, Boolean>,
        val templateCopy: HashMap<Int, CellSnapshot>
    )

    private fun makeSaveBundle(): SaveBundle = SaveBundle(
        rows = rowCount,
        font = fontSizeSp.toDouble(),
        zoom = zoomScale.toDouble(),
        bold = activeBold,
        ink = activeInk,
        box = activeBoxColor,
        textCopy = HashMap(cellText),
        bgCopy = HashMap(cellBg),
        inkCopy = HashMap(cellInk),
        boldCopy = HashMap(cellBold),
        templateCopy = HashMap(timeTemplate)
    )

    private fun bundleToJson(b: SaveBundle): String {
        val root = JSONObject().apply {
            put("rows", b.rows)
            put("font", b.font)
            put("zoom", b.zoom)
            put("bold", b.bold)
            put("ink", b.ink)
            put("box", b.box)
            put("text", JSONObject().apply { b.textCopy.forEach { (k, v) -> if (v.isNotEmpty()) put(k, v) } })
            put("bg", JSONObject().apply { b.bgCopy.forEach { (k, v) -> put(k, v) } })
            put("inkMap", JSONObject().apply { b.inkCopy.forEach { (k, v) -> put(k, v) } })
            put("boldMap", JSONObject().apply { b.boldCopy.forEach { (k, v) -> if (v) put(k, true) } })
            put("timeTemplate", JSONObject().apply {
                b.templateCopy.forEach { (r, snap) ->
                    put(r.toString(), JSONObject().apply {
                        put("t", snap.text)
                        if (snap.bg != null) put("b", snap.bg)
                        if (snap.ink != null) put("i", snap.ink)
                        if (snap.bold != null) put("bd", snap.bold)
                    })
                }
            })
        }
        return root.toString()
    }

    fun buildJsonString(): String = bundleToJson(makeSaveBundle())

    private fun atomicWrite(target: File, content: String): Boolean {
        return try {
            val parent = target.parentFile ?: return false
            if (!parent.exists()) parent.mkdirs()
            val tmp = File(parent, target.name + ".tmp")
            val bak = File(parent, target.name + ".bak")
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(Charsets.UTF_8))
                fos.flush()
                try { fos.fd.sync() } catch (_: Throwable) {}
            }
            if (target.exists()) {
                try {
                    if (bak.exists()) bak.delete()
                    target.copyTo(bak, overwrite = true)
                } catch (_: Throwable) {}
            }
            if (!tmp.renameTo(target)) {
                target.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun saveAsync(writeDownloads: Boolean, onDone: (String) -> Unit) {
        val bundle = makeSaveBundle()
        val label = SimpleDateFormat("dd MMM", Locale.US).format(Date())
        try {
            ioExecutor.execute {
                val json = bundleToJson(bundle)
                val okLocal = atomicWrite(File(context.filesDir, BACKUP_FILENAME), json)
                if (writeDownloads) {
                    try {
                        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        if (dl != null && (dl.exists() || dl.mkdirs())) {
                            atomicWrite(File(dl, BACKUP_FILENAME), json)
                        }
                    } catch (_: Throwable) {}
                }
                val status = if (okLocal) "Saved $label" else "Save err"
                mainHandler.post { onDone(status) }
            }
        } catch (_: Throwable) {
            onDone("Save err")
        }
    }

    fun quickRestore(): Boolean {
        val candidates = ArrayList<File>()
        try {
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (dl != null) candidates.add(File(dl, BACKUP_FILENAME))
        } catch (_: Throwable) {}
        candidates.add(File(context.filesDir, BACKUP_FILENAME))
        candidates.add(File(context.filesDir, "$BACKUP_FILENAME.bak"))
        for (f in candidates) {
            if (f.exists() && f.length() > 2L) {
                try {
                    if (importFromJson(f.readText(Charsets.UTF_8))) return true
                } catch (_: Throwable) {}
            }
        }
        return false
    }

    fun importFromJson(raw: String): Boolean {
        return try {
            val root = JSONObject(raw)
            val newRows = root.optInt("rows", 14).coerceAtLeast(1)
            val newFont = root.optDouble("font", 14.0).toFloat().coerceIn(10f, 22f)
            val newZoom = NativeEngine.clampZoomSafe(root.optDouble("zoom", 1.0).toFloat())
            val newBold = root.optBoolean("bold", false)
            val newInk = root.optInt("ink", COLOR_DEFAULT_INK)
            val newBox = root.optInt("box", COLOR_GREEN)

            val newText = HashMap<String, String>()
            val newBg = HashMap<String, Int>()
            val newInkMap = HashMap<String, Int>()
            val newBoldMap = HashMap<String, Boolean>()
            val newTemplate = HashMap<Int, CellSnapshot>()

            root.optJSONObject("text")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    val v = o.optString(k)
                    if (v.isNotEmpty()) newText[k] = v
                }
            }
            root.optJSONObject("bg")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    newBg[k] = o.optInt(k)
                }
            }
            root.optJSONObject("inkMap")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    newInkMap[k] = o.optInt(k)
                }
            }
            root.optJSONObject("boldMap")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val k = it.next()
                    if (o.optBoolean(k, false)) newBoldMap[k] = true
                }
            }
            root.optJSONObject("timeTemplate")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val rStr = it.next()
                    val r = rStr.toIntOrNull() ?: continue
                    val obj = o.optJSONObject(rStr) ?: continue
                    newTemplate[r] = CellSnapshot(
                        text = obj.optString("t", ""),
                        bg = if (obj.has("b")) obj.optInt("b") else null,
                        ink = if (obj.has("i")) obj.optInt("i") else null,
                        bold = if (obj.has("bd")) obj.optBoolean("bd") else null
                    )
                }
            }

            rowCount = newRows
            fontSizeSp = newFont
            zoomScale = newZoom
            activeBold = newBold
            activeInk = newInk
            activeBoxColor = newBox
            cellText.clear(); cellText.putAll(newText)
            cellBg.clear(); cellBg.putAll(newBg)
            cellInk.clear(); cellInk.putAll(newInkMap)
            cellBold.clear(); cellBold.putAll(newBoldMap)
            timeTemplate.clear(); timeTemplate.putAll(newTemplate)
            undoStack.clear()
            redoStack.clear()
            rebuildSparseIndices()
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = true)
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun loadInternalOrDownloads() {
        val candidates = listOf(
            File(context.filesDir, BACKUP_FILENAME),
            File(context.filesDir, "$BACKUP_FILENAME.bak"),
            try {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), BACKUP_FILENAME)
            } catch (_: Throwable) { null }
        )
        for (f in candidates) {
            if (f != null && f.exists() && f.length() > 2L) {
                try {
                    if (importFromJson(f.readText(Charsets.UTF_8))) return
                } catch (_: Throwable) {}
            }
        }
    }

    fun shutdown() {
        try { ioExecutor.shutdown() } catch (_: Throwable) {}
    }
}
