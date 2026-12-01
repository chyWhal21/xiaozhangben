package com.xiaozhangben.ledger.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 把 AI 返回的 JSON 转成与本地导入完全相同的候选/失败结构。
 * 所有金额仍走字符串到分的整数解析，不经过 Double。
 */
object AiOcrParser {

    private val json = Json { ignoreUnknownKeys = true }

    fun parse(content: String, context: ImportContext): ImportResult {
        val root = try {
            json.parseToJsonElement(AiService.extractJson(content))
        } catch (e: Exception) {
            throw IllegalArgumentException("AI 返回内容无法解析：${e.message ?: "JSON 错误"}")
        }
        val array = when {
            root is JsonArray -> root
            root is JsonObject && root["transactions"] is JsonArray ->
                (root["transactions"] as JsonArray)
            else -> throw IllegalArgumentException("AI 返回缺少 transactions 数组")
        }
        if (array.isEmpty()) throw IllegalArgumentException("AI 没有识别到可导入的账单")
        val defaultAccount = context.accounts.firstOrNull { it.id == context.defaultAccountId }
            ?: context.accounts.firstOrNull()
            ?: throw IllegalArgumentException("本地没有可用账户，请先添加账户")
        val candidates = mutableListOf<ImportCandidate>()
        val failures = mutableListOf<ImportFailure>()
        var usedCategoryFallback = false
        var usedDefaultAccount = false
        var usedSuggestedAccount = false

        array.forEachIndexed { index, element ->
            val row = index + 1
            val obj = element as? JsonObject
            if (obj == null) {
                failures += ImportFailure(row, ImportFailureKind.FORMAT, "记录不是 JSON 对象")
                return@forEachIndexed
            }
            val dateRaw = obj.string("date")
            val date = BillImporter.normalizeDateOrNull(dateRaw)
            if (date == null) {
                failures += ImportFailure(
                    row, ImportFailureKind.FORMAT,
                    if (dateRaw.isBlank()) "AI 未返回日期" else "日期格式无法识别：$dateRaw"
                )
                return@forEachIndexed
            }
            val amountRaw = obj["amount"]?.let {
                (it as? JsonPrimitive)?.contentOrNull.orEmpty()
            }.orEmpty()
            val cents = parseYuanToCents(amountRaw)
            if (cents == null || cents <= 0L) {
                failures += ImportFailure(
                    row, ImportFailureKind.FORMAT,
                    if (amountRaw.isBlank()) "AI 未返回金额" else "金额格式不正确：$amountRaw"
                )
                return@forEachIndexed
            }
            val kind = when (obj.string("kind").trim().lowercase()) {
                "expense", "支出", "支" -> "expense"
                "income", "收入", "收" -> "income"
                else -> {
                    failures += ImportFailure(row, ImportFailureKind.FORMAT, "无法识别收支类型")
                    return@forEachIndexed
                }
            }
            val accountName = obj.string("account")
            val account = if (accountName.isNotBlank()) {
                context.accounts.firstOrNull { it.name.trim() == accountName.trim() }
                    ?: defaultAccount.also { usedDefaultAccount = true }
            } else {
                defaultAccount.also { usedDefaultAccount = true }
            }
            if (accountName.isNotBlank() && account.id != defaultAccount.id) usedSuggestedAccount = true

            val suggestedCategory = obj.string("suggestCategory")
            val category = if (suggestedCategory.isNotBlank()) {
                context.categories.firstOrNull {
                    it.kind == kind && it.name.trim() == suggestedCategory.trim()
                } ?: context.categories.firstOrNull {
                    it.kind == kind && it.name.trim() == "其他"
                }.also { if (it != null) usedCategoryFallback = true }
            } else {
                context.categories.firstOrNull {
                    it.kind == kind && it.name.trim() == "其他"
                }.also { if (it != null) usedCategoryFallback = true }
            }
            if (category == null) {
                failures += ImportFailure(
                    row, ImportFailureKind.CATEGORY,
                    "分类「${suggestedCategory.ifBlank { "未提供" }}」未匹配，且本地没有其他分类"
                )
                return@forEachIndexed
            }
            val note = obj.string("merchant").ifBlank { obj.string("note") }
            val duplicate = BillImporter.duplicateKey(
                date, cents, kind, account.id, "", note
            ) in context.existingDuplicateKeys
            candidates += ImportCandidate(
                sourceRow = row,
                date = date,
                kind = kind,
                amount = cents,
                categoryId = category.id,
                categoryName = category.name,
                accountId = account.id,
                accountName = account.name,
                note = note,
                suspectedDuplicate = duplicate
            )
        }
        val warnings = mutableListOf("AI 识别结果可能不准确，请逐条核对后再导入")
        if (usedDefaultAccount) {
            warnings += "部分记录使用默认账户「${defaultAccount.name}」，可在明细中逐条修改"
        }
        if (usedSuggestedAccount) warnings += "AI 返回的账户名已按本地账户匹配"
        if (usedCategoryFallback) warnings += "AI 建议分类未匹配时使用了「其他」，请核对"
        return ImportResult(
            fileName = "账单截图",
            format = ImportFormatKind.AI_OCR,
            warnings = warnings,
            candidates = candidates,
            failures = failures,
            pendingDirections = emptyList()
        )
    }

    private fun JsonObject.string(key: String): String {
        val value = this[key] as? JsonPrimitive ?: return ""
        return value.contentOrNull.orEmpty().trim()
    }
}
