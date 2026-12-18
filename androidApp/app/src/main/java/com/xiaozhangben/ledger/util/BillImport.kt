package com.xiaozhangben.ledger.util

import java.util.GregorianCalendar
import java.util.Locale

data class ImportAccountRef(val id: String, val name: String, val type: String)

data class ImportCategoryRef(val id: String, val name: String, val kind: String)

enum class ImportFormatKind(val label: String) {
    WECHAT("微信账单"),
    ALIPAY("支付宝账单"),
    STANDARD("小账本标准模板"),
    GENERIC("通用表格"),
    AI_OCR("AI 识别结果"),
    AI_TABLE("AI 解析表格")
}

enum class ImportFailureKind(val label: String) {
    FORMAT("格式错误"),
    CATEGORY("分类未匹配"),
    ACCOUNT("账户未匹配"),
    DIRECTION("方向未指定")
}

data class ImportContext(
    val accounts: List<ImportAccountRef>,
    val categories: List<ImportCategoryRef>,
    val defaultAccountId: String,
    val existingDuplicateKeys: Set<String>
)

data class ImportFailure(
    val sourceRow: Int,
    val kind: ImportFailureKind,
    val reason: String,
    /** AI 识别失败时保留原始字段，仅在本地核对页展示，不进日志。 */
    val rawFields: Map<String, String> = emptyMap()
)

data class ImportCandidate(
    val sourceRow: Int,
    val date: String,
    val kind: String,
    val amount: Long,
    val categoryId: String,
    val categoryName: String,
    val accountId: String,
    val accountName: String,
    val note: String,
    val suspectedDuplicate: Boolean,
    /** 宽松查重命中时的具体原因；普通表格导入保持空串。 */
    val duplicateReason: String = "",
    /** 以下为 v6.0.2 AI 识别专用元数据；本地 CSV/Excel 保持默认值。 */
    val merchant: String = "",
    val time: String = "",
    val specialType: String = "normal",
    val accountHint: String = "",
    val sourceSegment: Int = 0,
    val uncertainFields: List<String> = emptyList()
)

/** AI 返回但必要字段不确定/冲突/特殊的记录：默认不导入，可在核对页补齐后转为正常候选。 */
data class AiPendingRecord(
    val sourceRow: Int,
    val date: String = "",
    val amount: Long? = null,
    val kind: String = "unknown",
    val categoryId: String = "",
    val accountId: String = "",
    val note: String = "",
    val merchant: String = "",
    val rawDate: String = "",
    val rawAmount: String = "",
    val rawKind: String = "",
    val rawCategory: String = "",
    val specialType: String = "normal",
    val uncertainFields: List<String> = emptyList(),
    val reason: String = "",
    val sourceSegment: Int = 0,
    val time: String = "",
    val aiAccountName: String = "",
    val rawFields: Map<String, String> = emptyMap()
)

data class PendingDirection(
    val sourceRow: Int,
    val date: String,
    val amount: Long,
    val rawDirection: String,
    val rawCategory: String,
    val accountId: String,
    val accountName: String,
    val note: String,
    val format: ImportFormatKind
)

data class ImportResult(
    val fileName: String,
    val format: ImportFormatKind,
    val warnings: List<String>,
    val candidates: List<ImportCandidate>,
    val failures: List<ImportFailure>,
    val pendingDirections: List<PendingDirection>,
    /** v6.0.2：AI 待确认记录（普通表格路径始终为空）。 */
    val pendingAi: List<AiPendingRecord> = emptyList()
) {
    val suspectedDuplicateCount: Int get() = candidates.count { it.suspectedDuplicate }
}

data class PendingResolution(
    val candidate: ImportCandidate? = null,
    val failure: ImportFailure? = null
)

/**
 * 本地账单的格式识别、字段转换和疑似重复检测。
 *
 * 金额只通过 [parseYuanToCents] 做字符串整数运算；日期只接受明确支持的写法，
 * 无法确定时返回逐行错误，绝不猜测。
 */
object BillImporter {

    private data class ColumnMap(
        val date: Int,
        val direction: Int,
        val amount: Int,
        val category: Int?,
        val account: Int?,
        val note: Int?
    )

    private data class Header(
        val dataStart: Int,
        val columns: ColumnMap,
        val format: ImportFormatKind
    )

    private enum class DirectionState { EXPENSE, INCOME, UNKNOWN, INVALID }

