package com.abhishek.sheetplanner

import android.content.Context
import android.graphics.Color
import android.os.Environment
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.UUID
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

data class TrashEntry(
    val id: String,
    val type: String, // "row" or "day"
    val label: String,
    val deletedAt: Long,
    val epochDay: Int,
    val cells: HashMap<String, CellSnapshot>
)

data class RangeStats(
    val green: Int,
    val red: Int,
    val yellow: Int,
    val otherText: Int
) {
    val decided: Int get() = green + red + yellow
    val percent: Int get() = if (decided == 0) 0 else (green * 100) / decided
}

data class ProgressReport(
    val today: RangeStats,
    val last7: RangeStats,
    val last30: RangeStats,
    val greenStreak: Int,
    val perfectStreak: Int
)

private sealed class UndoOp {
    data class CellChange(val key: String, val oldSnap: CellSnapshot, val newSnap: CellSnapshot) : UndoOp()
    data class BatchChange(
        val changes: List<CellChange>,
        val oldRowCount: Int,
        val newRowCount: Int
    ) : UndoOp()
    data class RowAdd(val rowIndex: Int) : UndoOp()
    data class RowInsert(val rowIndex: Int) : UndoOp()
    data class RowMove(val rowA: Int, val rowB: Int) : UndoOp()
    data class RowDelete(val rowIndex: Int, val removed: List<Pair<String, CellSnapshot>>) : UndoOp()
}

class PlannerStore(private val context: Context) {

    companion object {
        const val TIME_COL = Int.MIN_VALUE
        const val MIN_COL_OFFSET = -36500
        const val MAX_COL_OFFSET = 36500
        const val BACKUP_FILENAME = "SheetPlanner_daily_backup.json"
        const val SUNDAY_BACKUP_FILENAME = "SheetPlanner_weekly_sunday_backup.json"
        private const val TRASH_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L

        val COLOR_GREEN: Int = Color.parseColor("#D4EDDA")
        val COLOR_RED: Int = Color.parseColor("#F8D7DA")
        val COLOR_YELLOW: Int = Color.parseColor("#FFF3CD")
        val COLOR_WHITE: Int = Color.WHITE
        val COLOR_DEFAULT_INK: Int = Color.parseColor("#111111")
    }

    var dayCutoffHour: Int = 0
    var todayEpochDay: Int = DateMath.todayEpochDay(0)
        private set

    var rowCount = 14
    var fontSizeSp = 14f
    var zoomScale = 1.0f
    var colWidthScale = 1.0f
    var activeBold = false
    var activeInk = COLOR_DEFAULT_INK
    var activeBoxColor = COLOR_GREEN
    var stampMode = false
    var readOnlyLock = false
    var searchQuery = ""

    var copiedCell: CellSnapshot? = null
    var copiedDay: HashMap<Int, CellSnapshot>? = null
    var copiedDayLabel: String = ""
    val timeTemplate = HashMap<Int, CellSnapshot>()
    val trash = ArrayList<TrashEntry>()

    val cellText = HashMap<String, String>()
    val cellBg = HashMap<String, Int>()
    val cellInk = HashMap<String, Int>()
    val cellBold = HashMap<String, Boolean>()

    // Sparse indices for O(active) height calculation & O(1) header stats
    private val rowTextKeys = HashMap<Int, HashSet<String>>()
    private val colKeys = HashMap<Int, HashSet<String>>()
    private val colStats = HashMap<Int, IntArray>() // epochDay -> [total, green]

