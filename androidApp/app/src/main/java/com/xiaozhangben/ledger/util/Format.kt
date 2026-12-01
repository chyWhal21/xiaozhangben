package com.xiaozhangben.ledger.util

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID

/* 与网页版一致的日期 / 金额 / 时间工具 */

fun uuid(): String = UUID.randomUUID().toString()

private val utcSdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
    timeZone = TimeZone.getTimeZone("UTC")
}

@Synchronized
fun nowIso(): String = utcSdf.format(Date())

private fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"

fun todayStr(): String {
    val c = Calendar.getInstance()
    return "${c.get(Calendar.YEAR)}-${pad2(c.get(Calendar.MONTH) + 1)}-${pad2(c.get(Calendar.DAY_OF_MONTH))}"
}

fun daysAgoStr(n: Int): String {
    val c = Calendar.getInstance()
    c.add(Calendar.DAY_OF_MONTH, -n)
    return "${c.get(Calendar.YEAR)}-${pad2(c.get(Calendar.MONTH) + 1)}-${pad2(c.get(Calendar.DAY_OF_MONTH))}"
}

fun thisMonthKey(): String = todayStr().substring(0, 7)

fun lastDayOfMonth(y: Int, m: Int): Int {
    val c = Calendar.getInstance()
    c.set(y, m - 1, 1)
    return c.getActualMaximum(Calendar.DAY_OF_MONTH)
}

fun fmtCents(c: Long): String {
    val neg = c < 0
    val abs = if (neg) -c else c
    val yuan = abs / 100
    val fen = abs % 100
    val grouped = String.format(Locale.CHINA, "%,d", yuan)
    return (if (neg) "-" else "") + grouped + "." + pad2(fen.toInt())
}

fun fmtYuan(c: Long): String = "¥" + fmtCents(c)

/** 不带千分位、两位小数，用于回填输入框。 */
fun plainYuan(cents: Long): String {
    // 先除以 100 再取绝对值，避免 Long.MIN_VALUE 直接取负时溢出。
    val yuan = cents / 100
    val fen = cents % 100
    return if (cents < 0) {
        "-${-yuan}.${pad2((-fen).toInt())}"
    } else {
        "$yuan.${pad2(fen.toInt())}"
    }
}

/** 字符串解析为分。非法或超出 Long 范围的输入返回 null，不使用 Double。 */
fun parseYuanToCents(input: String): Long? {
    var s = input.trim()
    if (s.isEmpty()) return null

    // 货币符号只允许在数字之前：支持 ¥+1 与 +¥1，但拒绝 1¥2、重复符号。
    var hasCurrency = false
    if (s.startsWith("¥") || s.startsWith("￥")) {
        hasCurrency = true
        s = s.substring(1)
    }
    val neg = s.startsWith("-")
    if (neg || s.startsWith("+")) s = s.substring(1)
    if (!hasCurrency && (s.startsWith("¥") || s.startsWith("￥"))) {
        s = s.substring(1)
    }
    if (s.isEmpty() || s.contains('¥') || s.contains('￥')) return null

    val parts = s.split(".")
    if (parts.size > 2) return null
    val rawInt = parts[0]
    val decPart = if (parts.size == 2) parts[1] else "0"
    if (rawInt.isEmpty() && decPart.isEmpty()) return null
    if (!decPart.all { it.isDigit() } || decPart.length > 2) return null

    // 整数部分要么完全不带分隔符，要么每组严格为 3 位：拒绝 1,2 / 12,34 / 1,234,56。
    val grouped = Regex("""\d{1,3}(?:[,，]\d{3})+""")
    val intPart = when {
        rawInt.isEmpty() -> "0"
        rawInt.all { it.isDigit() } -> rawInt
        grouped.matches(rawInt) -> rawInt.replace(",", "").replace("，", "")
        else -> return null
    }

    // 直接拼出带符号的“分”字符串，由 toLongOrNull 检查溢出（含 Long.MIN_VALUE）。
    val centsDigits = intPart + decPart.padEnd(2, '0')
    return ((if (neg) "-" else "") + centsDigits).toLongOrNull()
}

fun fmtDateCN(ymd: String): String {
    val p = ymd.split("-")
    return if (p.size == 3) "${p[1].toInt()}月${p[2].toInt()}日" else ymd
}

fun weekdayCN(ymd: String): String {
    val p = ymd.split("-")
    if (p.size != 3) return ""
    val c = Calendar.getInstance()
    c.set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt())
    return "周" + "日一二三四五六"[c.get(Calendar.DAY_OF_WEEK) - 1]
}

private val localSdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())

@Synchronized
fun fmtDateTime(iso: String): String {
    return try {
        val d = utcSdf.parse(iso) ?: return iso
        localSdf.format(d)
    } catch (e: Exception) {
        iso
    }
}

fun backupFileName(): String {
    val c = Calendar.getInstance()
    val stamp = "${c.get(Calendar.YEAR)}" +
        "${pad2(c.get(Calendar.MONTH) + 1)}${pad2(c.get(Calendar.DAY_OF_MONTH))}_" +
        "${pad2(c.get(Calendar.HOUR_OF_DAY))}${pad2(c.get(Calendar.MINUTE))}"
    return "xiaozhangben_backup_$stamp.json"
}