    private class RowFailure(val kind: ImportFailureKind, message: String) : Exception(message)

    fun parse(
        bytes: ByteArray,
        fileName: String,
        sourceHint: String,
        context: ImportContext
    ): ImportResult {
        val table = TableParser.parse(bytes, fileName)
        val header = findHeader(table.rows, sourceHint)
        val warnings = table.warnings.toMutableList()
        var usedExternalAccountFallback = false
        var usedOtherCategory = false
        var usedDefaultAccount = false
        var defaultAccountName = ""

        val candidates = mutableListOf<ImportCandidate>()
        val failures = mutableListOf<ImportFailure>()
        val pending = mutableListOf<PendingDirection>()
        var dataRows = 0

        for (index in header.dataStart until table.rows.size) {
            val row = table.rows[index]
            if (row.cells.all { it.isBlank() }) continue
            dataRows++
            if (dataRows > TableParser.MAX_DATA_ROWS) {
                throw ImportFormatException("数据行超过 50,000 行，已取消导入")
            }
            try {
                val mapped = mapRow(row, header, context)
                if (mapped is Mapped.Pending) {
                    pending += mapped.value
                } else {
                    mapped as Mapped.Candidate
                    candidates += mapped.value
                    if (mapped.usedExternalAccountFallback) usedExternalAccountFallback = true
                    if (mapped.usedOtherCategory) usedOtherCategory = true
                    if (mapped.usedDefaultAccount) {
                        usedDefaultAccount = true
                        defaultAccountName = mapped.defaultAccountName
                    }
                }
            } catch (e: RowFailure) {
                failures += ImportFailure(row.rowNumber, e.kind, e.message ?: "该行无法导入")
            }
        }

        if (usedExternalAccountFallback) {
            warnings += "微信/支付宝账单已按来源归入本地账户"
        }
        if (usedOtherCategory) {
            warnings += "外部账单未提供本地分类，未匹配分类的支出/收入已归入「其他」"
        }
        if (usedDefaultAccount) {
            warnings += "标准模板未提供账户列，已使用默认账户「$defaultAccountName」"
        }

        val withDuplicates = candidates.map {
            it.copy(
                suspectedDuplicate = duplicateKey(
                    it.date, it.amount, it.kind, it.accountId, "", it.note
                ) in context.existingDuplicateKeys
            )
        }
        return ImportResult(
            fileName = fileName,
            format = header.format,
            warnings = warnings,
            candidates = withDuplicates,
            failures = failures,
            pendingDirections = pending
        )
    }

    fun resolvePending(
        pending: PendingDirection,
        finalKind: String,
        context: ImportContext
    ): PendingResolution {
        require(finalKind == "expense" || finalKind == "income") { "只能指定为支出或收入" }
        val category = when {
            pending.rawCategory.isNotBlank() -> context.categories.firstOrNull {
                it.kind == finalKind && sameName(it.name, pending.rawCategory)
            }
            pending.format == ImportFormatKind.WECHAT || pending.format == ImportFormatKind.ALIPAY ->
                otherCategory(context, finalKind)
            else -> null
        }
        if (category == null) {
            return PendingResolution(
                failure = ImportFailure(
                    pending.sourceRow,
                    ImportFailureKind.CATEGORY,
                    if (pending.rawCategory.isBlank()) {
                        "方向已指定，但该行缺少分类"
                    } else {
                        "方向指定为${kindLabel(finalKind)}后，分类「${pending.rawCategory}」仍未匹配"
                    }
                )
            )
        }
        val account = context.accounts.firstOrNull { it.id == pending.accountId }
            ?: return PendingResolution(
                failure = ImportFailure(pending.sourceRow, ImportFailureKind.ACCOUNT, "指定方向后找不到原账户")
            )
        val candidate = ImportCandidate(
            sourceRow = pending.sourceRow,
            date = pending.date,
            kind = finalKind,
            amount = pending.amount,
            categoryId = category.id,
            categoryName = category.name,
            accountId = account.id,
            accountName = account.name,
            note = pending.note,
            suspectedDuplicate = duplicateKey(
                pending.date, pending.amount, finalKind, account.id, "", pending.note
            ) in context.existingDuplicateKeys
        )
        return PendingResolution(candidate = candidate)
    }

    fun duplicateKey(
        date: String,
        amount: Long,
        kind: String,
        fromAccountId: String,
        toAccountId: String,
        note: String
    ): String = listOf(date, amount.toString(), kind, fromAccountId, toAccountId, note.trim())
        .joinToString("\u0000")