    // Fast epochDay -> dateKey cache
    private val dateKeyCache = HashMap<Int, String>(256)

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
        todayEpochDay = DateMath.todayEpochDay(dayCutoffHour)
        pruneTrash()
    }

    fun getDateKeyCached(epochDay: Int): String {
        val hit = dateKeyCache[epochDay]
        if (hit != null) return hit
        if (dateKeyCache.size > 600) dateKeyCache.clear()
        return DateMath.epochDayToKey(epochDay).also { dateKeyCache[epochDay] = it }
    }

    fun setDayCutoff(hour: Int) {
        dayCutoffHour = hour.coerceIn(0, 8)
        todayEpochDay = DateMath.todayEpochDay(dayCutoffHour)
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
    }

    fun refreshTodayIfDateChanged(): Boolean {
        val nowDay = DateMath.todayEpochDay(dayCutoffHour)
        if (nowDay != todayEpochDay) {
            todayEpochDay = nowDay
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
            return true
        }
        return false
    }

    fun keyFor(colOffset: Int, row: Int): String =
        if (colOffset == TIME_COL) "t_$row"
        else "${getDateKeyCached(todayEpochDay + colOffset)}_$row"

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
        for (ed in colKeys.keys) recomputeColStat(ed)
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
        if (oldSnap != newSnap) pushUndoOp(UndoOp.CellChange(key, oldSnap, newSnap))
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

    private fun shiftRowsDownFrom(rowIndex: Int, inserted: List<Pair<String, CellSnapshot>> = emptyList()) {
        val allKeys = HashSet<String>().apply {
            addAll(cellText.keys); addAll(cellBg.keys); addAll(cellInk.keys); addAll(cellBold.keys)
        }
        val toShift = ArrayList<Triple<String, String, CellSnapshot>>()
        for (k in allKeys) {
            val sep = k.lastIndexOf('_')
            if (sep <= 0) continue
            val prefix = k.substring(0, sep)
            val r = k.substring(sep + 1).toIntOrNull() ?: continue
            if (r >= rowIndex) {
                val snap = getCellSnapshot(k)
                if (!snap.isBlank()) toShift.add(Triple(k, "${prefix}_${r + 1}", snap))
            }
        }
        for ((oldK, _, _) in toShift) applySnapshotRaw(oldK, CellSnapshot())
        for ((_, newK, snap) in toShift) applySnapshotRaw(newK, snap)
        for ((k, snap) in inserted) applySnapshotRaw(k, snap)
        rowCount++
        rebuildSparseIndices()
    }

    private fun removeRowRaw(rowIndex: Int): List<Pair<String, CellSnapshot>> {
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
            if (r == rowIndex) removed.add(k to snap)
            else if (r > rowIndex) toShift.add(Triple(k, "${prefix}_${r - 1}", snap))
        }
        for ((k, _) in removed) applySnapshotRaw(k, CellSnapshot())
        for ((oldK, _, _) in toShift) applySnapshotRaw(oldK, CellSnapshot())
        for ((_, newK, snap) in toShift) applySnapshotRaw(newK, snap)
        rowCount = (rowCount - 1).coerceAtLeast(1)
        rebuildSparseIndices()
        return removed
    }

    private fun swapRowsRaw(rowA: Int, rowB: Int) {
        if (rowA == rowB || rowA !in 0 until rowCount || rowB !in 0 until rowCount) return
        val allPrefixes = HashSet<String>()
        val scan = { map: Map<String, *> ->
            for (k in map.keys) {
                val sep = k.lastIndexOf('_')
                if (sep <= 0) continue
                val r = k.substring(sep + 1).toIntOrNull() ?: continue
                if (r == rowA || r == rowB) allPrefixes.add(k.substring(0, sep))
            }
        }
        scan(cellText); scan(cellBg); scan(cellInk); scan(cellBold)

        for (prefix in allPrefixes) {
            val kA = "${prefix}_$rowA"
            val kB = "${prefix}_$rowB"
            val sA = getCellSnapshot(kA)
            val sB = getCellSnapshot(kB)
            applySnapshotRaw(kA, sB)
            applySnapshotRaw(kB, sA)
        }
        rebuildSparseIndices()
    }

    fun insertRowAbove(rowIndex: Int) {
        val idx = rowIndex.coerceIn(0, rowCount)
        shiftRowsDownFrom(idx)
        pushUndoOp(UndoOp.RowInsert(idx))
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
    }

    fun moveRow(rowIndex: Int, delta: Int): Boolean {
        val target = rowIndex + delta
        if (rowIndex !in 0 until rowCount || target !in 0 until rowCount) return false
        swapRowsRaw(rowIndex, target)
        pushUndoOp(UndoOp.RowMove(rowIndex, target))
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        return true
    }

    private fun pruneTrash() {
        val cutoff = System.currentTimeMillis() - TRASH_MAX_AGE_MS
        trash.removeAll { it.deletedAt < cutoff }
        if (trash.size > 60) {
            trash.sortByDescending { it.deletedAt }
            while (trash.size > 60) trash.removeAt(trash.size - 1)
        }
    }

    fun deleteRow(rowIndex: Int): Boolean {
        if (rowCount <= 1 || rowIndex < 0 || rowIndex >= rowCount) return false
        val removed = removeRowRaw(rowIndex)
        if (removed.isNotEmpty()) {
            val trashCells = HashMap<String, CellSnapshot>()
            var timeLabel = ""
            for ((k, snap) in removed) {
                val sep = k.lastIndexOf('_')
                if (sep > 0) {
                    val prefix = k.substring(0, sep)
                    trashCells[prefix] = snap
                    if (prefix == "t" && snap.text.isNotEmpty()) timeLabel = snap.text
                }
            }
            val title = if (timeLabel.isNotEmpty()) "Row #${rowIndex + 1} ($timeLabel)" else "Row #${rowIndex + 1} (${removed.size} cells)"
            trash.add(0, TrashEntry(UUID.randomUUID().toString(), "row", title, System.currentTimeMillis(), 0, trashCells))
            pruneTrash()
        }
        pushUndoOp(UndoOp.RowDelete(rowIndex, removed))
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        return true
    }

    fun restoreTrashEntry(id: String): String? {
        pruneTrash()
        val idx = trash.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val entry = trash[idx]
        if (entry.type == "row") {
            val oldRows = rowCount
            val newRow = rowCount
            val changes = ArrayList<UndoOp.CellChange>()
            for ((prefix, snap) in entry.cells) {
                val k = "${prefix}_$newRow"
                changes.add(UndoOp.CellChange(k, CellSnapshot(), snap))
                applySnapshotRaw(k, snap)
            }
            rowCount++
            pushUndoOp(UndoOp.BatchChange(changes, oldRows, rowCount))
            trash.removeAt(idx)
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
            return "Restored at Row #${newRow + 1}"
        } else if (entry.type == "day") {
            val dayMap = HashMap<Int, CellSnapshot>()
            for ((rStr, snap) in entry.cells) {
                val r = rStr.toIntOrNull() ?: continue
                dayMap[r] = snap
            }
            val targetOffset = entry.epochDay - todayEpochDay
            pasteDay(targetOffset, dayMap)
            trash.removeAt(idx)
            return "Restored ${DateMath.shortDate(entry.epochDay)}"
        }
        return null
    }

    fun deleteTrashEntry(id: String) {
        trash.removeAll { it.id == id }
    }

    fun emptyTrash() {
        trash.clear()
    }

    fun undo(): Boolean {
        if (undoStack.isEmpty()) return false
        val op = undoStack.removeLast()
        when (op) {
            is UndoOp.CellChange -> applySnapshotRaw(op.key, op.oldSnap)
            is UndoOp.BatchChange -> {
                for (ch in op.changes.asReversed()) applySnapshotRaw(ch.key, ch.oldSnap)
                rowCount = op.oldRowCount.coerceAtLeast(1)
                rebuildSparseIndices()
            }
            is UndoOp.RowAdd -> {
                removeRowRaw(op.rowIndex)
            }
            is UndoOp.RowInsert -> {
                removeRowRaw(op.rowIndex)
            }
            is UndoOp.RowMove -> {
                swapRowsRaw(op.rowA, op.rowB)
            }
            is UndoOp.RowDelete -> shiftRowsDownFrom(op.rowIndex, op.removed)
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
                rebuildSparseIndices()
            }
            is UndoOp.RowAdd -> rowCount = max(rowCount, op.rowIndex + 1)
            is UndoOp.RowInsert -> shiftRowsDownFrom(op.rowIndex)
            is UndoOp.RowMove -> swapRowsRaw(op.rowA, op.rowB)
            is UndoOp.RowDelete -> removeRowRaw(op.rowIndex)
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

    fun carryPendingToTomorrow(colOffset: Int, move: Boolean): Int {
        val srcEpoch = todayEpochDay + colOffset
        val dstOffset = colOffset + 1
        val keys = colKeys[srcEpoch]?.toList() ?: return 0

        val pending = ArrayList<Pair<Int, CellSnapshot>>()
        for (k in keys) {
            val r = parseRowFromKey(k)
            if (r < 0) continue
            val snap = getCellSnapshot(k)
            if (snap.bg == COLOR_RED || snap.bg == COLOR_YELLOW) {
                pending.add(r to snap)
            }
        }
        if (pending.isEmpty()) return 0
        pending.sortBy { it.first }

        val oldRows = rowCount
        val changes = ArrayList<UndoOp.CellChange>()
        val usedDstRows = HashSet<Int>()

        for ((srcRow, snap) in pending) {
            var targetRow = srcRow
            var dstKey = keyFor(dstOffset, targetRow)
            if (!getCellSnapshot(dstKey).isBlank() || targetRow in usedDstRows) {
                var r = 0
                while (r < rowCount + pending.size + 4) {
                    val tryKey = keyFor(dstOffset, r)
                    if (getCellSnapshot(tryKey).isBlank() && r !in usedDstRows) {
                        targetRow = r
                        dstKey = tryKey
                        break
                    }
                    r++
                }
            }
            usedDstRows.add(targetRow)
            if (targetRow >= rowCount) rowCount = targetRow + 1

            val oldDst = getCellSnapshot(dstKey)
            changes.add(UndoOp.CellChange(dstKey, oldDst, snap))
            applySnapshotRaw(dstKey, snap)

            if (move) {
                val srcKey = keyFor(colOffset, srcRow)
                val oldSrc = getCellSnapshot(srcKey)
                changes.add(UndoOp.CellChange(srcKey, oldSrc, CellSnapshot()))
                applySnapshotRaw(srcKey, CellSnapshot())
            }
        }

        if (changes.isNotEmpty()) {
            pushUndoOp(UndoOp.BatchChange(changes, oldRows, rowCount))
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        }
        return pending.size
    }

    fun pushRevision(colOffset: Int, row: Int, dayOffsets: IntArray): Int {
        val srcKey = keyFor(colOffset, row)
        val srcSnap = getCellSnapshot(srcKey)
        if (srcSnap.text.isBlank()) return 0
        val revSnap = srcSnap.copy(bg = COLOR_YELLOW)

        val oldRows = rowCount
        val changes = ArrayList<UndoOp.CellChange>()
        var placed = 0

        for (d in dayOffsets) {
            val targetCol = (colOffset + d).coerceIn(MIN_COL_OFFSET, MAX_COL_OFFSET)
            var targetRow = row
            var targetKey = keyFor(targetCol, targetRow)
            if (!getCellSnapshot(targetKey).isBlank()) {
                var r = 0
                while (r < rowCount + 5) {
                    val tryKey = keyFor(targetCol, r)
                    if (getCellSnapshot(tryKey).isBlank()) {
                        targetRow = r
                        targetKey = tryKey
                        break
                    }
                    r++
                }
            }
            if (targetRow >= rowCount) rowCount = targetRow + 1
            val oldTarget = getCellSnapshot(targetKey)
            changes.add(UndoOp.CellChange(targetKey, oldTarget, revSnap))
            applySnapshotRaw(targetKey, revSnap)
            placed++
        }

        if (changes.isNotEmpty()) {
            pushUndoOp(UndoOp.BatchChange(changes, oldRows, rowCount))
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        }
        return placed
    }

    fun clearFullDay(colOffset: Int): Boolean {
        val epochDay = todayEpochDay + colOffset
        val keys = colKeys[epochDay]?.toList() ?: return false
        val changes = ArrayList<UndoOp.CellChange>()
        val trashCells = HashMap<String, CellSnapshot>()

        for (k in keys) {
            val oldSnap = getCellSnapshot(k)
            if (!oldSnap.isBlank()) {
                val r = parseRowFromKey(k)
                if (r >= 0) trashCells[r.toString()] = oldSnap
                changes.add(UndoOp.CellChange(k, oldSnap, CellSnapshot()))
                applySnapshotRaw(k, CellSnapshot())
            }
        }
        if (changes.isEmpty()) return false
        if (trashCells.isNotEmpty()) {
            val label = "${DateMath.shortDate(epochDay)} (${trashCells.size} cells)"
            trash.add(0, TrashEntry(UUID.randomUUID().toString(), "day", label, System.currentTimeMillis(), epochDay, trashCells))
            pruneTrash()
        }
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

    fun computeProgressReport(): ProgressReport {
        fun statsForDays(daysBack: Int): RangeStats {
            var g = 0; var r = 0; var y = 0; var o = 0
            for (d in 0 until daysBack) {
                val ed = todayEpochDay - d
                val keys = colKeys[ed] ?: continue
                for (k in keys) {
                    val bg = cellBg[k]
                    val hasText = !cellText[k].isNullOrBlank()
                    when (bg) {
                        COLOR_GREEN -> g++
                        COLOR_RED -> r++
                        COLOR_YELLOW -> y++
                        else -> if (hasText) o++
                    }
                }
            }
            return RangeStats(g, r, y, o)
        }

        val todayStats = statsForDays(1)
        val weekStats = statsForDays(7)
        val monthStats = statsForDays(30)

        // Streak: count consecutive days ending Today (or Yesterday if Today has no green yet)
        var greenStreak = 0
        var startDay = todayEpochDay
        val todayStat = colStats[todayEpochDay]
        if (todayStat == null || todayStat[1] == 0) {
            startDay = todayEpochDay - 1
        }
        for (d in 0..365) {
            val st = colStats[startDay - d]
            if (st != null && st[1] > 0) greenStreak++ else break
        }

        var perfectStreak = 0
        var pStart = todayEpochDay
        val pToday = colStats[todayEpochDay]
        if (pToday == null || pToday[0] == 0 || pToday[1] < pToday[0]) {
            pStart = todayEpochDay - 1
        }
        for (d in 0..365) {
            val st = colStats[pStart - d]
            if (st != null && st[0] > 0 && st[1] == st[0]) perfectStreak++ else break
        }

        return ProgressReport(todayStats, weekStats, monthStats, greenStreak, perfectStreak)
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
        val colWidthScale: Double,
        val dayCutoffHour: Int,
        val readOnlyLock: Boolean,
        val bold: Boolean,
        val ink: Int,
        val box: Int,
        val textCopy: HashMap<String, String>,
        val bgCopy: HashMap<String, Int>,
        val inkCopy: HashMap<String, Int>,
        val boldCopy: HashMap<String, Boolean>,
        val templateCopy: HashMap<Int, CellSnapshot>,
        val trashCopy: ArrayList<TrashEntry>
    )

    private fun makeSaveBundle(): SaveBundle {
        pruneTrash()
        return SaveBundle(
            rows = rowCount,
            font = fontSizeSp.toDouble(),
            zoom = zoomScale.toDouble(),
            colWidthScale = colWidthScale.toDouble(),
            dayCutoffHour = dayCutoffHour,
            readOnlyLock = readOnlyLock,
            bold = activeBold,
            ink = activeInk,
            box = activeBoxColor,
            textCopy = HashMap(cellText),
            bgCopy = HashMap(cellBg),
            inkCopy = HashMap(cellInk),
            boldCopy = HashMap(cellBold),
            templateCopy = HashMap(timeTemplate),
            trashCopy = ArrayList(trash)
        )
    }

    private fun bundleToJson(b: SaveBundle): String {
        val root = JSONObject().apply {
            put("rows", b.rows)
            put("font", b.font)
            put("zoom", b.zoom)
            put("colWidthScale", b.colWidthScale)
            put("dayCutoffHour", b.dayCutoffHour)
            put("readOnlyLock", b.readOnlyLock)
            put("bold", b.bold)
            put("ink", b.ink)
            put("box", b.box)
            put("text", JSONObject().apply { b.textCopy.forEach { (k, v) -> if (v.isNotEmpty()) put(k, v) } })
            put("bg", JSONObject().apply { b.bgCopy.forEach { (k, v) -> put(k, v) } })
            put("inkMap", JSONObject().apply { b.inkCopy.forEach { (k, v) -> put(k, v) } })
            put("boldMap", JSONObject().apply { b.boldCopy.forEach { (k, v) -> if (v) put(k, true) } })
            put("timeTemplate", JSONObject().apply {
                b.templateCopy.forEach { (r, snap) ->
                    put(r.toString(), snapToJson(snap))
                }
            })
            put("trash", JSONArray().apply {
                b.trashCopy.forEach { tr ->
                    put(JSONObject().apply {
                        put("id", tr.id)
                        put("type", tr.type)
                        put("label", tr.label)
                        put("deletedAt", tr.deletedAt)
                        put("epochDay", tr.epochDay)
                        put("cells", JSONObject().apply {
                            tr.cells.forEach { (k, snap) -> put(k, snapToJson(snap)) }
                        })
                    })
                }
            })
        }
        return root.toString()
    }

    private fun snapToJson(snap: CellSnapshot): JSONObject = JSONObject().apply {
        put("t", snap.text)
        if (snap.bg != null) put("b", snap.bg)
        if (snap.ink != null) put("i", snap.ink)
        if (snap.bold != null) put("bd", snap.bold)
    }

    private fun snapFromJson(obj: JSONObject): CellSnapshot = CellSnapshot(
        text = obj.optString("t", ""),
        bg = if (obj.has("b")) obj.optInt("b") else null,
        ink = if (obj.has("i")) obj.optInt("i") else null,
        bold = if (obj.has("bd")) obj.optBoolean("bd") else null
    )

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
            if (target.exists() && target.length() > 16L) {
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
        val hasContent = bundle.textCopy.isNotEmpty() || bundle.bgCopy.isNotEmpty()
        val isSunday = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) == Calendar.SUNDAY
        val label = SimpleDateFormat("dd MMM", Locale.US).format(Date())
        try {
            ioExecutor.execute {
                val json = bundleToJson(bundle)
                val targetLocal = File(context.filesDir, BACKUP_FILENAME)
                val okLocal = atomicWrite(targetLocal, json)

                // Separate weekly Sunday backup slot (protected from empty-sheet overwrite)
                if (isSunday && hasContent) {
                    atomicWrite(File(context.filesDir, SUNDAY_BACKUP_FILENAME), json)
                }

                if (writeDownloads && hasContent) {
                    try {
                        val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                        if (dl != null && (dl.exists() || dl.mkdirs())) {
                            atomicWrite(File(dl, BACKUP_FILENAME), json)
                            if (isSunday) {
                                atomicWrite(File(dl, SUNDAY_BACKUP_FILENAME), json)
                            }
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

    fun quickRestore(preferSunday: Boolean = false): Boolean {
        val candidates = ArrayList<File>()
        if (preferSunday) {
            candidates.add(File(context.filesDir, SUNDAY_BACKUP_FILENAME))
            try {
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dl != null) candidates.add(File(dl, SUNDAY_BACKUP_FILENAME))
            } catch (_: Throwable) {}
        } else {
            try {
                val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                if (dl != null) candidates.add(File(dl, BACKUP_FILENAME))
            } catch (_: Throwable) {}
            candidates.add(File(context.filesDir, BACKUP_FILENAME))
            candidates.add(File(context.filesDir, "$BACKUP_FILENAME.bak"))
            candidates.add(File(context.filesDir, SUNDAY_BACKUP_FILENAME))
        }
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
            val newColW = root.optDouble("colWidthScale", 1.0).toFloat().coerceIn(0.7f, 2.0f)
            val newCutoff = root.optInt("dayCutoffHour", 0).coerceIn(0, 8)
            val newLock = root.optBoolean("readOnlyLock", false)
            val newBold = root.optBoolean("bold", false)
            val newInk = root.optInt("ink", COLOR_DEFAULT_INK)
            val newBox = root.optInt("box", COLOR_GREEN)

            val newText = HashMap<String, String>()
            val newBg = HashMap<String, Int>()
            val newInkMap = HashMap<String, Int>()
            val newBoldMap = HashMap<String, Boolean>()
            val newTemplate = HashMap<Int, CellSnapshot>()
            val newTrash = ArrayList<TrashEntry>()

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
                    newTemplate[r] = snapFromJson(obj)
                }
            }
            root.optJSONArray("trash")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val cells = HashMap<String, CellSnapshot>()
                    obj.optJSONObject("cells")?.let { cObj ->
                        val it = cObj.keys()
                        while (it.hasNext()) {
                            val ck = it.next()
                            val sv = cObj.optJSONObject(ck) ?: continue
                            cells[ck] = snapFromJson(sv)
                        }
                    }
                    newTrash.add(
                        TrashEntry(
                            id = obj.optString("id", UUID.randomUUID().toString()),
                            type = obj.optString("type", "row"),
                            label = obj.optString("label", "Item"),
                            deletedAt = obj.optLong("deletedAt", System.currentTimeMillis()),
                            epochDay = obj.optInt("epochDay", 0),
                            cells = cells
                        )
                    )
                }
            }

            rowCount = newRows
            fontSizeSp = newFont
            zoomScale = newZoom
            colWidthScale = newColW
            dayCutoffHour = newCutoff
            todayEpochDay = DateMath.todayEpochDay(dayCutoffHour)
            readOnlyLock = newLock
            activeBold = newBold
            activeInk = newInk
            activeBoxColor = newBox
            cellText.clear(); cellText.putAll(newText)
            cellBg.clear(); cellBg.putAll(newBg)
            cellInk.clear(); cellInk.putAll(newInkMap)
            cellBold.clear(); cellBold.putAll(newBoldMap)
            timeTemplate.clear(); timeTemplate.putAll(newTemplate)
            trash.clear(); trash.addAll(newTrash)
            pruneTrash()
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
            File(context.filesDir, SUNDAY_BACKUP_FILENAME),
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
