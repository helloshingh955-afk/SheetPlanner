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
import kotlin.math.roundToInt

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
    val packedKey: Long
)

data class PendingItem(
    val colOffset: Int,
    val epochDay: Int,
    val row: Int,
    val packedKey: Long,
    val text: String,
    val bg: Int,
    val timeLabel: String
)

data class TrashEntry(
    val id: String,
    val type: String,
    val label: String,
    val deletedAt: Long,
    val epochDay: Int,
    val cells: HashMap<String, CellSnapshot>
)

data class RangeStats(
    val green: Int,
    val red: Int,
    val yellow: Int,
    val otherText: Int,
    val totalMins: Int,
    val greenMins: Int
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
    data class CellChange(val key: Long, val oldSnap: CellSnapshot, val newSnap: CellSnapshot) : UndoOp()
    data class BatchChange(
        val changes: List<CellChange>,
        val oldRowCount: Int,
        val newRowCount: Int
    ) : UndoOp()
    data class RowAdd(val rowIndex: Int) : UndoOp()
    data class RowInsert(val rowIndex: Int) : UndoOp()
    data class RowMove(val rowA: Int, val rowB: Int) : UndoOp()
    data class RowDelete(val rowIndex: Int, val removed: List<Pair<Long, CellSnapshot>>) : UndoOp()
}

object AppStore {
    @Volatile
    private var instance: PlannerStore? = null

    fun get(context: Context): PlannerStore {
        val existing = instance
        if (existing != null) return existing
        return synchronized(this) {
            instance ?: PlannerStore(context.applicationContext).also { instance = it }
        }
    }
}

class PlannerStore(private val context: Context) {

