package com.xiaozhangben.ledger.util

import java.util.GregorianCalendar
import java.util.TimeZone

/**
 * AI 导入（截图识别 / AI 列映射）的宽松查重。
 *
 * 与普通 CSV/Excel 导入的“日期 + 金额 + 类型 + 账户 + 备注完全一致”不同，
 * AI 导入只要求：
 *  - 账户相同、收支类型相同；
 *  - 金额相同，或“近期几笔本地记录合计”与本次一笔金额相同，
 *    或“本次导入几笔合计”与近期一笔/几笔本地记录合计相同；
 *  - 备注完全不参与判断；
 *  - 日期不要求同一天，只要落在导入批次前后 [RECENT_WINDOW_DAYS] 天内。
 *
 * 这里只做“疑似重复”标记，绝不自动删除或跳过；用户仍可在核对页手动勾选。
 */
data class ImportExistingTransaction(
    val date: String,
    val amount: Long,
    val kind: String,
    val accountId: String
)

object AiImportDuplicateScanner {

    /** 与导入批次日期相差不超过 30 天都算“近期”。 */
    const val RECENT_WINDOW_DAYS = 30

    /** 最多把 4 笔合并成一个金额来比较，避免组合爆炸和误报。 */
    private const val MAX_GROUP_SIZE = 4

    /** 每个账户/类型最多取 60 笔近期记录参与组合计算。 */
    private const val MAX_POOL_SIZE = 60

    /** 候选账单超过 40 笔时只做单笔金额匹配，不做多笔组合匹配。 */
    private const val MAX_GROUP_CANDIDATES = 40

    /**
     * 返回 sourceRow -> 疑似重复原因。
     * 没有命中的候选不会出现在结果里。
     */
    fun scan(
        candidates: List<ImportCandidate>,
        existing: List<ImportExistingTransaction>
    ): Map<Int, String> {
        if (candidates.isEmpty() || existing.isEmpty()) return emptyMap()

        val candidateGroups = linkedMapOf<Pair<String, String>, MutableList<ImportCandidate>>()
        for (candidate in candidates) {
            if (candidate.kind != "expense" && candidate.kind != "income") continue
            candidateGroups
                .getOrPut(candidate.accountId to candidate.kind) { mutableListOf() }
                .add(candidate)
        }
        if (candidateGroups.isEmpty()) return emptyMap()

        val existingGroups = linkedMapOf<Pair<String, String>, MutableList<ImportExistingTransaction>>()
        for (transaction in existing) {
            if (transaction.kind != "expense" && transaction.kind != "income") continue
            existingGroups
                .getOrPut(transaction.accountId to transaction.kind) { mutableListOf() }
                .add(transaction)
        }

        val matches = linkedMapOf<Int, String>()
        for ((key, groupCandidates) in candidateGroups) {
            val poolSource = existingGroups[key] ?: continue
            val candidateDays = groupCandidates.mapNotNull { dayNumber(it.date) }
            if (candidateDays.isEmpty()) continue
            val minDay = candidateDays.minOrNull() ?: continue
            val maxDay = candidateDays.maxOrNull() ?: continue

            // 金额都是正数：单笔导入最多只能匹配到“最近 4 笔导入金额之和”。
            val maxTarget = groupCandidates
                .sortedByDescending { it.amount }
                .take(MAX_GROUP_SIZE)
                .sumOf { it.amount }
            if (maxTarget <= 0L) continue

            val pool = poolSource.asSequence()
                .filter { it.amount > 0L && it.amount <= maxTarget }
                .mapNotNull { transaction ->
                    val day = dayNumber(transaction.date) ?: return@mapNotNull null
                    if (day < minDay - RECENT_WINDOW_DAYS || day > maxDay + RECENT_WINDOW_DAYS) {
                        null
                    } else {
                        transaction to day
                    }
                }
                .sortedWith(
                    compareBy<Pair<ImportExistingTransaction, Int>>(
                        { distanceToRange(it.second, minDay, maxDay) },
                        { it.first.date },
                        { it.first.amount }
                    )
                )
                .take(MAX_POOL_SIZE)
                .map { it.first }
                .toList()
            if (pool.isEmpty()) continue

            // sum -> 最少用几笔本地记录能凑出这个金额
            val localSums = buildSubsetSums(pool, maxTarget)

            // 1) 一笔导入金额 == 本地一笔或几笔合计。
            for (candidate in groupCandidates) {
                val subsetSize = localSums[candidate.amount] ?: continue
                matches[candidate.sourceRow] = reasonForLocalSubset(subsetSize)
            }

            // 2) 本次导入几笔合计 == 本地一笔或几笔合计。
            if (groupCandidates.size in 2..MAX_GROUP_CANDIDATES) {
                findCandidateGroupMatches(
                    candidates = groupCandidates,
                    localSums = localSums,
                    maxTarget = maxTarget,
                    matches = matches
                )
            }
        }
        return matches
    }

