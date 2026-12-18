package com.xiaozhangben.ledger.util

import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * AI 导入（截图识别 / AI 列映射）的“适中偏严”查重，v6.0.2 起彻底取消跨 30 天任意金额组合。
 *
 * 基础条件：同一账本（调用方只传目标账本流水）、同一账户、同一收支类型，金额按整数分精确比较。
 * 等级 1：同日同额单笔 → 疑似重复（不看备注/商户）。
 * 等级 2：相邻 1 天同额单笔 → 必须另有商户/备注/时间相似等辅助依据。
 * 等级 3：2–4 笔组合（日期跨度 ≤ 1 天）与本地 1–4 笔合计相同 → 必须有辅助依据，不能只靠金额凑数。
 * 候选内部：仅当不同分段出现日期/时间/金额/商户均一致的重叠记录时才标疑似；同日同额两笔正常消费不标。
 * 所有命中只提示，不自动删除/合并/阻止导入，用户可手动勾选。
 */
data class ImportExistingTransaction(
    val date: String,
    val amount: Long,
    val kind: String,
    val accountId: String,
    val note: String = "",
    val time: String = ""
)

object AiImportDuplicateScanner {

    private const val MAX_GROUP_SIZE = 4
    private const val MAX_CANDIDATES_FOR_COMBO = 30
    private const val MAX_LOCAL_SUBSETS_PER_SUM = 12
    private const val MAX_LOCAL_POOL_FOR_COMBO = 24

    private data class LocalEntry(val tx: ImportExistingTransaction, val day: Int)
    private data class CandidateEntry(val c: ImportCandidate, val day: Int)

    fun scan(
        candidates: List<ImportCandidate>,
        existing: List<ImportExistingTransaction>
    ): Map<Int, String> {
        val matches = linkedMapOf<Int, String>()
        val internal = candidateInternalDuplicates(candidates)
        for ((row, reason) in internal) matches[row] = reason
        if (candidates.isEmpty() || existing.isEmpty()) return matches

        val candidateGroups = linkedMapOf<Pair<String, String>, MutableList<CandidateEntry>>()
        for (c in candidates) {
            if (c.kind != "expense" && c.kind != "income") continue
            if (c.amount <= 0L) continue
            val day = dayNumber(c.date) ?: continue
            candidateGroups.getOrPut(c.accountId to c.kind) { mutableListOf() }.add(CandidateEntry(c, day))
        }
        val existingGroups = linkedMapOf<Pair<String, String>, MutableList<LocalEntry>>()
        for (t in existing) {
            if (t.kind != "expense" && t.kind != "income") continue
            if (t.amount <= 0L) continue
            val day = dayNumber(t.date) ?: continue
            existingGroups.getOrPut(t.accountId to t.kind) { mutableListOf() }.add(LocalEntry(t, day))
        }

        for ((key, groupCandidates) in candidateGroups) {
            val groupExisting = existingGroups[key] ?: continue
            val existingByDayAmount = HashMap<Pair<Int, Long>, MutableList<ImportExistingTransaction>>()
            for (entry in groupExisting) {
                existingByDayAmount.getOrPut(entry.day to entry.tx.amount) { mutableListOf() }.add(entry.tx)
            }

            // 等级 1 / 等级 2：单笔对单笔。
            for (entry in groupCandidates) {
                val c = entry.c
                val sameDay = existingByDayAmount[entry.day to c.amount].orEmpty()
                if (sameDay.isNotEmpty()) {
                    val aux = sameDay.any { auxiliarySimilar(c, it) }
                    val suffix = if (aux) "（商户/备注/时间也相似）" else ""
                    matches[c.sourceRow] = "疑似重复：与本地 ${monthDay(c.date)} 的一笔 ${fmtYuan(c.amount)} 相同$suffix"
                    continue
                }
                for (delta in intArrayOf(-1, 1)) {
                    val adjacent = existingByDayAmount[(entry.day + delta) to c.amount].orEmpty()
                    val hit = adjacent.firstOrNull { auxiliarySimilar(c, it) }
                    if (hit != null) {
                        matches[c.sourceRow] =
                            "疑似重复：与本地 ${monthDay(hit.date)}（相邻日）的一笔 ${fmtYuan(c.amount)} 金额相同且商户/备注/时间相似"
                        break
                    }
                }
            }

            // 等级 3：多笔组合。只保留尚未被单笔命中的候选参与组合。
            if (groupCandidates.size in 1..MAX_CANDIDATES_FOR_COMBO && groupExisting.isNotEmpty()) {
                findComboMatches(groupCandidates, groupExisting, matches)
            }
        }
        return matches
    }