    companion object {
        const val TIME_COL = Int.MIN_VALUE
        const val MIN_COL_OFFSET = -36500
        const val MAX_COL_OFFSET = 36500

        // Fast internal app state (only written on dirty pause/debounce)
        const val STATE_FILENAME = "SheetPlanner_state.json"

        // Single overriding backup file (auto on 12th 12:00 AM + manual anytime)
        const val BACKUP_FILENAME = "SheetPlanner_monthly_backup.json"

        // Legacy read-only fallback filenames for seamless upgrade
        private const val LEGACY_DAILY_BACKUP = "SheetPlanner_daily_backup.json"
        private const val LEGACY_SUNDAY_BACKUP = "SheetPlanner_weekly_sunday_backup.json"

        private const val TRASH_MAX_AGE_MS = 30L * 24L * 60L * 60L * 1000L

        val COLOR_GREEN: Int = Color.parseColor("#D4EDDA")
        val COLOR_RED: Int = Color.parseColor("#F8D7DA")
        val COLOR_YELLOW: Int = Color.parseColor("#FFF3CD")
        val COLOR_WHITE: Int = Color.WHITE
        val COLOR_DEFAULT_INK: Int = Color.parseColor("#111111")

        private val SLASH_HOURS_REGEX = Regex("""(?i)(\d+(?:\.\d+)?)\s*(?:h|hr|hrs)\s*/\s*(\d+(?:\.\d+)?)\s*(?:h|hr|hrs)""")
        private val HOURS_REGEX = Regex("""(?i)(?<![0-9.])(\d+(?:\.\d+)?)\s*(?:h|hr|hrs|hour|hours)(?![a-zA-Z])""")
        private val MINS_REGEX = Regex("""(?i)(?<![0-9.])(\d+)\s*(?:m|min|mins|minute|minutes)(?![a-zA-Z])""")
        private val TIME_ROW_REGEX = Regex("""^\s*(\d{1,2})(?::(\d{2}))?\s*([aApP][mM])?\b""")

        fun packKey(epochDay: Int, row: Int): Long =
            (epochDay.toLong() shl 32) or (row.toLong() and 0xFFFFFFFFL)

        fun unpackEpochDay(packed: Long): Int = (packed ushr 32).toInt()
        fun unpackRow(packed: Long): Int = (packed and 0xFFFFFFFFL).toInt()

        fun formatHoursShort(mins: Int): String {
            if (mins <= 0) return ""
            return if (mins < 60) {
                "${mins}m"
            } else if (mins % 60 == 0) {
                "${mins / 60}h"
            } else {
                val hrs = ((mins / 60f) * 10f).roundToInt() / 10f
                if (hrs % 1f == 0f) "${hrs.toInt()}h" else "${hrs}h"
            }
        }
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
    var freezeFirstRow = false
    var searchQuery = ""

    // Backup tracking metadata
    var lastMonthlyBackupYm: String = ""
    var lastBackupTimeMs: Long = 0L

    // UI cross-Activity sync version + jump target from MenuActivity
    @Volatile var uiVersion: Int = 0
    @Volatile var pendingJumpCol: Int? = null
    @Volatile var pendingJumpRow: Int? = null
    @Volatile var pendingOpenRepeatCell: Pair<Int, Int>? = null
    @Volatile var isDirty: Boolean = false

    var copiedCell: CellSnapshot? = null
    var copiedDay: HashMap<Int, CellSnapshot>? = null
    var copiedDayLabel: String = ""
    val timeTemplate = HashMap<Int, CellSnapshot>()
    val quickChips = ArrayList<String>(listOf("Math", "Eng", "GK", "Reasoning", "Mock", "Rev"))
    val trash = ArrayList<TrashEntry>()

    // Zero-string-allocation packed Long maps!
    val cellText = HashMap<Long, String>()
    val cellBg = HashMap<Long, Int>()
    val cellInk = HashMap<Long, Int>()
    val cellBold = HashMap<Long, Boolean>()

    // Sparse indices for O(active) height & O(1) header stats + cached Time row minutes
    private val rowTextKeys = HashMap<Int, HashSet<Long>>()
    private val colKeys = HashMap<Int, HashSet<Long>>()
    private val colStats = HashMap<Int, IntArray>() // epochDay -> [total, green, totalMins, greenMins]
    private val timeRowMinutes = HashMap<Int, Int>()

    // Pre-indexed Unicode search
    val searchMatches = ArrayList<SearchMatch>()
    val searchMatchKeys = HashSet<Long>()
    var currentMatchIdx = -1

    // Delta-based Undo / Redo
    private val undoStack = ArrayDeque<UndoOp>()
    private val redoStack = ArrayDeque<UndoOp>()
    private val maxUndo = 100

    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    init {
        loadInitialData()
        todayEpochDay = DateMath.todayEpochDay(dayCutoffHour)
        pruneTrash()
    }

    fun markDirty() {
        isDirty = true
    }

    fun bumpUiVersion() {
        uiVersion++
    }

    fun keyFor(colOffset: Int, row: Int): Long {
        val ed = if (colOffset == TIME_COL) TIME_COL else (todayEpochDay + colOffset)
        return packKey(ed, row)
    }

    fun keyToColOffset(packed: Long): Int {
        val ed = unpackEpochDay(packed)
        return if (ed == TIME_COL) TIME_COL else (ed - todayEpochDay)
    }

    fun keyToJsonString(packed: Long): String {
        val ed = unpackEpochDay(packed)
        val r = unpackRow(packed)
        return if (ed == TIME_COL) "t_$r" else "${DateMath.epochDayToKey(ed)}_$r"
    }

    private fun jsonStringToPacked(s: String): Long? {
        if (s.startsWith("t_")) {
            val r = s.substring(2).toIntOrNull() ?: return null
            return if (r >= 0) packKey(TIME_COL, r) else null
        }
        val sep = s.lastIndexOf('_')
        if (sep <= 0) return null
        val r = s.substring(sep + 1).toIntOrNull() ?: return null
        if (r < 0) return null
        val ed = DateMath.parseDateKeyToEpochDay(s.substring(0, sep))
        return if (ed == Int.MIN_VALUE) null else packKey(ed, r)
    }

    fun setDayCutoff(hour: Int) {
        dayCutoffHour = hour.coerceIn(0, 8)
        todayEpochDay = DateMath.todayEpochDay(dayCutoffHour)
        rebuildTimeMinutesCache()
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        markDirty()
        bumpUiVersion()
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

    fun getNonEmptyTextKeysInRow(row: Int): Set<Long> = rowTextKeys[row] ?: emptySet()

    fun getColStats(epochDay: Int): IntArray? = colStats[epochDay]

    fun getTimeMinutes(row: Int): Int? = timeRowMinutes[row]

    fun getCellSnapshot(key: Long): CellSnapshot = CellSnapshot(
        text = cellText[key] ?: "",
        bg = cellBg[key],
        ink = cellInk[key],
        bold = cellBold[key]
    )

    private fun parseDurationMinutes(text: String?): Int {
        if (text.isNullOrBlank()) return 0
        var total = 0f
        val cleaned = SLASH_HOURS_REGEX.replace(text) { m ->
            val denom = m.groupValues[2].toFloatOrNull() ?: 0f
            total += denom * 60f
            " "
        }
        HOURS_REGEX.findAll(cleaned).forEach { m ->
            val hrs = m.groupValues[1].toFloatOrNull() ?: 0f
            total += hrs * 60f
        }
        MINS_REGEX.findAll(cleaned).forEach { m ->
            val mins = m.groupValues[1].toIntOrNull() ?: 0
            total += mins
        }
        return total.roundToInt()
    }

    private fun parseTimeRowMinutes(text: String?): Int? {
        if (text.isNullOrBlank()) return null
        val m = TIME_ROW_REGEX.find(text) ?: return null
        var hour = m.groupValues[1].toIntOrNull() ?: return null
        val minStr = m.groupValues[2]
        val ampm = m.groupValues[3].lowercase(Locale.US)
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
        if (dayCutoffHour > 0 && total < dayCutoffHour * 60) total += 1440
        return total
    }

    private fun updateSingleTimeRowMinutes(row: Int) {
        val parsed = parseTimeRowMinutes(cellText[packKey(TIME_COL, row)])
        if (parsed == null) timeRowMinutes.remove(row) else timeRowMinutes[row] = parsed
    }

    private fun rebuildTimeMinutesCache() {
        timeRowMinutes.clear()
        for (r in 0 until rowCount) updateSingleTimeRowMinutes(r)
    }

    private fun applySnapshotRaw(key: Long, snap: CellSnapshot) {
        if (snap.text.isEmpty()) cellText.remove(key) else cellText[key] = snap.text
        if (snap.bg == null) cellBg.remove(key) else cellBg[key] = snap.bg
        if (snap.ink == null) cellInk.remove(key) else cellInk[key] = snap.ink
        if (snap.bold == null) cellBold.remove(key) else cellBold[key] = snap.bold

        val r = unpackRow(key)
        val ed = unpackEpochDay(key)

        if (r >= 0) {
            val set = rowTextKeys[r]
            if (snap.text.isEmpty()) {
                set?.remove(key)
                if (set != null && set.isEmpty()) rowTextKeys.remove(r)
            } else {
                (set ?: HashSet<Long>().also { rowTextKeys[r] = it }).add(key)
            }
            if (ed == TIME_COL) updateSingleTimeRowMinutes(r)
        }

        if (ed != TIME_COL) {
            val set = colKeys[ed]
            if (snap.text.isEmpty() && snap.bg == null) {
                set?.remove(key)
                if (set != null && set.isEmpty()) colKeys.remove(ed)
            } else {
                (set ?: HashSet<Long>().also { colKeys[ed] = it }).add(key)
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
        var totalMins = 0
        var greenMins = 0
        for (k in keys) {
            val txt = cellText[k]
            val hasText = !txt.isNullOrBlank()
            val bg = cellBg[k]
            val hasStatusBg = (bg == COLOR_GREEN || bg == COLOR_RED || bg == COLOR_YELLOW)
            if (hasText || hasStatusBg) total++
            if (bg == COLOR_GREEN) green++
            if (hasText) {
                val mins = parseDurationMinutes(txt)
                if (mins > 0) {
                    totalMins += mins
                    if (bg == COLOR_GREEN) greenMins += mins
                }
            }
        }
        if (total == 0 && green == 0 && totalMins == 0) colStats.remove(epochDay)
        else colStats[epochDay] = intArrayOf(total, green, totalMins, greenMins)
    }

    private fun rebuildSparseIndices() {
        rowTextKeys.clear()
        colKeys.clear()
        colStats.clear()

        for ((k, v) in cellText) {
            if (v.isEmpty()) continue
            rowTextKeys.getOrPut(unpackRow(k)) { HashSet() }.add(k)
            val ed = unpackEpochDay(k)
            if (ed != TIME_COL) colKeys.getOrPut(ed) { HashSet() }.add(k)
        }
        for (k in cellBg.keys) {
            val ed = unpackEpochDay(k)
            if (ed != TIME_COL) colKeys.getOrPut(ed) { HashSet() }.add(k)
        }
        for (ed in colKeys.keys) recomputeColStat(ed)
        rebuildTimeMinutesCache()
    }

    private fun pushUndoOp(op: UndoOp) {
        if (undoStack.size >= maxUndo) undoStack.removeFirst()
        undoStack.addLast(op)
        redoStack.clear()
    }

    fun canUndo(): Boolean = undoStack.isNotEmpty()
    fun canRedo(): Boolean = redoStack.isNotEmpty()

    fun setTextLive(key: Long, text: String) {
        val snap = getCellSnapshot(key).copy(text = text)
        applySnapshotRaw(key, snap)
        markDirty()
    }

    fun recordTextUndoIfChanged(key: Long, oldSnap: CellSnapshot, newSnap: CellSnapshot) {
        if (oldSnap != newSnap) {
            pushUndoOp(UndoOp.CellChange(key, oldSnap, newSnap))
            markDirty()
        }
    }

    fun setCellSnapshot(key: Long, newSnap: CellSnapshot, pushUndo: Boolean = true) {
        val oldSnap = getCellSnapshot(key)
        if (oldSnap == newSnap) return
        if (pushUndo) pushUndoOp(UndoOp.CellChange(key, oldSnap, newSnap))
        applySnapshotRaw(key, newSnap)
        markDirty()
        bumpUiVersion()
    }

    fun addRow(): Int {
        val newIdx = rowCount
        rowCount++
        pushUndoOp(UndoOp.RowAdd(newIdx))
        markDirty()
        bumpUiVersion()
        return newIdx
    }

    private fun collectAllKeys(): HashSet<Long> = HashSet<Long>().apply {
        addAll(cellText.keys)
        addAll(cellBg.keys)
        addAll(cellInk.keys)
        addAll(cellBold.keys)
    }

    private fun shiftRowsDownFrom(rowIndex: Int, inserted: List<Pair<Long, CellSnapshot>> = emptyList()) {
        val allKeys = collectAllKeys()
        val toShift = ArrayList<Triple<Long, Long, CellSnapshot>>()
        for (k in allKeys) {
            val r = unpackRow(k)
            if (r >= rowIndex) {
                val snap = getCellSnapshot(k)
                if (!snap.isBlank()) {
                    toShift.add(Triple(k, packKey(unpackEpochDay(k), r + 1), snap))
                }
            }
        }
        for ((oldK, _, _) in toShift) applySnapshotRaw(oldK, CellSnapshot())
        for ((_, newK, snap) in toShift) applySnapshotRaw(newK, snap)
        for ((k, snap) in inserted) applySnapshotRaw(k, snap)
        rowCount++
        rebuildSparseIndices()
    }

    private fun removeRowRaw(rowIndex: Int): List<Pair<Long, CellSnapshot>> {
        val allKeys = collectAllKeys()
        val removed = ArrayList<Pair<Long, CellSnapshot>>()
        val toShift = ArrayList<Triple<Long, Long, CellSnapshot>>()
        for (k in allKeys) {
            val r = unpackRow(k)
            val snap = getCellSnapshot(k)
            if (snap.isBlank()) continue
            if (r == rowIndex) removed.add(k to snap)
            else if (r > rowIndex) toShift.add(Triple(k, packKey(unpackEpochDay(k), r - 1), snap))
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
        val epochs = HashSet<Int>()
        for (k in collectAllKeys()) {
            val r = unpackRow(k)
            if (r == rowA || r == rowB) epochs.add(unpackEpochDay(k))
        }
        for (ed in epochs) {
            val kA = packKey(ed, rowA)
            val kB = packKey(ed, rowB)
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
        markDirty()
        bumpUiVersion()
    }

    fun moveRow(rowIndex: Int, delta: Int): Boolean {
        val target = rowIndex + delta
        if (rowIndex !in 0 until rowCount || target !in 0 until rowCount) return false
        swapRowsRaw(rowIndex, target)
        pushUndoOp(UndoOp.RowMove(rowIndex, target))
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        markDirty()
        bumpUiVersion()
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
                val ed = unpackEpochDay(k)
                val prefix = if (ed == TIME_COL) "t" else DateMath.epochDayToKey(ed)
                trashCells[prefix] = snap
                if (ed == TIME_COL && snap.text.isNotEmpty()) timeLabel = snap.text
            }
            val title = if (timeLabel.isNotEmpty()) "Row #${rowIndex + 1} ($timeLabel)"
                        else "Row #${rowIndex + 1} (${removed.size} cells)"
            trash.add(0, TrashEntry(UUID.randomUUID().toString(), "row", title, System.currentTimeMillis(), 0, trashCells))
            pruneTrash()
        }
        pushUndoOp(UndoOp.RowDelete(rowIndex, removed))
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        markDirty()
        bumpUiVersion()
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
                val ed = if (prefix == "t") TIME_COL else DateMath.parseDateKeyToEpochDay(prefix)
                if (prefix != "t" && ed == Int.MIN_VALUE) continue
                val k = packKey(ed, newRow)
                changes.add(UndoOp.CellChange(k, CellSnapshot(), snap))
                applySnapshotRaw(k, snap)
            }
            rowCount++
            pushUndoOp(UndoOp.BatchChange(changes, oldRows, rowCount))
            trash.removeAt(idx)
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
            markDirty()
            bumpUiVersion()
            return "Restored at Row #${newRow + 1}"
        } else if (entry.type == "day") {
            val dayMap = HashMap<Int, CellSnapshot>()
            for ((rStr, snap) in entry.cells) {
                val r = rStr.toIntOrNull() ?: continue
                dayMap[r] = snap
            }
            pasteDay(entry.epochDay - todayEpochDay, dayMap)
            trash.removeAt(idx)
            markDirty()
            bumpUiVersion()
            return "Restored ${DateMath.shortDate(entry.epochDay)}"
        }
        return null
    }

    fun deleteTrashEntry(id: String) {
        trash.removeAll { it.id == id }
        markDirty()
    }

    fun emptyTrash() {
        trash.clear()
        markDirty()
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
            is UndoOp.RowAdd -> removeRowRaw(op.rowIndex)
            is UndoOp.RowInsert -> removeRowRaw(op.rowIndex)
            is UndoOp.RowMove -> swapRowsRaw(op.rowA, op.rowB)
            is UndoOp.RowDelete -> shiftRowsDownFrom(op.rowIndex, op.removed)
        }
        redoStack.addLast(op)
        if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
        markDirty()
        bumpUiVersion()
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
        markDirty()
        bumpUiVersion()
        return true
    }

    fun copyFullDay(colOffset: Int): Int {
        val epochDay = todayEpochDay + colOffset
        val keys = colKeys[epochDay]?.toList() ?: emptyList()
        val copy = HashMap<Int, CellSnapshot>()
        for (k in keys) {
            val r = unpackRow(k)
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
        markDirty()
        bumpUiVersion()
        return true
    }

    fun carryPendingToTomorrow(colOffset: Int, move: Boolean): Int {
        val srcEpoch = todayEpochDay + colOffset
        val dstOffset = colOffset + 1
        val keys = colKeys[srcEpoch]?.toList() ?: return 0

        val pending = ArrayList<Pair<Int, CellSnapshot>>()
        for (k in keys) {
            val r = unpackRow(k)
            val snap = getCellSnapshot(k)
            if (snap.bg == COLOR_RED || snap.bg == COLOR_YELLOW) pending.add(r to snap)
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
                        targetRow = r; dstKey = tryKey; break
                    }
                    r++
                }
            }
            usedDstRows.add(targetRow)
            if (targetRow >= rowCount) rowCount = targetRow + 1

            changes.add(UndoOp.CellChange(dstKey, getCellSnapshot(dstKey), snap))
            applySnapshotRaw(dstKey, snap)
            if (move) {
                val srcKey = keyFor(colOffset, srcRow)
                changes.add(UndoOp.CellChange(srcKey, getCellSnapshot(srcKey), CellSnapshot()))
                applySnapshotRaw(srcKey, CellSnapshot())
            }
        }
        if (changes.isNotEmpty()) {
            pushUndoOp(UndoOp.BatchChange(changes, oldRows, rowCount))
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
            markDirty()
            bumpUiVersion()
        }
        return pending.size
    }

    fun pushRevision(colOffset: Int, row: Int, dayOffsets: IntArray): Int {
        val srcSnap = getCellSnapshot(keyFor(colOffset, row))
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
                    if (getCellSnapshot(tryKey).isBlank()) { targetRow = r; targetKey = tryKey; break }
                    r++
                }
            }
            if (targetRow >= rowCount) rowCount = targetRow + 1
            changes.add(UndoOp.CellChange(targetKey, getCellSnapshot(targetKey), revSnap))
            applySnapshotRaw(targetKey, revSnap)
            placed++
        }
        if (changes.isNotEmpty()) {
            pushUndoOp(UndoOp.BatchChange(changes, oldRows, rowCount))
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
            markDirty()
            bumpUiVersion()
        }
        return placed
    }

    // Repeat Task Generator: mode 0 = Daily, 1 = Mon-Fri, 2 = Weekly
    fun repeatTask(colOffset: Int, row: Int, mode: Int, spanDays: Int): Int {
        val srcSnap = getCellSnapshot(keyFor(colOffset, row))
        if (srcSnap.text.isBlank()) return 0
        val copyBg = when (srcSnap.bg) {
            COLOR_GREEN, COLOR_RED, COLOR_YELLOW -> COLOR_YELLOW
            else -> srcSnap.bg
        }
        val repSnap = srcSnap.copy(bg = copyBg)
        val oldRows = rowCount
        val changes = ArrayList<UndoOp.CellChange>()
        var count = 0

        for (d in 1..spanDays) {
            val targetCol = colOffset + d
            if (targetCol > MAX_COL_OFFSET) break
            val targetEpoch = todayEpochDay + targetCol
            val dow = DateMath.dayOfWeekIndex(targetEpoch) // 0=Sun..6=Sat
            val ok = when (mode) {
                0 -> true
                1 -> dow in 1..5
                2 -> d % 7 == 0
                else -> false
            }
            if (!ok) continue
            val k = keyFor(targetCol, row)
            val old = getCellSnapshot(k)
            if (old.isBlank()) {
                changes.add(UndoOp.CellChange(k, old, repSnap))
                applySnapshotRaw(k, repSnap)
                count++
            }
        }
        if (changes.isNotEmpty()) {
            pushUndoOp(UndoOp.BatchChange(changes, oldRows, rowCount))
            if (searchQuery.isNotEmpty()) rebuildSearchIndex(resetIndex = false)
            markDirty()
            bumpUiVersion()
        }
        return count
    }

    fun clearFullDay(colOffset: Int): Boolean {
        val epochDay = todayEpochDay + colOffset
        val keys = colKeys[epochDay]?.toList() ?: return false
        val changes = ArrayList<UndoOp.CellChange>()
        val trashCells = HashMap<String, CellSnapshot>()

        for (k in keys) {
            val oldSnap = getCellSnapshot(k)
            if (!oldSnap.isBlank()) {
                trashCells[unpackRow(k).toString()] = oldSnap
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
        markDirty()
        bumpUiVersion()
        return true
    }

    fun saveTimeColumnAsTemplate(): Int {
        timeTemplate.clear()
        for (r in 0 until rowCount) {
            val snap = getCellSnapshot(packKey(TIME_COL, r))
            if (!snap.isBlank()) timeTemplate[r] = snap
        }
        markDirty()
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
            val k = packKey(TIME_COL, r)
            val oldSnap = getCellSnapshot(k)
            if (oldSnap != snap) {
                changes.add(UndoOp.CellChange(k, oldSnap, snap))
                applySnapshotRaw(k, snap)
            }
        }
        if (changes.isEmpty()) return false
        rowCount = newRows
        pushUndoOp(UndoOp.BatchChange(changes, oldRows, newRows))
        markDirty()
        bumpUiVersion()
        return true
    }

    fun getPendingFocusItems(daysBack: Int): List<PendingItem> {
        val list = ArrayList<PendingItem>()
        for (d in 0 until daysBack) {
            val ed = todayEpochDay - d
            val keys = colKeys[ed] ?: continue
            val rowSorted = keys.sortedBy { unpackRow(it) }
            for (k in rowSorted) {
                val bg = cellBg[k]
                if (bg == COLOR_RED || bg == COLOR_YELLOW) {
                    val r = unpackRow(k)
                    val timeTxt = cellText[packKey(TIME_COL, r)] ?: ""
                    val taskTxt = cellText[k] ?: "(no text)"
                    list.add(PendingItem(-d, ed, r, k, taskTxt, bg, timeTxt))
                }
            }
        }
        return list
    }

    fun buildDaySpeechText(colOffset: Int): String {
        val ed = todayEpochDay + colOffset
        val sb = StringBuilder()
        sb.append("Plan for ").append(DateMath.shortDate(ed)).append(". ")
        var count = 0
        for (r in 0 until rowCount) {
            val k = packKey(ed, r)
            val txt = cellText[k]?.trim().orEmpty()
            if (txt.isEmpty()) continue
            count++
            val t = cellText[packKey(TIME_COL, r)]?.trim().orEmpty()
            val status = when (cellBg[k]) {
                COLOR_GREEN -> "completed"
                COLOR_RED -> "not done"
                COLOR_YELLOW -> "pending"
                else -> ""
            }
            if (t.isNotEmpty()) sb.append(t).append(": ")
            sb.append(txt)
            if (status.isNotEmpty()) sb.append(", ").append(status)
            sb.append(". ")
        }
        if (count == 0) return "No tasks added for ${DateMath.shortDate(ed)}."
        return sb.toString()
    }

    fun computeProgressReport(): ProgressReport {
        fun statsForDays(daysBack: Int): RangeStats {
            var g = 0; var r = 0; var y = 0; var o = 0; var tm = 0; var gm = 0
            for (d in 0 until daysBack) {
                val ed = todayEpochDay - d
                val keys = colKeys[ed] ?: continue
                for (k in keys) {
                    val bg = cellBg[k]
                    val txt = cellText[k]
                    val hasText = !txt.isNullOrBlank()
                    when (bg) {
                        COLOR_GREEN -> g++
                        COLOR_RED -> r++
                        COLOR_YELLOW -> y++
                        else -> if (hasText) o++
                    }
                    if (hasText) {
                        val m = parseDurationMinutes(txt)
                        if (m > 0) {
                            tm += m
                            if (bg == COLOR_GREEN) gm += m
                        }
                    }
                }
            }
            return RangeStats(g, r, y, o, tm, gm)
        }

        val todayStats = statsForDays(1)
        val weekStats = statsForDays(7)
        val monthStats = statsForDays(30)

        var greenStreak = 0
        var startDay = todayEpochDay
        val todayStat = colStats[todayEpochDay]
        if (todayStat == null || todayStat[1] == 0) startDay = todayEpochDay - 1
        for (d in 0..365) {
            val st = colStats[startDay - d]
            if (st != null && st[1] > 0) greenStreak++ else break
        }

        var perfectStreak = 0
        var pStart = todayEpochDay
        val pToday = colStats[todayEpochDay]
        if (pToday == null || pToday[0] == 0 || pToday[1] < pToday[0]) pStart = todayEpochDay - 1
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
                val col = keyToColOffset(k)
                val row = unpackRow(k)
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
        val freezeFirstRow: Boolean,
        val bold: Boolean,
        val ink: Int,
        val box: Int,
        val lastMonthlyBackupYm: String,
        val lastBackupTimeMs: Long,
        val chipsCopy: ArrayList<String>,
        val textCopy: HashMap<Long, String>,
        val bgCopy: HashMap<Long, Int>,
        val inkCopy: HashMap<Long, Int>,
        val boldCopy: HashMap<Long, Boolean>,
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
            freezeFirstRow = freezeFirstRow,
            bold = activeBold,
            ink = activeInk,
            box = activeBoxColor,
            lastMonthlyBackupYm = lastMonthlyBackupYm,
            lastBackupTimeMs = lastBackupTimeMs,
            chipsCopy = ArrayList(quickChips),
            textCopy = HashMap(cellText),
            bgCopy = HashMap(cellBg),
            inkCopy = HashMap(cellInk),
            boldCopy = HashMap(cellBold),
            templateCopy = HashMap(timeTemplate),
            trashCopy = ArrayList(trash)
        )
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

    private fun bundleToJson(b: SaveBundle): String {
        val root = JSONObject().apply {
            put("rows", b.rows)
            put("font", b.font)
            put("zoom", b.zoom)
            put("colWidthScale", b.colWidthScale)
            put("dayCutoffHour", b.dayCutoffHour)
            put("readOnlyLock", b.readOnlyLock)
            put("freezeFirstRow", b.freezeFirstRow)
            put("bold", b.bold)
            put("ink", b.ink)
            put("box", b.box)
            put("lastMonthlyBackupYm", b.lastMonthlyBackupYm)
            put("lastBackupTimeMs", b.lastBackupTimeMs)
            put("quickChips", JSONArray(b.chipsCopy))
            put("text", JSONObject().apply { b.textCopy.forEach { (k, v) -> if (v.isNotEmpty()) put(keyToJsonString(k), v) } })
            put("bg", JSONObject().apply { b.bgCopy.forEach { (k, v) -> put(keyToJsonString(k), v) } })
            put("inkMap", JSONObject().apply { b.inkCopy.forEach { (k, v) -> put(keyToJsonString(k), v) } })
            put("boldMap", JSONObject().apply { b.boldCopy.forEach { (k, v) -> if (v) put(keyToJsonString(k), true) } })
            put("timeTemplate", JSONObject().apply { b.templateCopy.forEach { (r, snap) -> put(r.toString(), snapToJson(snap)) } })
            put("trash", JSONArray().apply {
                b.trashCopy.forEach { tr ->
                    put(JSONObject().apply {
                        put("id", tr.id)
                        put("type", tr.type)
                        put("label", tr.label)
                        put("deletedAt", tr.deletedAt)
                        put("epochDay", tr.epochDay)
                        put("cells", JSONObject().apply { tr.cells.forEach { (k, snap) -> put(k, snapToJson(snap)) } })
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

    // Lightweight fast internal state save ONLY (no Downloads I/O during typing)
    fun saveStateAsync(force: Boolean = false, onDone: ((String) -> Unit)? = null) {
        if (!force && !isDirty) return
        isDirty = false
        val bundle = makeSaveBundle()
        try {
            ioExecutor.execute {
                val json = bundleToJson(bundle)
                val ok = atomicWrite(File(context.filesDir, STATE_FILENAME), json)
                if (onDone != null) {
                    val msg = if (ok) "Saved" else "Save err"
                    mainHandler.post { onDone(msg) }
                }
            }
        } catch (_: Throwable) {
            onDone?.invoke("Save err")
        }
    }

    // Manual OR Monthly (12th 12:00 AM) SINGLE-FILE OVERRIDING BACKUP
    fun runBackupOverrideAsync(markMonthlyYm: String?, onDone: (Boolean, String) -> Unit) {
        val nowMs = System.currentTimeMillis()
        lastBackupTimeMs = nowMs
        if (!markMonthlyYm.isNullOrEmpty()) lastMonthlyBackupYm = markMonthlyYm
        isDirty = false
        val bundle = makeSaveBundle()

        try {
            ioExecutor.execute {
                val json = bundleToJson(bundle)
                // Keep internal state fresh too
                atomicWrite(File(context.filesDir, STATE_FILENAME), json)
                // Overwrite single backup file (internal + Downloads copy)
                val okInternal = atomicWrite(File(context.filesDir, BACKUP_FILENAME), json)
                var dlNote = ""
                try {
                    val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
                    if (dl != null && (dl.exists() || dl.mkdirs())) {
                        val f = File(dl, BACKUP_FILENAME)
                        f.writeText(json, Charsets.UTF_8) // direct override
                        dlNote = " + Downloads"
                    }
                } catch (_: Throwable) {}
                val stamp = SimpleDateFormat("dd MMM, hh:mm a", Locale.US).format(Date(nowMs))
                val msg = if (okInternal) "Backup override done ($stamp$dlNote)" else "Backup failed"
                mainHandler.post { onDone(okInternal, msg) }
            }
        } catch (_: Throwable) {
            onDone(false, "Backup error")
        }
    }

    fun isMonthlyBackupDueNow(): Boolean {
        val cal = Calendar.getInstance()
        if (cal.get(Calendar.DAY_OF_MONTH) < 12) return false
        val ym = DateMath.currentYearMonth()
        if (lastMonthlyBackupYm == ym) return false
        return cellText.isNotEmpty() || cellBg.isNotEmpty()
    }

    fun runMonthlyBackupIfDueSync(): Boolean {
        val ym = DateMath.currentYearMonth()
        if (lastMonthlyBackupYm == ym) return false
        if (cellText.isEmpty() && cellBg.isEmpty()) return false
        val nowMs = System.currentTimeMillis()
        lastBackupTimeMs = nowMs
        lastMonthlyBackupYm = ym
        val json = bundleToJson(makeSaveBundle())
        atomicWrite(File(context.filesDir, STATE_FILENAME), json)
        val ok = atomicWrite(File(context.filesDir, BACKUP_FILENAME), json)
        try {
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (dl != null && (dl.exists() || dl.mkdirs())) {
                File(dl, BACKUP_FILENAME).writeText(json, Charsets.UTF_8)
            }
        } catch (_: Throwable) {}
        return ok
    }

    fun backupStatusLabel(): String {
        return if (lastBackupTimeMs <= 0L) "No backup yet"
        else SimpleDateFormat("dd MMM yy, hh:mm a", Locale.US).format(Date(lastBackupTimeMs))
    }

    fun quickRestore(): Boolean {
        val candidates = ArrayList<File>()
        try {
            val dl = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (dl != null) candidates.add(File(dl, BACKUP_FILENAME))
        } catch (_: Throwable) {}
        candidates.add(File(context.filesDir, BACKUP_FILENAME))
        candidates.add(File(context.filesDir, "$BACKUP_FILENAME.bak"))
        candidates.add(File(context.filesDir, "$STATE_FILENAME.bak"))
        candidates.add(File(context.filesDir, LEGACY_DAILY_BACKUP))
        candidates.add(File(context.filesDir, LEGACY_SUNDAY_BACKUP))
        for (f in candidates) {
            if (f.exists() && f.length() > 2L) {
                try {
                    if (importFromJson(f.readText(Charsets.UTF_8))) {
                        markDirty()
                        bumpUiVersion()
                        return true
                    }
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
            val newFreeze = root.optBoolean("freezeFirstRow", false)
            val newBold = root.optBoolean("bold", false)
            val newInk = root.optInt("ink", COLOR_DEFAULT_INK)
            val newBox = root.optInt("box", COLOR_GREEN)
            val newYm = root.optString("lastMonthlyBackupYm", "")
            val newBTime = root.optLong("lastBackupTimeMs", 0L)

            val newChips = ArrayList<String>()
            root.optJSONArray("quickChips")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val s = arr.optString(i).trim()
                    if (s.isNotEmpty()) newChips.add(s)
                }
            }
            if (newChips.isEmpty()) newChips.addAll(listOf("Math", "Eng", "GK", "Reasoning", "Mock", "Rev"))

            val newText = HashMap<Long, String>()
            val newBg = HashMap<Long, Int>()
            val newInkMap = HashMap<Long, Int>()
            val newBoldMap = HashMap<Long, Boolean>()
            val newTemplate = HashMap<Int, CellSnapshot>()
            val newTrash = ArrayList<TrashEntry>()

            root.optJSONObject("text")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val kStr = it.next()
                    val pk = jsonStringToPacked(kStr) ?: continue
                    val v = o.optString(kStr)
                    if (v.isNotEmpty()) newText[pk] = v
                }
            }
            root.optJSONObject("bg")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val kStr = it.next()
                    val pk = jsonStringToPacked(kStr) ?: continue
                    newBg[pk] = o.optInt(kStr)
                }
            }
            root.optJSONObject("inkMap")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val kStr = it.next()
                    val pk = jsonStringToPacked(kStr) ?: continue
                    newInkMap[pk] = o.optInt(kStr)
                }
            }
            root.optJSONObject("boldMap")?.let { o ->
                val it = o.keys()
                while (it.hasNext()) {
                    val kStr = it.next()
                    val pk = jsonStringToPacked(kStr) ?: continue
                    if (o.optBoolean(kStr, false)) newBoldMap[pk] = true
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
            freezeFirstRow = newFreeze
            activeBold = newBold
            activeInk = newInk
            activeBoxColor = newBox
            lastMonthlyBackupYm = newYm
            lastBackupTimeMs = newBTime
            quickChips.clear(); quickChips.addAll(newChips)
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
            markDirty()
            bumpUiVersion()
            true
        } catch (_: Throwable) {
            false
        }
    }

    private fun loadInitialData() {
        val candidates = listOf(
            File(context.filesDir, STATE_FILENAME),
            File(context.filesDir, "$STATE_FILENAME.bak"),
            File(context.filesDir, BACKUP_FILENAME),
            File(context.filesDir, LEGACY_DAILY_BACKUP),
            File(context.filesDir, LEGACY_SUNDAY_BACKUP),
            try {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), BACKUP_FILENAME)
            } catch (_: Throwable) { null },
            try {
                File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), LEGACY_DAILY_BACKUP)
            } catch (_: Throwable) { null }
        )
        for (f in candidates) {
            if (f != null && f.exists() && f.length() > 2L) {
                try {
                    if (importFromJson(f.readText(Charsets.UTF_8))) {
                        isDirty = false
                        return
                    }
                } catch (_: Throwable) {}
            }
        }
    }
}
