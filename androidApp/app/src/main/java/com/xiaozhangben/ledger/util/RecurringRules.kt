package com.xiaozhangben.ledger.util

import com.xiaozhangben.ledger.data.RecurringRule
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone

/** 自动记账规则引用的本地数据快照；用于纯逻辑校验与计算。 */
data class RecurringRefs(
    val categoryKinds: Map<String, String>,
    val accountIds: Set<String>,
    val bookIds: Set<String>
)

/**
 * 每月自动记账的纯逻辑（不依赖 Android / 数据库），所有日期都用 yyyy-MM / yyyy-MM-dd 字符串。
 *
 * 语义要点：
 * - startMonth 创建后不变；activeFromMonth 是当前启用周期/配置允许生效的最早月份；
 * - lastGeneratedMonth 只表示最近一个已成功生成的月份，不用来伪造“跳过”；
 * - 每次执行每条规则最多处理 24 个到期月份，按升序推进，绝不生成未来日期。
 */
object RecurringRules {

    const val MAX_MONTHS_PER_RUN = 24

    data class Plan(
        val rule: RecurringRule,
        /** 按月份升序、最多 24 个，已经按“到期日 <= 今天”过滤。 */
        val due: List<Pair<String, String>>,
        /** 非空表示规则需要修正：引用缺失/类型不符/字段非法；此规则本轮跳过。 */
        val issue: String? = null,
        /** 本轮处理到 24 个月上限后，是否还有更早的到期月份留待下次启动。 */
        val hasMore: Boolean = false
    )

    fun parseMonth(key: String): Pair<Int, Int>? {
        if (!Regex("^\\d{4}-\\d{2}$").matches(key)) return null
        val y = key.substring(0, 4).toIntOrNull() ?: return null
        val m = key.substring(5, 7).toIntOrNull() ?: return null
        if (y !in 1900..2999 || m !in 1..12) return null
        return y to m
    }

    fun monthKey(y: Int, m: Int): String = "%04d-%02d".format(y, m)

    fun nextMonth(key: String): String {
        val (y, m) = parseMonth(key) ?: return key
        return if (m == 12) monthKey(y + 1, 1) else monthKey(y, m + 1)
    }

    fun compareMonth(a: String, b: String): Int = a.compareTo(b)

    /** 纯 Gregorian 校验；调用方传入本地 yyyy-MM-dd。 */
    fun isRealDate(date: String): Boolean {
        val m = Regex("^(\\d{4})-(\\d{2})-(\\d{2})$").matchEntire(date) ?: return false
        val y = m.groupValues[1].toInt()
        val mm = m.groupValues[2].toInt()
        val d = m.groupValues[3].toInt()
        if (mm !in 1..12 || d < 1) return false
        return d <= daysInMonth(y, mm)
    }

    fun daysInMonth(y: Int, m: Int): Int = when (m) {
        1, 3, 5, 7, 8, 10, 12 -> 31
        4, 6, 9, 11 -> 30
        2 -> if ((y % 4 == 0 && y % 100 != 0) || y % 400 == 0) 29 else 28
        else -> 0
    }

    /** day 超过当月天数时夹取到月末。 */
    fun dueDateForMonth(month: String, day: Int): String {
        val (y, m) = parseMonth(month) ?: return ""
        val dd = minOf(day, daysInMonth(y, m)).coerceAtLeast(1)
        return "%04d-%02d-%02d".format(y, m, dd)
    }

    /** 创建/重新启用时的首个生效月：本月到期日未过（含当天）取本月，否则下个月。 */
    fun firstEffectiveMonth(day: Int, today: String): String {
        val current = today.substring(0, 7)
        val due = dueDateForMonth(current, day)
        return if (due >= today) current else nextMonth(current)
    }

    fun newRule(
        id: String,
        kind: String,
        amount: Long,
        categoryId: String,
        accountId: String,
        ledgerId: String,
        note: String,
        day: Int,
        today: String
    ): RecurringRule {
        val current = today.substring(0, 7)
        return RecurringRule(
            id = id, kind = kind, amount = amount, categoryId = categoryId,
            accountId = accountId, ledgerId = ledgerId, note = note.trim(),
            day = day, enabled = true, startMonth = current,
            activeFromMonth = firstEffectiveMonth(day, today),
            lastGeneratedMonth = ""
        )
    }

    /**
     * 编辑规则。金额/分类/账户/备注等只影响未来月份，已生成流水不动。
     * 修改日期时：当月已生成则无需动作；未生成且新日期未过（含当天）仍可本月生成；
     * 新日期已过则把 activeFromMonth 推到下个月（只前推不回退），确保下次启动不会补出本月。
     */
    fun applyEdit(
        existing: RecurringRule,
        kind: String,
        amount: Long,
        categoryId: String,
        accountId: String,
        ledgerId: String,
        note: String,
        day: Int,
        today: String
    ): RecurringRule {
        var updated = existing.copy(
            kind = kind, amount = amount, categoryId = categoryId,
            accountId = accountId, ledgerId = ledgerId, note = note.trim(), day = day
        )
        if (!existing.enabled || day == existing.day) return updated
        val current = today.substring(0, 7)
        val generatedThisMonth = existing.lastGeneratedMonth.isNotEmpty() &&
            existing.lastGeneratedMonth >= current
        if (generatedThisMonth) return updated
        val due = dueDateForMonth(current, day)
        if (due >= today && existing.startMonth <= current) {
            // 本月还没过：允许本月按新日期生成一次（若之前 activeFrom 被推到更晚则拉回本月）。
            if (updated.activeFromMonth >= nextMonth(current)) {
                updated = updated.copy(activeFromMonth = current)
            }
        } else {
            val next = nextMonth(current)
            if (updated.activeFromMonth < next) updated = updated.copy(activeFromMonth = next)
        }
        return updated
    }

