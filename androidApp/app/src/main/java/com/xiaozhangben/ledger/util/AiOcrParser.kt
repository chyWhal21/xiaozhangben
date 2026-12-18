package com.xiaozhangben.ledger.util

import java.util.Calendar
import java.util.GregorianCalendar
import java.util.TimeZone
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * AI 专用宽松解析器（v6.0.2）：只改 AI 识别路径，CSV/Excel 的严格规则与模型完全不动。
 *
 * - 金额先按十进制字符串解析为整数分（支持 ¥/￥、千分位、元后缀、正负号），转绝对值后必须 > 0；
 * - 日期完整格式做真实日历校验；只有月日、今天/昨天无法锚定、未来日期、rawDate 冲突、
 *   uncertainFields 含必要字段等一律进入待确认，绝不静默补当前年份或猜测；
 * - 必要字段不确定转待确认（保留原始字段），无法解析的硬格式错误保留为失败行；
 * - 退款/撤销/冲正默认待确认；AI 返回的账户名只作参考，不改变页面统一账户。
 */
object AiOcrParser {

    private val json = Json { ignoreUnknownKeys = true }

    private val timeSuffix =
        """(?:[ T](?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d{1,9})?)?(?:Z|[+-]\d{2}:?\d{2})?)?"""

    private val fullDatePatterns = listOf(
        Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})""" + timeSuffix + """\z"""),
        Regex("""^(\d{4})/(\d{1,2})/(\d{1,2})""" + timeSuffix + """\z"""),
        Regex("""^(\d{4})年(\d{1,2})月(\d{1,2})日""" + timeSuffix + """\z"""),
        Regex("""^(\d{4})\.(\d{1,2})\.(\d{1,2})""" + timeSuffix + """\z""")
    )

    private val monthDayPatterns = listOf(
        Regex("""^(\d{1,2})月(\d{1,2})日""" + timeSuffix + """\z"""),
        Regex("""^(\d{1,2})-(\d{1,2})""" + timeSuffix + """\z"""),
        Regex("""^(\d{1,2})/(\d{1,2})""" + timeSuffix + """\z""")
    )

    private val currencyRegex = Regex("""[¥￥]""")

    /** 金额：返回绝对值的整数分；格式错误/0 返回 null，最多两位小数，不经过 Double/Float。 */
    fun parseAiAmount(raw: String): Long? {
        var s = raw.trim().replace("\u00A0", "").replace(" ", "")
        if (s.isEmpty()) return null
        s = s.removeSuffix("元").removeSuffix("圆")
        val cents = parseYuanToCents(s) ?: return null
        if (cents == Long.MIN_VALUE) return null
        val abs = if (cents < 0) -cents else cents
        return abs.takeIf { it > 0L }
    }

    /** 原始金额是否带负号（仅作为展示/辅助证据，不直接决定收支）。 */
    fun amountShowsNegative(raw: String): Boolean {
        val compact = raw.trim().replace(" ", "").replace(currencyRegex, "")
        return compact.startsWith("-")
    }

    private fun parseKind(raw: String): String? = when (raw.trim().lowercase()) {
        "expense", "支出", "支", "消费", "付款", "支付" -> "expense"
        "income", "收入", "收", "收款", "转入" -> "income"
        else -> null
    }

    private fun parseSpecial(raw: String): String = when (raw.trim().lowercase()) {
        "", "normal", "正常" -> "normal"
        "refund", "退款" -> "refund"
        "reversal", "撤销", "冲正" -> "reversal"
        else -> "unknown"
    }

    fun specialLabel(type: String): String = when (type) {
        "refund" -> "退款"
        "reversal" -> "撤销/冲正"
        "unknown" -> "特殊交易"
        else -> ""
    }

    private data class DateResult(
        val date: String? = null,
        /** 待确认原因；非空且 hardFailure=false 时进入待确认。 */
        val pendingReason: String? = null,
        val hardFailure: Boolean = false,
        val failureReason: String = ""
    )

    private fun validDate(y: Int, m: Int, d: Int): Boolean {
        if (y !in 1..9999 || m !in 1..12 || d < 1) return false
        val c = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            isLenient = false
            clear()
            set(y, m - 1, d)
        }
        return try {
            c.timeInMillis
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun shiftDate(ymd: String, days: Int): String? {
        val parts = ymd.split('-')
        if (parts.size != 3) return null
        val y = parts[0].toIntOrNull() ?: return null
        val m = parts[1].toIntOrNull() ?: return null
        val d = parts[2].toIntOrNull() ?: return null
        if (!validDate(y, m, d)) return null
        val c = GregorianCalendar(TimeZone.getTimeZone("UTC")).apply {
            clear()
            set(y, m - 1, d)
            add(Calendar.DAY_OF_MONTH, days)
        }
        return "%04d-%02d-%02d".format(
            c.get(Calendar.YEAR), c.get(Calendar.MONTH) + 1, c.get(Calendar.DAY_OF_MONTH)
        )
    }

    private fun parseDate(raw: String, recognitionDate: String): DateResult {
        val text = raw.trim()
        if (text.isEmpty()) return DateResult(pendingReason = "缺少日期")
        // 今天/昨天只在 AI 按提示确认了截图上下文锚点后才应使用；本地按同一 recognitionDate 换算。
        val relative = Regex("""^(今天|昨天)(?:[ T].*)?$""").matchEntire(text)
        if (relative != null) {
            val date = shiftDate(recognitionDate, if (relative.groupValues[1] == "今天") 0 else -1)
                ?: return DateResult(pendingReason = "无法按识别日期换算：$text")
            if (date > recognitionDate) return DateResult(pendingReason = "日期晚于识别日期：$text")
            return DateResult(date = date)
        }
        for (pattern in fullDatePatterns) {
            val m = pattern.matchEntire(text) ?: continue
            val y = m.groupValues[1].toIntOrNull()
            val mo = m.groupValues[2].toIntOrNull()
            val d = m.groupValues[3].toIntOrNull()
            if (y == null || mo == null || d == null || !validDate(y, mo, d)) {
                return DateResult(pendingReason = "日期不存在：$text")
            }
            val canonical = "%04d-%02d-%02d".format(y, mo, d)
            if (canonical > recognitionDate) return DateResult(pendingReason = "日期晚于识别日期：$text")
            return DateResult(date = canonical)
        }
        // 只有月日：本地绝不补当前年；可由用户在待确认里补全完整日期。
        for (pattern in monthDayPatterns) {
            val m = pattern.matchEntire(text) ?: continue
            val mo = m.groupValues[1].toIntOrNull()
            val d = m.groupValues[2].toIntOrNull()
            if (mo == null || d == null || !validDate(2000, mo, d)) {
                return DateResult(pendingReason = "日期不存在：$text")
            }
            return DateResult(pendingReason = "只有月日（$text），无法确定年份，请补充完整日期")
        }
        return DateResult(hardFailure = true, failureReason = "日期格式无法识别：$text")
    }

    private fun monthDayOf(date: String): String = if (date.length >= 10) date.substring(5, 10) else ""

    /** rawDate 与归一化 date 是否冲突；rawDate 只有月日时只比较月日。 */
    private fun rawDateConflicts(rawDate: String, normalized: String, recognitionDate: String): Boolean {
        val raw = rawDate.trim()
        if (raw.isEmpty()) return false
        val parsed = parseDate(raw, recognitionDate)
        if (parsed.date != null) return parsed.date != normalized
        val mo = Regex("""^(\d{1,2})[月/-](\d{1,2})日?""").find(raw) ?: return false
        val mm = mo.groupValues[1].toIntOrNull() ?: return false
        val dd = mo.groupValues[2].toIntOrNull() ?: return false
        return "%02d-%02d".format(mm, dd) != monthDayOf(normalized)
    }

    private fun uncertainSet(obj: JsonObject): Set<String> {
        val element = obj["uncertainFields"] ?: return emptySet()
        val out = mutableSetOf<String>()
        when (element) {
            is JsonArray -> element.forEach { item ->
                (item as? JsonPrimitive)?.contentOrNull?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let(out::add)
            }
            is JsonPrimitive -> element.contentOrNull.orEmpty().split(',', '，', ';', '；')
                .map { it.trim().lowercase() }.filter { it.isNotEmpty() }.forEach(out::add)
            else -> Unit
        }
        return out
    }

    private fun JsonObject.string(key: String): String {
        val value = this[key] as? JsonPrimitive ?: return ""
        return value.contentOrNull.orEmpty().trim()
    }

    private fun JsonObject.primitiveText(key: String): String {
        val value = this[key] as? JsonPrimitive ?: return ""
        return value.contentOrNull.orEmpty().trim()
    }

    private fun JsonObject.rawFields(): Map<String, String> {
        val out = linkedMapOf<String, String>()
        for ((k, v) in this) {
            val text = when (v) {
                is JsonPrimitive -> v.contentOrNull.orEmpty()
                is JsonArray -> v.toString()
                else -> v.toString()
            }
            out[k] = text.take(500)
        }
        return out
    }

    private fun isRequiredUncertain(fields: Set<String>): String? {
        val required = listOf("date", "amount", "kind")
        val hit = required.filter { it in fields }
        return if (hit.isEmpty()) null else hit.joinToString("、")
    }

    fun parse(
        content: String,
        context: ImportContext,
        recognitionDate: String = todayStr(),
        sourceSegment: Int = 0
    ): ImportResult {
        val root = try {
            json.parseToJsonElement(AiService.extractJson(content))
        } catch (e: Exception) {
            throw IllegalArgumentException("AI 返回内容无法解析：${e.message ?: "JSON 错误"}")
        }
        val array = when {
            root is JsonArray -> root
            root is JsonObject && root["transactions"] is JsonArray -> (root["transactions"] as JsonArray)
            else -> throw IllegalArgumentException("AI 返回缺少 transactions 数组")
        }
        if (array.isEmpty()) throw IllegalArgumentException("AI 没有识别到可导入的账单")
        val defaultAccount = context.accounts.firstOrNull { it.id == context.defaultAccountId }
            ?: context.accounts.firstOrNull()
            ?: throw IllegalArgumentException("本地没有可用账户，请先添加账户")
        val candidates = mutableListOf<ImportCandidate>()
        val failures = mutableListOf<ImportFailure>()
        val pendingAi = mutableListOf<AiPendingRecord>()
        var usedCategoryFallback = false
        var usedAccountHint = false
        var usedNegativeAmount = false

        array.forEachIndexed { index, element ->
            val row = index + 1
            val obj = element as? JsonObject
            if (obj == null) {
                failures += ImportFailure(
                    row, ImportFailureKind.FORMAT, "记录不是 JSON 对象",
                    rawFields = mapOf("raw" to element.toString().take(500))
                )
                return@forEachIndexed
            }
            val rawFields = obj.rawFields()
            val uncertain = uncertainSet(obj)

            val dateRaw = obj.string("date")
            val rawDate = obj.string("rawDate")
            val dateResult = parseDate(dateRaw, recognitionDate)
            val amountRaw = obj.string("rawAmount").ifBlank { obj.primitiveText("amount") }
            val amountMissing = amountRaw.isBlank()
            val amount = if (amountMissing) null else parseAiAmount(amountRaw)
            val kindRaw = obj.string("kind")
            val kindParsed = parseKind(kindRaw)
            val special = parseSpecial(obj.string("specialType"))
            val merchant = obj.string("merchant")
            val noteOnly = obj.string("note")
            val note = merchant.ifBlank { noteOnly }
            val suggestCategory = obj.string("suggestCategory").ifBlank { obj.string("category") }
            val accountHint = obj.string("account")
            if (accountHint.isNotBlank()) usedAccountHint = true
            val time = obj.string("time")
            if (amount != null && amountShowsNegative(amountRaw)) usedNegativeAmount = true

            // 硬格式错误：必要字段存在但语法无法解析（不静默丢弃，保留原始字段与原因）。
            if (dateResult.hardFailure) {
                failures += ImportFailure(
                    row, ImportFailureKind.FORMAT, dateResult.failureReason, rawFields
                )
                return@forEachIndexed
            }
            if (!amountMissing && amount == null) {
                failures += ImportFailure(
                    row, ImportFailureKind.FORMAT, "金额格式不正确：$amountRaw", rawFields
                )
                return@forEachIndexed
            }

            val pendingReasons = mutableListOf<String>()
            dateResult.pendingReason?.let { pendingReasons += it }
            if (dateResult.date != null && rawDate.isNotBlank() &&
                rawDateConflicts(rawDate, dateResult.date, recognitionDate)
            ) {
                pendingReasons += "rawDate（$rawDate）与归一化日期 ${dateResult.date} 冲突"
            }
            if (amountMissing) pendingReasons += "缺少金额"
            if (kindParsed == null) {
                pendingReasons += if (kindRaw.isBlank() || kindRaw == "unknown" || kindRaw == "无法判断") {
                    "无法判断收支类型" + if (amountShowsNegative(amountRaw)) "（原始金额带负号，仅作参考）" else ""
                } else {
                    "收支类型无法识别：$kindRaw"
                }
            }
            if (special != "normal") {
                pendingReasons += "特殊交易（${specialLabel(special)}）需确认收支方向"
            }
            isRequiredUncertain(uncertain)?.let { pendingReasons += "AI 标记了不确定字段：$it" }

            val dateValue = dateResult.date.orEmpty()
            val kindValue = kindParsed ?: "unknown"

            if (pendingReasons.isNotEmpty()) {
                pendingAi += AiPendingRecord(
                    sourceRow = row,
                    date = dateValue,
                    amount = amount,
                    kind = kindValue,
                    categoryId = "",
                    accountId = defaultAccount.id,
                    note = note,
                    merchant = merchant,
                    rawDate = dateRaw.ifBlank { rawDate },
                    rawAmount = amountRaw,
                    rawKind = kindRaw,
                    rawCategory = suggestCategory,
                    specialType = special,
                    uncertainFields = uncertain.toList(),
                    reason = pendingReasons.joinToString("；"),
                    sourceSegment = sourceSegment,
                    time = time,
                    aiAccountName = accountHint,
                    rawFields = rawFields
                )
                return@forEachIndexed
            }

            val category = if (suggestCategory.isNotBlank()) {
                context.categories.firstOrNull {
                    it.kind == kindValue && it.name.trim() == suggestCategory.trim()
                } ?: context.categories.firstOrNull {
                    it.kind == kindValue && it.name.trim() == "其他"
                }.also { if (it != null) usedCategoryFallback = true }
            } else {
                context.categories.firstOrNull {
                    it.kind == kindValue && it.name.trim() == "其他"
                }.also { if (it != null) usedCategoryFallback = true }
            }
            if (category == null) {
                failures += ImportFailure(
                    row, ImportFailureKind.CATEGORY,
                    "分类「${suggestCategory.ifBlank { "未提供" }}」未匹配，且本地没有其他分类",
                    rawFields
                )
                return@forEachIndexed
            }
            // AI 返回的账户名只作参考，不覆盖页面级统一账户；候选先挂默认账户。
            val duplicate = BillImporter.duplicateKey(
                dateValue, amount ?: 0L, kindValue, defaultAccount.id, "", note
            ) in context.existingDuplicateKeys
            candidates += ImportCandidate(
                sourceRow = row,
                date = dateValue,
                kind = kindValue,
                amount = amount ?: 0L,
                categoryId = category.id,
                categoryName = category.name,
                accountId = defaultAccount.id,
                accountName = defaultAccount.name,
                note = note,
                suspectedDuplicate = duplicate,
                merchant = merchant,
                time = time,
                specialType = special,
                accountHint = accountHint,
                sourceSegment = sourceSegment,
                uncertainFields = uncertain.toList()
            )
        }
        val warnings = mutableListOf("AI 识别结果可能不准确，请逐条核对后再导入")
        if (usedCategoryFallback) warnings += "AI 建议分类未匹配时使用了「其他」，请核对"
        if (usedAccountHint) warnings += "AI 返回的账户名仅作识别参考，不改写页面统一账户"
        if (usedNegativeAmount) warnings += "金额已统一为绝对值，原始带符号金额仅作核对参考"
        if (pendingAi.isNotEmpty()) warnings += "有 ${pendingAi.size} 条记录待确认，补齐有效字段后才会进入可导入列表"
        if (failures.isNotEmpty()) warnings += "有 ${failures.size} 条记录解析失败，可在未导入明细查看原始字段"
        return ImportResult(
            fileName = "账单截图",
            format = ImportFormatKind.AI_OCR,
            warnings = warnings,
            candidates = candidates,
            failures = failures,
            pendingDirections = emptyList(),
            pendingAi = pendingAi
        )
    }
}
