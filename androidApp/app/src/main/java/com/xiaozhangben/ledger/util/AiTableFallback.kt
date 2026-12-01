package com.xiaozhangben.ledger.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

data class AiTablePayload(
    val table: ParsedTable,
    val previewText: String
)

data class AiColumnMapping(
    val headerRow: Int,
    val date: Int,
    val direction: Int,
    val amount: Int,
    val category: Int?,
    val note: Int?,
    val account: Int?
)

/**
 * 只为 AI 列映射准备表头 + 前 20 行，并在拿到列号后用本地严格导入器完成全部校验。
 * 上传片段每格限长，避免异常宽表把整个文件塞进请求。
 */
object AiTableFallback {

    private val json = Json { ignoreUnknownKeys = true }

    fun prepare(bytes: ByteArray, fileName: String): AiTablePayload? {
        val table = runCatching { TableParser.parse(bytes, fileName) }.getOrNull() ?: return null
        val rows = table.rows.filter { row -> row.cells.any { it.isNotBlank() } }
        if (rows.isEmpty()) return null
        val sample = rows.take(21)
        val preview = sample.joinToString("\n") { row ->
            row.cells.take(100).joinToString("\t") { cell ->
                cell.replace('\t', ' ').replace('\r', ' ').replace('\n', ' ').take(300)
            }
        }
        return AiTablePayload(table, preview)
    }

    fun buildResult(
        payload: AiTablePayload,
        mappingText: String,
        fileName: String,
        context: ImportContext
    ): ImportResult {
        val mapping = parseMapping(mappingText)
        val rows = payload.table.rows.filter { row -> row.cells.any { it.isNotBlank() } }
        if (mapping.headerRow !in 0 until minOf(21, rows.size)) {
            throw IllegalArgumentException("AI 返回的表头行号超出上传范围")
        }
        val defaultCategory = { kind: String ->
            context.categories.firstOrNull { it.kind == kind && it.name.trim() == "其他" }?.name.orEmpty()
        }
        val defaultAccountName = context.accounts.firstOrNull {
            it.id == context.defaultAccountId
        }?.name ?: context.accounts.firstOrNull()?.name.orEmpty()
        val columnCount = rows.drop(mapping.headerRow)
            .maxOfOrNull { it.cells.size } ?: 0
        for ((name, index) in listOf(
            "date" to mapping.date,
            "direction" to mapping.direction,
            "amount" to mapping.amount
        )) {
            if (index !in 0 until maxOf(columnCount, 1)) {
                throw IllegalArgumentException("AI 列映射的 $name 列超出表格范围")
            }
        }

        val csv = StringBuilder()
        csv.append("日期,类型,金额,分类,备注,账户\n")
        for (row in rows.drop(mapping.headerRow + 1)) {
            val date = row.cells.getOrNull(mapping.date).orEmpty()
            val direction = row.cells.getOrNull(mapping.direction).orEmpty()
            val amount = row.cells.getOrNull(mapping.amount).orEmpty()
            if (date.isBlank() && direction.isBlank() && amount.isBlank()) continue
            var kind = "expense"
            if (direction.contains("收入") || direction.equals("收", true) ||
                direction.equals("income", true)
            ) kind = "income"
            val category = mapping.category?.let { row.cells.getOrNull(it).orEmpty() }
                ?.ifBlank { defaultCategory(kind) }
                ?: defaultCategory(kind)
            val note = mapping.note?.let { row.cells.getOrNull(it).orEmpty() }.orEmpty()
            val account = mapping.account?.let { row.cells.getOrNull(it).orEmpty() }
                ?.ifBlank { defaultAccountName }
                ?: defaultAccountName
            csv.append(csvCell(date)).append(',')
                .append(csvCell(direction)).append(',')
                .append(csvCell(amount)).append(',')
                .append(csvCell(category)).append(',')
                .append(csvCell(note)).append(',')
                .append(csvCell(account)).append('\n')
        }
        val parsed = BillImporter.parse(
            bytes = csv.toString().toByteArray(Charsets.UTF_8),
            fileName = "AI映射_$fileName",
            sourceHint = "generic",
            context = context
        )
        return parsed.copy(
            fileName = fileName,
            format = ImportFormatKind.AI_TABLE,
            warnings = parsed.warnings + "AI 仅用于列映射，已按本地规则重新校验；请核对后再导入"
        )
    }

    fun parseMapping(text: String): AiColumnMapping {
        val jsonText = AiService.extractJson(text)
        val root = try {
            json.parseToJsonElement(jsonText) as? JsonObject
                ?: throw IllegalArgumentException("映射不是 JSON 对象")
        } catch (e: IllegalArgumentException) {
            throw e
        } catch (e: Exception) {
            throw IllegalArgumentException("AI 列映射无法解析", e)
        }
        fun int(key: String): Int? {
            val value = root[key] as? JsonPrimitive ?: return null
            return value.contentOrNull?.trim()?.toIntOrNull()
        }
        val header = int("headerRow") ?: 0
        val date = int("date")
            ?: throw IllegalArgumentException("AI 未返回日期列")
        val direction = int("direction")
            ?: throw IllegalArgumentException("AI 未返回收支列")
        val amount = int("amount")
            ?: throw IllegalArgumentException("AI 未返回金额列")
        return AiColumnMapping(
            headerRow = header,
            date = date,
            direction = direction,
            amount = amount,
            category = int("category"),
            note = int("note"),
            account = int("account")
        )
    }

    private fun csvCell(value: String): String = "\"" + value.replace("\"", "\"\"") + "\""
}