    /** 候选之间的内部重复：仅不同分段、时间非空且相等、商户相似、金额日期一致时标记。 */
    fun candidateInternalDuplicates(candidates: List<ImportCandidate>): Map<Int, String> {
        val out = linkedMapOf<Int, String>()
        val valid = candidates.filter {
            it.kind == "expense" || it.kind == "income"
        }.filter { it.amount > 0L && it.time.isNotBlank() && it.merchant.isNotBlank() }
        for (i in valid.indices) {
            for (j in i + 1 until valid.size) {
                val a = valid[i]
                val b = valid[j]
                if (a.sourceSegment <= 0 || b.sourceSegment <= 0 || a.sourceSegment == b.sourceSegment) continue
                if (a.date != b.date || a.amount != b.amount || a.kind != b.kind || a.accountId != b.accountId) continue
                if (!sameTime(a.time, b.time)) continue
                if (!textSimilar(a.merchant, b.merchant)) continue
                val reason = "疑似重复：与第 ${a.sourceSegment}/${b.sourceSegment} 段重叠位置的同日期、同时间、同金额、同商户记录一致"
                if (a.sourceRow !in out) out[a.sourceRow] = reason
                if (b.sourceRow !in out) out[b.sourceRow] = reason
            }
        }
        return out
    }

    private fun findComboMatches(
        candidates: List<CandidateEntry>,
        existing: List<LocalEntry>,
        matches: MutableMap<Int, String>
    ) {
        if (existing.isEmpty()) return
        val sortedCandidates = candidates.sortedWith(compareBy({ it.day }, { it.c.sourceRow }))
        val sortedExisting = existing.sortedWith(compareBy({ it.day }, { it.tx.amount }))
        // 逐两日窗口处理，避免跨 30 天甚至整批的任意组合。
        val anchors = sortedCandidates.map { it.day }.distinct()
        for (anchor in anchors) {
            val candPool = sortedCandidates.filter { it.day == anchor || it.day == anchor + 1 }
            if (candPool.isEmpty()) continue
            // 本地池只取与候选窗口同日/相邻日的流水；本地组合自身日期跨度 ≤1 天。
            val localPool = sortedExisting.filter { it.day in (anchor - 1)..(anchor + 2) }
            if (localPool.isEmpty()) continue
            // 极端大池不枚举组合，避免在手机上出现指数级耗时；单笔同日/相邻日查重仍照常执行。
            if (localPool.size > MAX_LOCAL_POOL_FOR_COMBO || candPool.size > MAX_CANDIDATES_FOR_COMBO) continue
            val maxTarget = candPool.sortedByDescending { it.c.amount }.take(MAX_GROUP_SIZE).sumOf { it.c.amount }
            if (maxTarget <= 0L) continue
            val subsetSums = buildLocalSubsetSums(localPool, maxTarget)
            if (subsetSums.isEmpty()) continue

            val picked = IntArray(MAX_GROUP_SIZE)
            fun walk(start: Int, depth: Int, sum: Long, minDay: Int) {
                if (depth >= 1) {
                    val locals = subsetSums[sum]
                    if (locals != null) {
                        val candSize = depth
                        val chosen = (0 until depth).map { candPool[picked[it]] }
                        // 单笔对单笔已经在等级1/2处理；这里只处理至少一方为组合的情况。
                        for (localSubset in locals) {
                            if (candSize == 1 && localSubset.size == 1) continue
                            val aux = hasAuxiliaryEvidence(chosen, localSubset)
                            if (!aux) continue
                            val candDates = chosen.map { it.c.date }.sorted()
                            val candSpanOk = dayNumber(candDates.last())!! - dayNumber(candDates.first())!! <= 1
                            if (!candSpanOk) continue
                            val localDays = localSubset.mapNotNull { dayNumber(it.date) }
                            if (localDays.isEmpty()) continue
                            val localMinDay = localDays.min()
                            val localMaxDay = localDays.max()
                            val localSpanOk = localMaxDay - localMinDay <= 1
                            if (!localSpanOk) continue
                            val candMinDay = dayNumber(candDates.first())!!
                            val candMaxDay = dayNumber(candDates.last())!!
                            if (localMaxDay < candMinDay - 1 || localMinDay > candMaxDay + 1) continue
                            val reason = comboReason(chosen.map { it.c }, localSubset)
                            for (entry in chosen) {
                                if (entry.c.sourceRow !in matches) matches[entry.c.sourceRow] = reason
                            }
                        }
                    }
                }
                if (depth == MAX_GROUP_SIZE) return
                for (index in start until candPool.size) {
                    val day = candPool[index].day
                    if (depth > 0 && day - minDay > 1) break
                    val nextSum = sum + candPool[index].c.amount
                    if (nextSum < sum) break
                    if (nextSum > maxTarget) continue
                    picked[depth] = index
                    walk(index + 1, depth + 1, nextSum, if (depth == 0) day else minDay)
                }
            }
            walk(0, 0, 0L, 0)
        }
    }