    /** 停用保持进度；重新启用把 activeFromMonth 设为当前启用周期首个可生效月，不补停用期间。 */
    fun withEnabled(rule: RecurringRule, enabled: Boolean, today: String): RecurringRule {
        if (rule.enabled == enabled) return rule
        return if (!enabled) rule.copy(enabled = false)
        else rule.copy(enabled = true, activeFromMonth = firstEffectiveMonth(rule.day, today))
    }

    fun validateFields(rule: RecurringRule): String? {
        if (rule.id.isBlank()) return "规则 ID 缺失"
        if (rule.kind != "expense" && rule.kind != "income") return "收支类型无效"
        if (rule.amount <= 0L) return "金额必须大于 0"
        if (rule.day !in 1..31) return "每月日期必须是 1-31"
        if (parseMonth(rule.startMonth) == null) return "startMonth 无效"
        if (parseMonth(rule.activeFromMonth) == null) return "activeFromMonth 无效"
        if (rule.lastGeneratedMonth.isNotEmpty() && parseMonth(rule.lastGeneratedMonth) == null) {
            return "lastGeneratedMonth 无效"
        }
        return null
    }

    /** 引用的分类/账户/账本缺失或分类类型与 kind 不符时返回“需修正”原因。 */
    fun referenceIssue(rule: RecurringRule, refs: RecurringRefs): String? {
        val categoryKind = refs.categoryKinds[rule.categoryId]
        if (categoryKind == null) return "分类已删除，需修正"
        if (categoryKind != rule.kind) return "分类收支类型与规则不符，需修正"
        if (rule.accountId !in refs.accountIds) return "账户已删除，需修正"
        if (rule.ledgerId !in refs.bookIds) return "账本已删除，需修正"
        return null
    }

    /** 生效起点 = max(startMonth, activeFromMonth, lastGeneratedMonth 的下一个月)。 */
    fun effectiveStartMonth(rule: RecurringRule): String? {
        val start = parseMonth(rule.startMonth) ?: return null
        val active = parseMonth(rule.activeFromMonth) ?: return null
        var result = if (start.first * 12 + start.second >= active.first * 12 + active.second) {
            rule.startMonth
        } else {
            rule.activeFromMonth
        }
        if (rule.lastGeneratedMonth.isNotEmpty()) {
            if (parseMonth(rule.lastGeneratedMonth) == null) return null
            val afterLast = nextMonth(rule.lastGeneratedMonth)
            if (afterLast > result) result = afterLast
        }
        return result
    }

    fun plan(rule: RecurringRule, today: String, refs: RecurringRefs): Plan {
        validateFields(rule)?.let { return Plan(rule, emptyList(), it) }
        if (!rule.enabled) return Plan(rule, emptyList())
        referenceIssue(rule, refs)?.let { return Plan(rule, emptyList(), it) }
        val currentMonth = today.substring(0, 7)
        var month = effectiveStartMonth(rule) ?: return Plan(rule, emptyList(), "生效月无效")
        val due = mutableListOf<Pair<String, String>>()
        var hasMore = false
        while (month <= currentMonth) {
            val dueDate = dueDateForMonth(month, rule.day)
            if (dueDate <= today) {
                if (due.size >= MAX_MONTHS_PER_RUN) {
                    hasMore = true
                    break
                }
                due += month to dueDate
            }
            month = nextMonth(month)
        }
        return Plan(rule, due, hasMore = hasMore)
    }

    /** 规则页展示的“下一个到期日”；停用/需修正时返回 null，由界面显示原因。 */
    fun nextDueDate(rule: RecurringRule, today: String, refs: RecurringRefs): String? {
        if (validateFields(rule) != null || !rule.enabled || referenceIssue(rule, refs) != null) return null
        val currentMonth = today.substring(0, 7)
        var month = effectiveStartMonth(rule) ?: return null
        if (month < currentMonth) month = currentMonth
        repeat(500) {
            val dueDate = dueDateForMonth(month, rule.day)
            if (dueDate >= today) return dueDate
            month = nextMonth(month)
        }
        return null
    }

    fun todayFromMillis(millis: Long, timeZone: TimeZone = TimeZone.getDefault()): String {
        val c = GregorianCalendar(timeZone).apply { timeInMillis = millis }
        return "%04d-%02d-%02d".format(
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH)
        )
    }
}