    /** 供 AI OCR 复用的严格日期校验；失败返回 null，不猜测。 */
    fun normalizeDateOrNull(raw: String): String? = try {
        normalizeDate(raw)
    } catch (_: RowFailure) {
        null
    }

    private sealed class Mapped {
        class Candidate(
            val value: ImportCandidate,
            val usedExternalAccountFallback: Boolean = false,
            val usedOtherCategory: Boolean = false,
            val usedDefaultAccount: Boolean = false,
            val defaultAccountName: String = ""
        ) : Mapped()

        class Pending(val value: PendingDirection) : Mapped()
    }

    private fun findHeader(rows: List<TableRow>, sourceHint: String): Header {
        var best: Triple<Int, ColumnMap, Int>? = null
        for (index in 0 until minOf(rows.size, 80)) {
            val row = rows[index]
            if (row.cells.all { it.isBlank() }) continue
            val columns = columnMap(row.cells)
            if (columns == null) continue
            val score = 3 + listOf(columns.category, columns.account, columns.note).count { it != null }
            val previous = best
            if (previous == null || score > previous.third) best = Triple(index, columns, score)
        }
        val found = best ?: throw ImportFormatException(
            "无法识别表格格式：未找到日期、收/支和金额列。可使用 AI 解析列映射。"
        )
        val (headerIndex, columns, _) = found
        val headerCells = rows[headerIndex].cells.map(::normalizeHeader)
        val headerText = headerCells.joinToString("")
        val preamble = rows.take(headerIndex + 1)
            .joinToString(" ") { it.cells.joinToString(" ") }
        val lowerPreamble = preamble.lowercase(Locale.ROOT)

        val hasWechatMarker = lowerPreamble.contains("微信支付账单明细")
        val hasAlipayMarker = lowerPreamble.contains("支付宝交易记录明细查询")
        val hasWechatColumns = headerText.contains("交易类型") ||
            headerText.contains("商品") || headerText.contains("支付方式")
        val wechatHeader = headerText.contains("交易时间") &&
            headerText.contains("金额(元)") && hasWechatColumns
        val firstNonEmpty = rows.indexOfFirst { it.cells.any { cell -> cell.isNotBlank() } }
        val standard = firstNonEmpty == headerIndex &&
            headerCells.getOrNull(columns.date) == "日期" &&
            headerCells.getOrNull(columns.amount) == "金额" &&
            headerCells.getOrNull(columns.direction) in setOf("类型", "收/支", "收支") &&
            headerCells.getOrNull(columns.category ?: -1) == "分类"

        val format = when {
            hasWechatMarker || wechatHeader -> ImportFormatKind.WECHAT
            hasAlipayMarker -> ImportFormatKind.ALIPAY
            standard -> ImportFormatKind.STANDARD
            sourceHint == "wechat" && columns.category == null -> ImportFormatKind.WECHAT
            sourceHint == "alipay" && columns.category == null -> ImportFormatKind.ALIPAY
            else -> ImportFormatKind.GENERIC
        }

        when (format) {
            ImportFormatKind.WECHAT, ImportFormatKind.ALIPAY -> Unit
            ImportFormatKind.STANDARD -> {
                if (columns.category == null) {
                    throw ImportFormatException(
                        "标准模板缺少「分类」列，无法导入。可使用 AI 解析列映射。"
                    )
                }
            }
            ImportFormatKind.GENERIC -> {
                if (columns.category == null) {
                    throw ImportFormatException(
                        "无法识别分类列。请使用微信/支付宝账单、小账本标准模板，或使用 AI 解析列映射。"
                    )
                }
                if (columns.account == null) {
                    throw ImportFormatException(
                        "无法识别账户列。通用表格需要「账户/支付方式」列，或使用标准模板；也可使用 AI 解析列映射。"
                    )
                }
            }
            ImportFormatKind.AI_OCR -> Unit
            ImportFormatKind.AI_TABLE -> Unit
        }
        return Header(headerIndex + 1, columns, format)
    }

