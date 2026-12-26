package com.abhishek.sheetplanner

import java.util.Calendar

data class HeaderLabel(
    val dayOfWeek: String,
    val line2: String,
    val line2Short: String,
    val day: Int,
    val month: Int,
    val year: Int
)

object DateMath {
    private val DOW_NAMES = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
    private val MON_NAMES = arrayOf(
        "Jan", "Feb", "Mar", "Apr", "May", "Jun",
        "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"
    )

    fun todayEpochDay(cutoffHour: Int = 0): Int {
        val cal = Calendar.getInstance()
        if (cutoffHour > 0) cal.add(Calendar.HOUR_OF_DAY, -cutoffHour)
        return daysFromCivil(
            cal.get(Calendar.YEAR),
            cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.DAY_OF_MONTH)
        )
    }

    fun daysFromCivil(year: Int, month: Int, day: Int): Int {
        val y = if (month <= 2) year - 1 else year
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097 + doe - 719468
    }

    fun civilFromDays(z: Int): IntArray {
        val zz = z + 719468
        val era = (if (zz >= 0) zz else zz - 146096) / 146097
        val doe = zz - era * 146097
        val yoe = (doe - doe / 1460 + doe / 36524 - doe / 146096) / 365
        val y = yoe + era * 400
        val doy = doe - (365 * yoe + yoe / 4 - yoe / 100)
        val mp = (5 * doy + 2) / 153
        val d = doy - (153 * mp + 2) / 5 + 1
        val m = if (mp < 10) mp + 3 else mp - 9
        val yr = if (m <= 2) y + 1 else y
        return intArrayOf(yr, m, d)
    }

    fun dayOfWeekIndex(epochDay: Int): Int = ((epochDay + 4) % 7 + 7) % 7

    fun epochDayToKey(epochDay: Int): String {
        val c = civilFromDays(epochDay)
        val y = c[0]; val m = c[1]; val d = c[2]
        val chars = CharArray(10)
        chars[0] = ('0' + (y / 1000) % 10)
        chars[1] = ('0' + (y / 100) % 10)
        chars[2] = ('0' + (y / 10) % 10)
        chars[3] = ('0' + y % 10)
        chars[4] = '-'
        chars[5] = ('0' + (m / 10) % 10)
        chars[6] = ('0' + m % 10)
        chars[7] = '-'
        chars[8] = ('0' + (d / 10) % 10)
        chars[9] = ('0' + d % 10)
        return String(chars)
    }

    fun parseDateKeyToEpochDay(s: String): Int {
        if (s.length != 10 || s[4] != '-' || s[7] != '-') return Int.MIN_VALUE
        val y = parseDigits(s, 0, 4)
        val m = parseDigits(s, 5, 2)
        val d = parseDigits(s, 8, 2)
        if (y !in 1900..2200 || m !in 1..12 || d !in 1..31) return Int.MIN_VALUE
        return daysFromCivil(y, m, d)
    }

    private fun parseDigits(s: String, start: Int, count: Int): Int {
        var acc = 0
        for (i in start until start + count) {
            val ch = s[i]
            if (ch !in '0'..'9') return -1
            acc = acc * 10 + (ch - '0')
        }
        return acc
    }

    fun buildHeaderLabel(epochDay: Int): HeaderLabel {
        val c = civilFromDays(epochDay)
        val y = c[0]; val m = c[1]; val d = c[2]
        val dow = DOW_NAMES[dayOfWeekIndex(epochDay)]
        val mon = MON_NAMES[m - 1]
        val yrShort = y % 100
        val line2 = if (d == 1) "$d $mon '$yrShort" else "$d $mon"
        val line2Short = if (d == 1) "$d/$m '$yrShort" else "$d/$m"
        return HeaderLabel(dow, line2, line2Short, d, m, y)
    }

    fun shortDate(epochDay: Int): String {
        val c = civilFromDays(epochDay)
        return "${c[2]} ${MON_NAMES[c[1] - 1]} ${c[0]}"
    }

    fun currentYearMonth(): String {
        val cal = Calendar.getInstance()
        val y = cal.get(Calendar.YEAR)
        val m = cal.get(Calendar.MONTH) + 1
        return if (m < 10) "$y-0$m" else "$y-$m"
    }
}