    private fun findCandidateGroupMatches(
        candidates: List<ImportCandidate>,
        localSums: Map<Long, Int>,
        maxTarget: Long,
        matches: MutableMap<Int, String>
    ) {
        val sorted = candidates
            .mapNotNull { candidate ->
                dayNumber(candidate.date)?.let { day -> candidate to day }
            }
            .sortedWith(compareBy({ it.second }, { it.first.sourceRow }))
        if (sorted.size < 2) return

        val picked = IntArray(MAX_GROUP_SIZE)

        fun walk(start: Int, depth: Int, sum: Long, minDay: Int) {
            if (depth >= 2) {
                val localSize = localSums[sum]
                if (localSize != null) {
                    val reason = if (localSize == 1) {
                        "本次多笔合计与近期一笔相同"
                    } else {
                        "本次多笔合计与近期 $localSize 笔合计相同"
                    }
                    for (index in 0 until depth) {
                        val row = sorted[picked[index]].first.sourceRow
                        if (!matches.containsKey(row)) matches[row] = reason
                    }
                }
            }
            if (depth == MAX_GROUP_SIZE) return

            for (index in start until sorted.size) {
                val day = sorted[index].second
                // 日期按升序排列，超出窗口后后面的只会更远。
                if (depth > 0 && day - minDay > RECENT_WINDOW_DAYS) break
                val nextSum = sum + sorted[index].first.amount
                if (nextSum < sum) break
                if (nextSum > maxTarget) continue
                picked[depth] = index
                walk(
                    start = index + 1,
                    depth = depth + 1,
                    sum = nextSum,
                    minDay = if (depth == 0) day else minDay
                )
            }
        }
        walk(start = 0, depth = 0, sum = 0L, minDay = 0)
    }

    /**
     * 枚举本地近期记录中 1..MAX_GROUP_SIZE 笔的合计金额。
     * 只保留不超过 [maxTarget] 的金额，并按金额升序提前剪枝。
     */
    private fun buildSubsetSums(
        pool: List<ImportExistingTransaction>,
        maxTarget: Long
    ): Map<Long, Int> {
        val sorted = pool.sortedBy { it.amount }
        val sums = HashMap<Long, Int>()

        fun record(sum: Long, size: Int) {
            val previous = sums[sum]
            if (previous == null || size < previous) sums[sum] = size
        }

        fun walk(start: Int, depth: Int, sum: Long) {
            if (depth > 0) record(sum, depth)
            if (depth == MAX_GROUP_SIZE) return
            for (index in start until sorted.size) {
                val next = sum + sorted[index].amount
                if (next < sum) break
                if (next > maxTarget) break // 金额已升序，后面只会更大
                walk(index + 1, depth + 1, next)
            }
        }
        walk(start = 0, depth = 0, sum = 0L)
        return sums
    }

    private fun reasonForLocalSubset(size: Int): String =
        if (size <= 1) "与近期一笔金额相同" else "与近期 $size 笔合计相同"

    private fun distanceToRange(day: Int, minDay: Int, maxDay: Int): Int = when {
        day < minDay -> minDay - day
        day > maxDay -> day - maxDay
        else -> 0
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