    private fun columnMap(cells: List<String>): ColumnMap? {
        val headers = cells.map(::normalizeHeader)
        fun find(aliases: List<String>): Int? {
            for (alias in aliases) {
                val index = headers.indexOf(alias)
                if (index >= 0) return index
            }
            return null
        }

        val date = find(listOf("日期", "交易时间", "交易创建时间", "时间", "付款时间", "交易日期"))
            ?: return null
        val direction = find(listOf("收/支", "收、支", "收支", "收支类型", "资金流向", "方向", "类型"))
            ?: return null
        val amount = find(listOf("金额(元)", "金额", "数额", "交易金额", "金额元"))
            ?: return null
        val category = find(listOf("分类", "类别"))
        val account = find(listOf("账户", "支付方式", "付款方式", "收/付款方式"))
        val note = find(listOf("备注", "商品", "商品名称", "摘要", "交易对方"))
        return ColumnMap(date, direction, amount, category, account, note)
    }

    private fun mapRow(row: TableRow, header: Header, context: ImportContext): Mapped {
        val rawDate = cell(row, header.columns.date)
        val date = normalizeDate(rawDate)
        val rawDirection = cell(row, header.columns.direction).trim()
        val rawAmount = cell(row, header.columns.amount).trim()
        val rawCategory = header.columns.category?.let { cell(row, it).trim() }.orEmpty()
        val rawAccount = header.columns.account?.let { cell(row, it).trim() }.orEmpty()
        val note = header.columns.note?.let { cell(row, it).trim() }.orEmpty()

        if (rawAmount.isEmpty()) throw RowFailure(ImportFailureKind.FORMAT, "金额为空")
        val compactAmount = rawAmount.filterNot { it.isWhitespace() }
        val cents = parseYuanToCents(compactAmount)
            ?: throw RowFailure(
                ImportFailureKind.FORMAT,
                "金额格式错误（最多两位小数，不四舍五入）：$rawAmount"
            )
        if (cents == 0L) throw RowFailure(ImportFailureKind.FORMAT, "金额为 0，无法导入")
        if (cents == Long.MIN_VALUE) throw RowFailure(ImportFailureKind.FORMAT, "金额超出范围")
        val amount = if (cents < 0) -cents else cents

        val direction = parseDirection(rawDirection)
        if (direction == DirectionState.INVALID) {
            throw RowFailure(ImportFailureKind.FORMAT, "无法识别收/支：$rawDirection")
        }

        val accountResolution = resolveAccount(rawAccount, header.format, context)
            ?: throw RowFailure(ImportFailureKind.ACCOUNT, "账户「$rawAccount」未匹配本地账户")

        val kind = when {
            direction == DirectionState.EXPENSE -> if (cents < 0) "income" else "expense"
            direction == DirectionState.INCOME -> if (cents < 0) "expense" else "income"
            else -> null
        }

        if (kind == null) {
            val pending = PendingDirection(
                sourceRow = row.rowNumber,
                date = date,
                amount = amount,
                rawDirection = rawDirection.ifBlank { "空" },
                rawCategory = rawCategory,
                accountId = accountResolution.account.id,
                accountName = accountResolution.account.name,
                note = note,
                format = header.format
            )
            return Mapped.Pending(pending)
        }

        val category = resolveCategory(rawCategory, kind, header.format, context)
            ?: throw RowFailure(
                ImportFailureKind.CATEGORY,
                if (rawCategory.isBlank()) {
                    "该行缺少分类，且本地没有「其他」分类"
                } else {
                    "分类「$rawCategory」未匹配${kindLabel(kind)}分类"
                }
            )
        val candidate = ImportCandidate(
            sourceRow = row.rowNumber,
            date = date,
            kind = kind,
            amount = amount,
            categoryId = category.id,
            categoryName = category.name,
            accountId = accountResolution.account.id,
            accountName = accountResolution.account.name,
            note = note,
            suspectedDuplicate = false
        )
        return Mapped.Candidate(
            candidate,
            usedExternalAccountFallback = accountResolution.usedExternalFallback,
            usedOtherCategory = rawCategory.isBlank() &&
                (header.format == ImportFormatKind.WECHAT || header.format == ImportFormatKind.ALIPAY),
            usedDefaultAccount = accountResolution.usedDefault,
            defaultAccountName = accountResolution.account.name
        )
    }

    private data class AccountResolution(
        val account: ImportAccountRef,
        val usedExternalFallback: Boolean = false,
        val usedDefault: Boolean = false
    )