    private fun comboReason(cands: List<ImportCandidate>, locals: List<ImportExistingTransaction>): String {
        val date = cands.minOf { it.date }
        val total = cands.sumOf { it.amount }
        val localDesc = if (locals.size == 1) "一笔" else "${locals.size} 笔合计"
        val candDesc = if (cands.size == 1) "本笔" else "本次 ${cands.size} 笔合计"
        val aux = if (cands.size > 1 && locals.size > 1) "（商户/备注/时间等辅助依据）" else "（另有商户/备注/时间相似依据）"
        return "疑似重复：$candDesc ${fmtYuan(total)} 与本地 ${monthDay(locals.first().date)} 的$localDesc ${fmtYuan(total)} 相同$aux" +
            if (cands.size > 1) "；涉及日期 ${date} 前后" else ""
    }

    private fun hasAuxiliaryEvidence(
        cands: List<CandidateEntry>,
        locals: List<ImportExistingTransaction>
    ): Boolean = cands.any { entry -> locals.any { auxiliarySimilar(entry.c, it) } }

    /** 商户/备注/交易时间相似；分类不参与硬性或辅助判断。 */
    private fun auxiliarySimilar(c: ImportCandidate, t: ImportExistingTransaction): Boolean {
        if (textSimilar(c.merchant, t.note)) return true
        if (textSimilar(c.note, t.note)) return true
        if (textSimilar(c.merchant, t.note) || textSimilar(c.note, t.note)) return true
        if (c.time.isNotBlank() && t.time.isNotBlank() && sameTime(c.time, t.time)) return true
        return false
    }

    private fun normalizeText(raw: String): String = raw.trim().lowercase()
        .replace(Regex("[\\s\\p{Punct}，。、（）：；！？·—\\-]"), "")

    private fun textSimilar(a: String, b: String): Boolean {
        val x = normalizeText(a)
        val y = normalizeText(b)
        if (x.isEmpty() || y.isEmpty()) return false
        if (x == y) return true
        if (x.length >= 2 && y.length >= 2 && (x.contains(y) || y.contains(x))) return true
        if (x.length < 2 || y.length < 2) return false
        val bx = x.windowed(2).toSet()
        val by = y.windowed(2).toSet()
        val union = bx + by
        if (union.isEmpty()) return false
        return (bx intersect by).size.toDouble() / union.size >= 0.5
    }

    private fun sameTime(a: String, b: String): Boolean {
        val ma = parseMinutes(a) ?: return false
        val mb = parseMinutes(b) ?: return false
        return kotlin.math.abs(ma - mb) <= 1
    }

    private fun parseMinutes(raw: String): Int? {
        val m = Regex("(\\d{1,2}):(\\d{2})").find(raw) ?: return null
        val h = m.groupValues[1].toIntOrNull() ?: return null
        val min = m.groupValues[2].toIntOrNull() ?: return null
        if (h !in 0..23 || min !in 0..59) return null
        return h * 60 + min
    }

    private fun monthDay(date: String): String = if (date.length >= 10) date.substring(5, 10) else date

    /** 枚举本地池里 1..4 笔、日期跨度 ≤1 天、合计不超过 maxTarget 的组合；按金额建索引。 */
    private fun buildLocalSubsetSums(
        pool: List<LocalEntry>,
        maxTarget: Long
    ): Map<Long, List<List<ImportExistingTransaction>>> {
        val sorted = pool.sortedWith(compareBy({ it.day }, { it.tx.amount }))
        val sums = HashMap<Long, MutableList<List<ImportExistingTransaction>>>()
        val picked = IntArray(MAX_GROUP_SIZE)

        fun walk(start: Int, depth: Int, sum: Long, minDay: Int) {
            if (depth > 0) {
                val list = sums.getOrPut(sum) { mutableListOf() }
                if (list.size < MAX_LOCAL_SUBSETS_PER_SUM) {
                    list += (0 until depth).map { sorted[picked[it]].tx }
                }
            }
            if (depth == MAX_GROUP_SIZE) return
            for (index in start until sorted.size) {
                val entry = sorted[index]
                if (depth > 0 && entry.day - minDay > 1) break
                val next = sum + entry.tx.amount
                if (next < sum) break
                if (next > maxTarget) continue
                picked[depth] = index
                walk(index + 1, depth + 1, next, if (depth == 0) entry.day else minDay)
            }
        }
        walk(0, 0, 0L, 0)
        return sums
    }

    private fun dayNumber(date: String): Int? {
        val parts = date.split('-')
        if (parts.size != 3) return null
        val year = parts[0].toIntOrNull() ?: return null
        val month = parts[1].toIntOrNull() ?: return null
        val day = parts[2].toIntOrNull() ?: return null
        if (month !in 1..12 || day !in 1..31) return null
        val calendar = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            isLenient = false
            clear()
            set(year, month - 1, day)
        }
        return try {
            (calendar.timeInMillis / 86_400_000L).toInt()
        } catch (_: Exception) {
            null
        }
    }
}