    private fun resolveAccount(
        raw: String,
        format: ImportFormatKind,
        context: ImportContext
    ): AccountResolution? {
        if (raw.isNotBlank()) {
            context.accounts.firstOrNull { sameName(it.name, raw) }?.let {
                return AccountResolution(it)
            }
        }
        if (format == ImportFormatKind.WECHAT || format == ImportFormatKind.ALIPAY) {
            val expectedName = if (format == ImportFormatKind.WECHAT) "微信" else "支付宝"
            val expectedType = if (format == ImportFormatKind.WECHAT) "wechat" else "alipay"
            val source = context.accounts.firstOrNull { sameName(it.name, expectedName) }
                ?: context.accounts.firstOrNull { it.type == expectedType }
            if (source != null) {
                return AccountResolution(source, usedExternalFallback = true)
            }
        }
        if (format == ImportFormatKind.STANDARD && raw.isBlank()) {
            val fallback = context.accounts.firstOrNull { it.id == context.defaultAccountId }
                ?: context.accounts.firstOrNull()
            if (fallback != null) return AccountResolution(fallback, usedDefault = true)
        }
        return null
    }

    private fun resolveCategory(
        raw: String,
        kind: String,
        format: ImportFormatKind,
        context: ImportContext
    ): ImportCategoryRef? {
        if (raw.isNotBlank()) {
            return context.categories.firstOrNull { it.kind == kind && sameName(it.name, raw) }
        }
        return if (format == ImportFormatKind.WECHAT || format == ImportFormatKind.ALIPAY) {
            otherCategory(context, kind)
        } else {
            null
        }
    }

    private fun otherCategory(context: ImportContext, kind: String): ImportCategoryRef? =
        context.categories.firstOrNull { it.kind == kind && it.name.trim() == "其他" }

    private fun parseDirection(raw: String): DirectionState {
        val value = raw.trim().lowercase(Locale.ROOT)
        return when (value) {
            "支出", "支", "expense" -> DirectionState.EXPENSE
            "收入", "收", "income" -> DirectionState.INCOME
            "", "不计收支", "其他", "未知", "-", "/" -> DirectionState.UNKNOWN
            else -> DirectionState.INVALID
        }
    }

    private fun normalizeDate(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) {
            throw RowFailure(ImportFailureKind.FORMAT, "日期为空")
        }
        if (text.matches(Regex("""\d+(?:\.\d+)?"""))) {
            throw RowFailure(
                ImportFailureKind.FORMAT,
                "日期列是数字，可能是 Excel 日期格式，请另存为 CSV 或改用 AI 解析"
            )
        }
        val timeSuffix = """(?:[ T](?:[01]?\d|2[0-3]):[0-5]\d(?::[0-5]\d(?:\.\d{1,9})?)?(?:Z|[+-]\d{2}:?\d{2})?)?"""
        val patterns = listOf(
            Regex("""^(\d{4})-(\d{1,2})-(\d{1,2})""" + timeSuffix + """\z"""),
            Regex("""^(\d{4})/(\d{1,2})/(\d{1,2})""" + timeSuffix + """\z"""),
            Regex("""^(\d{4})年(\d{1,2})月(\d{1,2})日""" + timeSuffix + """\z""")
        )
        val match = patterns.firstNotNullOfOrNull { it.find(text) }
            ?: throw RowFailure(ImportFailureKind.FORMAT, "日期格式无法识别：$text")
        val year = match.groupValues[1].toIntOrNull()
            ?: throw RowFailure(ImportFailureKind.FORMAT, "日期年份无效：$text")
        val month = match.groupValues[2].toIntOrNull()
            ?: throw RowFailure(ImportFailureKind.FORMAT, "日期月份无效：$text")
        val day = match.groupValues[3].toIntOrNull()
            ?: throw RowFailure(ImportFailureKind.FORMAT, "日期日无效：$text")
        val calendar = GregorianCalendar().apply {
            isLenient = false
            clear()
            set(year, month - 1, day)
        }
        try {
            calendar.time
        } catch (_: Exception) {
            throw RowFailure(ImportFailureKind.FORMAT, "日期不存在：$text")
        }
        return "%04d-%02d-%02d".format(year, month, day)
    }

    private fun cell(row: TableRow, column: Int): String = row.cells.getOrNull(column).orEmpty()

    private fun sameName(a: String, b: String): Boolean = a.trim() == b.trim()

    private fun normalizeHeader(raw: String): String = raw
        .replace("\uFEFF", "")
        .replace("\u00A0", "")
        .replace(" ", "")
        .replace("（", "(")
        .replace("）", ")")
        .trim()

    private fun kindLabel(kind: String): String = if (kind == "income") "收入" else "支出"
}
