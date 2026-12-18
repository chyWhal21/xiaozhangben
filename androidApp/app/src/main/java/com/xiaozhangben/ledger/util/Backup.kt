package com.xiaozhangben.ledger.util

import android.util.Log
import com.xiaozhangben.ledger.data.Account
import com.xiaozhangben.ledger.data.AutoBackupRow
import com.xiaozhangben.ledger.data.Category
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.LedgerBook
import com.xiaozhangben.ledger.data.Transaction
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/*
 * 备份 / 合并导入 / 校验 / 自动备份。
 * 与网页版 js/backup.js 的导出格式、合并规则、校验和算法完全一致。
 */
object Backup {

    const val SCHEMA_VERSION = 2
    const val APP_TAG = "xiaozhangben"
    const val MAX_AUTO_BACKUPS = 5

    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    @Serializable
    data class DataPayload(
        val accounts: List<Account>,
        val categories: List<Category>,
        val transactions: List<Transaction>,
        val books: List<LedgerBook> = emptyList(),
        /** v6.0.2 可选字段：settings.quickTemplates 的 JSON；旧备份缺失时为 null。 */
        val quickTemplates: JsonElement? = null,
        /** v6.0.2 可选字段：settings.recurringRules 的 JSON；旧备份缺失时为 null。 */
        val recurringRules: JsonElement? = null
    )

    @Serializable
    data class BackupPlain(
        val app: String,
        val format: String,
        val schemaVersion: Int,
        val exportedAt: String,
        val deviceId: String,
        val checksum: String,
        val data: JsonElement
    )

    @Serializable
    data class CryptoPayload(val salt: String, val iv: String, val data: String)

    @Serializable
    data class BackupEncrypted(
        val app: String,
        val format: String,
        val schemaVersion: Int,
        val exportedAt: String,
        val deviceId: String,
        val crypto: CryptoPayload
    )

    sealed class Parsed {
        abstract val meta: JsonObject

        data class Plain(override val meta: JsonObject, val data: JsonElement, val checksum: String) : Parsed()
        data class Encrypted(override val meta: JsonObject, val crypto: CryptoPayload) : Parsed()
    }

    /* ---------- 导出 ---------- */

    fun dataJson(): String {
        val templates = Ledger.quickTemplatesSettingJson()?.let {
            runCatching { Json.parseToJsonElement(it) }.getOrNull()
        }
        val rules = Ledger.recurringRulesSettingJson()?.let {
            runCatching { Json.parseToJsonElement(it) }.getOrNull()
        }
        return json.encodeToString(
            DataPayload.serializer(),
            DataPayload(
                Ledger.accounts, Ledger.categories, Ledger.transactions, Ledger.books,
                quickTemplates = templates, recurringRules = rules
            )
        )
    }

    fun checksumOf(dataJson: String): String = Crypto.sha256Hex(dataJson)

    fun buildExport(password: String): String {
        val exportedAt = nowIso()
        val deviceId = Ledger.deviceId()
        val dataStr = dataJson()
        val checksum = checksumOf(dataStr)
        val dataEl = Json.parseToJsonElement(dataStr)

        if (password.isNotEmpty()) {
            val inner = buildJsonObject {
                put("data", dataEl)
                put("checksum", checksum)
            }
            val enc = Crypto.encryptJson(inner.toString(), password)
            val payload = BackupEncrypted(
                APP_TAG, "encrypted", SCHEMA_VERSION, exportedAt, deviceId,
                CryptoPayload(enc.salt, enc.iv, enc.data)
            )
            return json.encodeToString(BackupEncrypted.serializer(), payload)
        }

        val payload = BackupPlain(APP_TAG, "plain", SCHEMA_VERSION, exportedAt, deviceId, checksum, dataEl)
        return json.encodeToString(BackupPlain.serializer(), payload)
    }

    /* ---------- 解析 / 解锁 ---------- */

    fun parseBackupText(text: String): Parsed {
        val root = try {
            json.parseToJsonElement(text).jsonObject
        } catch (e: Exception) {
            throw IllegalArgumentException("文件不是有效的 JSON，请确认选对了备份文件")
        }
        if (root["app"]?.jsonPrimitive?.contentOrNull != APP_TAG) {
            throw IllegalArgumentException("这不是「小账本」的备份文件")
        }
        val schema = root["schemaVersion"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 1
        if (schema > SCHEMA_VERSION) {
            throw IllegalArgumentException("备份文件版本比当前 App 新，请先升级 App 再导入")
        }
        return when (root["format"]?.jsonPrimitive?.contentOrNull ?: "") {
            "encrypted" -> {
                val c = root["crypto"]?.jsonObject ?: throw IllegalArgumentException("备份文件内容不完整")
                Parsed.Encrypted(
                    root,
                    CryptoPayload(
                        c["salt"]?.jsonPrimitive?.contentOrNull ?: "",
                        c["iv"]?.jsonPrimitive?.contentOrNull ?: "",
                        c["data"]?.jsonPrimitive?.contentOrNull ?: ""
                    )
                )
            }
            "plain" -> {
                val data = root["data"] ?: throw IllegalArgumentException("备份文件内容不完整")
                Parsed.Plain(root, data, root["checksum"]?.jsonPrimitive?.contentOrNull ?: "")
            }
            else -> throw IllegalArgumentException("无法识别的备份格式")
        }
    }

    /* 解密后返回 (data, checksum)；密码错误抛异常 */
    fun unlock(parsed: Parsed.Encrypted, password: String): Pair<JsonElement, String> {
        val payload = Crypto.EncryptedPayload(parsed.crypto.salt, parsed.crypto.iv, parsed.crypto.data)
        val plain = Crypto.decryptJson(payload, password)
        val obj = json.parseToJsonElement(plain).jsonObject
        val data = obj["data"] ?: throw IllegalArgumentException("备份文件内容不完整")
        val checksum = obj["checksum"]?.jsonPrimitive?.contentOrNull ?: ""
        return data to checksum
    }

    /* 按备份文件中 data 的原样字节重新序列化，用于校验和比对 */
    fun canonicalDataString(data: JsonElement): String =
        json.encodeToString(JsonElement.serializer(), data)

    /* ---------- 合并 / 覆盖计划 ---------- */

    data class PlanCounts(val added: Int, val updated: Int, val skipped: Int, val removed: Int)

    /** 同名但不同 ID 的账本冲突；调用方可收集后一次性弹窗确认。 */
    data class BookNameConflict(
        val incomingBookId: String,
        val localBookId: String,
        val incomingName: String,
        val localName: String
    )

    data class AccountBalanceConflict(
        val localAccountId: String,
        val incomingAccountId: String,
        val accountName: String,
        val localInitial: Long,
        val incomingInitial: Long
    )

    data class Plan(
        val addedAccounts: List<Account> = emptyList(),
        val updatedAccounts: List<Account> = emptyList(),
        val addedCategories: List<Category> = emptyList(),
        val updatedCategories: List<Category> = emptyList(),
        val addedTxs: List<Transaction> = emptyList(),
        val updatedTxs: List<Transaction> = emptyList(),
        val addedBooks: List<LedgerBook> = emptyList(),
        val updatedBooks: List<LedgerBook> = emptyList(),
        val bookNameConflicts: List<BookNameConflict> = emptyList(),
        val accountBalanceConflicts: List<AccountBalanceConflict> = emptyList(),
        val skipped: Int = 0,
        val removed: Int = 0,
        val quickTemplates: JsonElement? = null,
        val recurringRules: JsonElement? = null
    ) {
        fun counts(): PlanCounts = PlanCounts(
            addedAccounts.size + addedCategories.size + addedTxs.size + addedBooks.size,
            updatedAccounts.size + updatedCategories.size + updatedTxs.size + updatedBooks.size,
            skipped,
            removed
        )
    }

    private fun incomingData(data: JsonElement): DataPayload =
        json.decodeFromJsonElement(DataPayload.serializer(), data)

    private fun safeTargetBookId(targetBookId: String): String =
        targetBookId.takeIf { it.isNotBlank() }
            ?: Ledger.defaultBook()?.id?.takeIf { it.isNotBlank() }
            ?: "book_default"

    private fun validateIncomingBookIds(books: List<LedgerBook>) {
        val ids = HashSet<String>()
        for (book in books) {
            if (!ids.add(book.id)) {
                // 重复 ID 无法确定流水究竟属于哪一本，拒绝比静默覆盖更安全。
                throw IllegalArgumentException("备份中的账本 ID 重复，无法安全恢复")
            }
        }
    }

    private fun uniqueBookName(requestedName: String, usedNames: Set<String>): String {
        val base = requestedName.trim().ifEmpty { "未命名账本" }
        if (base !in usedNames) return base
        var suffix = 2
        while ("$base($suffix)" in usedNames) suffix++
        return "$base($suffix)"
    }

    /**
     * 新设备的种子账户时间比旧备份更新，但它并不代表用户修改。
     * 只有仍是默认名称/类型、余额为零、时间未变且没有流水引用时才允许备份替换。
     */
    private fun isPristineSeedAccount(account: Account): Boolean {
        val expected = when (account.id) {
            "acc_cash" -> "现金" to "cash"
            "acc_wechat" -> "微信" to "wechat"
            "acc_alipay" -> "支付宝" to "alipay"
            "acc_card" -> "储蓄卡" to "card"
            else -> return false
        }
        return account.name == expected.first &&
            account.type == expected.second &&
            account.initBalance == 0L &&
            account.createdAt == account.updatedAt &&
            Ledger.transactions.none {
                it.fromAccountId == account.id || it.toAccountId == account.id
            }
    }

    private fun validateV2TransactionBooks(
        transactions: List<Transaction>,
        bookIdMap: Map<String, String>
    ) {
        val invalid = transactions.firstOrNull { it.ledgerId !in bookIdMap } ?: return
        throw IllegalArgumentException(
            "流水 ${invalid.id} 引用了备份中不存在的账本 ${invalid.ledgerId}，无法安全恢复"
        )
    }

    /* 合并：只补新的、更新更晚的，绝不删除本地。
     * 账户/分类沿用同名同类型映射；账本则必须按 ID 匹配，不能按名称静默合并。 */
    fun planMerge(
        data: JsonElement,
        targetBookId: String = Ledger.defaultBook()?.id ?: "book_default",
        mergeSameNameBookIds: Set<String> = emptySet(),
        useBackupBalanceAccountIds: Set<String> = emptySet()
    ): Plan {
        val inc = incomingData(data)
        validateIncomingBookIds(inc.books)
        val targetId = safeTargetBookId(targetBookId)
        val isV1 = inc.books.isEmpty()
        if (isV1 && Ledger.bookById(targetId) == null) {
            throw IllegalArgumentException("目标账本不存在，请重新选择后再导入")
        }
        val localAcc = Ledger.accounts.associateBy { it.id }
        val localCat = Ledger.categories.associateBy { it.id }
        val localTx = Ledger.transactions.associateBy { it.id }
        val localBook = Ledger.books.associateBy { it.id }
        var skipped = 0

        // v2：同 ID 直接映射；同名不同 ID 未经明确批准时，保留不同 ID 并新建唯一名称。
        val bookIdMap = mutableMapOf<String, String>()
        val bAdd = mutableListOf<LedgerBook>()
        val bUpd = mutableListOf<LedgerBook>()
        val conflicts = mutableListOf<BookNameConflict>()
        val localBookByName = Ledger.books.associateBy { it.name.trim() }
        val usedBookNames = Ledger.books.mapTo(HashSet()) { it.name.trim() }
        if (!isV1) {
            for (item in inc.books) {
                val sourceId = item.id
                val ex = if (sourceId.isNotBlank()) localBook[sourceId] else null
                if (ex != null) {
                    bookIdMap[sourceId] = ex.id
                    if (item.updatedAt > ex.updatedAt) {
                        // 合并绝不借备份改变本地默认账本。
                        bUpd.add(item.copy(isDefault = ex.isDefault))
                        usedBookNames.add(item.name.trim())
                    } else {
                        skipped++
                    }
                    continue
                }

                val sameName = localBookByName[item.name.trim()]
                if (sameName != null) {
                    conflicts.add(
                        BookNameConflict(
                            incomingBookId = sourceId,
                            localBookId = sameName.id,
                            incomingName = item.name,
                            localName = sameName.name
                        )
                    )
                }
                if (sameName != null && sourceId in mergeSameNameBookIds && sameName.id.isNotBlank()) {
                    // 只有调用方把 incoming ID 放进批准集，才把两个 ID 合并。
                    bookIdMap[sourceId] = sameName.id
                    if (item.updatedAt > sameName.updatedAt) {
                        bUpd.add(item.copy(id = sameName.id, isDefault = sameName.isDefault))
                    } else {
                        skipped++
                    }
                } else {
                    val newId = sourceId.ifBlank { uuid() }
                    val newName = uniqueBookName(item.name, usedBookNames)
                    bookIdMap[sourceId] = newId
                    bAdd.add(item.copy(id = newId, name = newName, isDefault = false))
                    usedBookNames.add(newName)
                }
            }
        }
        if (!isV1) validateV2TransactionBooks(inc.transactions, bookIdMap)

        // 同名同类型 → 本地 ID 的映射表
        val accIdMap = mutableMapOf<String, String>()
        val catIdMap = mutableMapOf<String, String>()
        val localAccByKey = Ledger.accounts.associateBy { it.name.trim() to it.type }
        val localCatByKey = Ledger.categories.associateBy { it.name.trim() to it.kind }

        val aAdd = mutableListOf<Account>()
        val aUpd = mutableListOf<Account>()
        val balanceConflicts = mutableListOf<AccountBalanceConflict>()

        fun recordBalanceConflict(local: Account, incoming: Account) {
            balanceConflicts += AccountBalanceConflict(
                localAccountId = local.id,
                incomingAccountId = incoming.id,
                accountName = local.name,
                localInitial = local.initBalance,
                incomingInitial = incoming.initBalance
            )
        }

        for (item in inc.accounts) {
            val ex = localAcc[item.id]
            when {
                ex != null -> {
                    when {
                        item == ex -> skipped++
                        isPristineSeedAccount(ex) -> aUpd.add(item)
                        item.initBalance != ex.initBalance -> {
                            recordBalanceConflict(ex, item)
                            val useBackup = ex.id in useBackupBalanceAccountIds
                            when {
                                // 选择备份且备份其它字段也更新时，可直接采用完整账户。
                                useBackup && item.updatedAt > ex.updatedAt -> aUpd.add(item)
                                // 备份较旧但用户明确选择其余额，只改初始金额，不回退其它字段。
                                useBackup -> aUpd.add(
                                    ex.copy(initBalance = item.initBalance, updatedAt = nowIso())
                                )
                                // 默认保留本机初始金额；其它较新的账户资料仍可更新。
                                item.updatedAt > ex.updatedAt -> aUpd.add(item.copy(initBalance = ex.initBalance))
                                else -> skipped++
                            }
                        }
                        item.updatedAt > ex.updatedAt -> aUpd.add(item)
                        else -> skipped++
                    }
                }
                else -> {
                    val sameName = localAccByKey[item.name.trim() to item.type]
                    if (sameName != null) {
                        accIdMap[item.id] = sameName.id
                        when {
                            isPristineSeedAccount(sameName) -> {
                                // 老备份可能使用不同 ID；保留本机固定 ID，恢复其余账户字段。
                                aUpd.add(item.copy(id = sameName.id))
                            }
                            item.initBalance != sameName.initBalance -> {
                                recordBalanceConflict(sameName, item)
                                if (sameName.id in useBackupBalanceAccountIds) {
                                    aUpd.add(sameName.copy(initBalance = item.initBalance, updatedAt = nowIso()))
                                } else {
                                    skipped++
                                }
                            }
                            else -> skipped++
                        }
                    } else {
                        aAdd.add(item)
                    }
                }
            }
        }

        val cAdd = mutableListOf<Category>()
        val cUpd = mutableListOf<Category>()
        for (item in inc.categories) {
            val ex = localCat[item.id]
            when {
                ex != null -> {
                    if (item.updatedAt > ex.updatedAt) cUpd.add(item) else skipped++
                }
                else -> {
                    val sameName = localCatByKey[item.name.trim() to item.kind]
                    if (sameName != null) {
                        catIdMap[item.id] = sameName.id
                        skipped++
                    } else {
                        cAdd.add(item)
                    }
                }
            }
        }

        // 流水：账户、分类、账本引用必须一起改写，再按流水 ID 比对。
        fun remap(t: Transaction): Transaction = t.copy(
            categoryId = catIdMap[t.categoryId] ?: t.categoryId,
            fromAccountId = accIdMap[t.fromAccountId] ?: t.fromAccountId,
            toAccountId = accIdMap[t.toAccountId] ?: t.toAccountId,
            ledgerId = if (isV1) targetId else bookIdMap.getValue(t.ledgerId)
        )

        val tAdd = mutableListOf<Transaction>()
        val tUpd = mutableListOf<Transaction>()
        for (item in inc.transactions) {
            val fixed = remap(item)
            val ex = localTx[item.id]
            when {
                ex == null -> tAdd.add(fixed)
                item.updatedAt > ex.updatedAt -> tUpd.add(fixed)
                else -> skipped++
            }
        }

        return Plan(
            addedAccounts = aAdd,
            updatedAccounts = aUpd,
            addedCategories = cAdd,
            updatedCategories = cUpd,
            addedTxs = tAdd,
            updatedTxs = tUpd,
            addedBooks = bAdd,
            updatedBooks = bUpd,
            bookNameConflicts = conflicts,
            accountBalanceConflicts = balanceConflicts,
            skipped = skipped,
            quickTemplates = inc.quickTemplates,
            recurringRules = inc.recurringRules
        )
    }

    /* 覆盖：以备份为准，本地多余的删除。覆盖按 ID 原样恢复账本，不做同名合并。 */
    fun planOverwrite(
        data: JsonElement,
        targetBookId: String = Ledger.defaultBook()?.id ?: "book_default"
    ): Plan {
        val inc = incomingData(data)
        validateIncomingBookIds(inc.books)
        val targetId = safeTargetBookId(targetBookId)
        val isV1 = inc.books.isEmpty()
        val localAcc = Ledger.accounts.associateBy { it.id }
        val localCat = Ledger.categories.associateBy { it.id }
        val localTx = Ledger.transactions.associateBy { it.id }
        val localBook = Ledger.books.associateBy { it.id }

        val bookIdMap = mutableMapOf<String, String>()
        val bAdd = mutableListOf<LedgerBook>()
        val bUpd = mutableListOf<LedgerBook>()

        if (isV1) {
            // v1 没有账本数组。覆盖清库后仍须写回一个默认账本，且所有流水归入它。
            val restored = Ledger.bookById(targetId)?.copy(isDefault = true) ?: run {
                val now = nowIso()
                LedgerBook(
                    id = targetId,
                    name = "日常账本",
                    isDefault = true,
                    sort = 0,
                    createdAt = now,
                    updatedAt = now
                )
            }
            if (localBook.containsKey(restored.id)) bUpd.add(restored) else bAdd.add(restored)
        } else {
            // 先修复空 ID 并建立源 ID → 恢复 ID 映射，再统一收敛为恰好一个默认账本。
            val normalized = inc.books.map { item ->
                val restoredId = item.id.ifBlank { uuid() }
                bookIdMap[item.id] = restoredId
                item to item.copy(id = restoredId, isDefault = false)
            }
            val defaultId = normalized.firstOrNull { it.first.isDefault }?.second?.id
                ?: normalized.firstOrNull { it.second.id == "book_default" }?.second?.id
                ?: normalized.first().second.id
            for ((_, book) in normalized) {
                val restored = book.copy(isDefault = book.id == defaultId)
                if (localBook.containsKey(restored.id)) bUpd.add(restored) else bAdd.add(restored)
            }
        }
        if (!isV1) validateV2TransactionBooks(inc.transactions, bookIdMap)

        val aAdd = mutableListOf<Account>()
        val aUpd = mutableListOf<Account>()
        for (item in inc.accounts) {
            if (localAcc.containsKey(item.id)) aUpd.add(item) else aAdd.add(item)
        }
        val cAdd = mutableListOf<Category>()
        val cUpd = mutableListOf<Category>()
        for (item in inc.categories) {
            if (localCat.containsKey(item.id)) cUpd.add(item) else cAdd.add(item)
        }
        val tAdd = mutableListOf<Transaction>()
        val tUpd = mutableListOf<Transaction>()
        for (item in inc.transactions) {
            val restored = item.copy(
                ledgerId = if (isV1) targetId else bookIdMap.getValue(item.ledgerId)
            )
            if (localTx.containsKey(item.id)) tUpd.add(restored) else tAdd.add(restored)
        }

        val incAccIds = inc.accounts.map { it.id }.toSet()
        val incCatIds = inc.categories.map { it.id }.toSet()
        val incTxIds = inc.transactions.map { it.id }.toSet()
        val restoredBookIds = (bAdd + bUpd).mapTo(HashSet()) { it.id }
        val removed = (localAcc.keys - incAccIds).size +
            (localCat.keys - incCatIds).size +
            (localTx.keys - incTxIds).size +
            (localBook.keys - restoredBookIds).size

        return Plan(
            addedAccounts = aAdd,
            updatedAccounts = aUpd,
            addedCategories = cAdd,
            updatedCategories = cUpd,
            addedTxs = tAdd,
            updatedTxs = tUpd,
            addedBooks = bAdd,
            updatedBooks = bUpd,
            removed = removed,
            quickTemplates = inc.quickTemplates,
            recurringRules = inc.recurringRules
        )
    }

    /* ---------- 执行 ---------- */

    fun applyPlan(plan: Plan, mode: String, meta: JsonObject?) {
        Ledger.transaction {
            if (mode == "overwrite") Ledger.clearData()
            Ledger.putBooks(plan.addedBooks + plan.updatedBooks)
            Ledger.putAccounts(plan.addedAccounts + plan.updatedAccounts)
            Ledger.putCategories(plan.addedCategories + plan.updatedCategories)
            Ledger.putTransactions(plan.addedTxs + plan.updatedTxs)
            applyBackupSettings(plan, mode)

            val c = plan.counts()
            Ledger.addSyncHistory(
                direction = "import",
                mode = mode,
                added = c.added,
                updated = c.updated,
                skipped = if (mode == "merge") c.skipped else 0,
                removed = if (mode == "overwrite") c.removed else 0,
                deviceId = meta?.get("deviceId")?.jsonPrimitive?.contentOrNull ?: "",
                exportedAt = meta?.get("exportedAt")?.jsonPrimitive?.contentOrNull ?: ""
            )
        }
        // 提交后才刷新内存；若写表或记历史失败，事务回滚且旧缓存从未被改动。
        Ledger.reload()
        if (mode == "overwrite" && Ledger.currentBookId.isNotEmpty() &&
            Ledger.bookById(Ledger.currentBookId) == null
        ) {
            // 当前账本被覆盖删除时，不能留下指向不存在账本的筛选条件。
            Ledger.currentBookId = Ledger.defaultBook()?.id ?: ""
        }
        autoBackup()
    }

    /**
     * 可选设置字段：
     * - 覆盖恢复：备份带字段时替换为备份值；旧备份没有字段时保留本机设置，不擅自清空。
     * - 合并：只补本机没有的模板类型 / 规则 ID，不覆盖本机已有内容。
     */
    private fun applyBackupSettings(plan: Plan, mode: String) {
        if (mode == "overwrite") {
            plan.quickTemplates?.let { value ->
                if (value !is JsonObject) throw IllegalArgumentException("备份中的快捷模板格式不正确")
                Ledger.putSetting("quickTemplates", value.toString())
            }
            plan.recurringRules?.let { value ->
                if (value !is JsonArray) throw IllegalArgumentException("备份中的自动记账规则格式不正确")
                Ledger.putSetting("recurringRules", value.toString())
            }
            return
        }
        plan.quickTemplates?.let { incoming ->
            if (incoming !is JsonObject) return@let
            val localRaw = Ledger.quickTemplatesSettingJson()
            val local = localRaw?.let {
                runCatching { Json.parseToJsonElement(it) as? JsonObject }.getOrNull()
            }
            if (local == null) {
                Ledger.putSetting("quickTemplates", incoming.toString())
            } else {
                val merged = local.toMutableMap()
                var changed = false
                for ((kind, value) in incoming) {
                    if (kind !in merged && value is JsonArray) {
                        merged[kind] = value
                        changed = true
                    }
                }
                if (changed) Ledger.putSetting("quickTemplates", JsonObject(merged).toString())
            }
        }
        plan.recurringRules?.let { incoming ->
            if (incoming !is JsonArray) return@let
            val localRaw = Ledger.recurringRulesSettingJson()
            val local = localRaw?.let {
                runCatching { Json.parseToJsonElement(it) as? JsonArray }.getOrNull()
            } ?: JsonArray(emptyList())
            val localIds = local.mapNotNull {
                ((it as? JsonObject)?.get("id") as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
            }.toSet()
            val added = incoming.filterIsInstance<JsonObject>().filter { obj ->
                val id = (obj["id"] as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                !id.isNullOrBlank() && id !in localIds
            }
            if (added.isNotEmpty() || localRaw == null) {
                Ledger.putSetting("recurringRules", JsonArray(local + added).toString())
            }
        }
    }

    /* ---------- 自动备份（保留最近 5 份） ---------- */

    fun autoBackup(): Boolean {
        return try {
            val dataStr = dataJson()
            Ledger.putAutoBackup(AutoBackupRow(uuid(), nowIso(), checksumOf(dataStr), dataStr))
            val all = Ledger.listAutoBackups()
            if (all.size > MAX_AUTO_BACKUPS) {
                Ledger.deleteAutoBackups(all.drop(MAX_AUTO_BACKUPS).map { it.id })
            }
            true
        } catch (e: Exception) {
            Log.w("Backup", "autoBackup failed", e)
            false
        }
    }

    fun restoreAutoBackup(id: String): Boolean {
        val row = Ledger.getAutoBackup(id) ?: return false
        // 校验必须先于解析、规划和清库；损坏的自动备份不得改动当前数据。
        if (checksumOf(row.data) != row.checksum) {
            throw IllegalArgumentException("自动备份校验失败，文件可能已损坏，已取消恢复")
        }
        val data = try {
            Json.parseToJsonElement(row.data)
        } catch (e: Exception) {
            throw IllegalArgumentException("自动备份内容已损坏，已取消恢复", e)
        }
        applyPlan(
            planOverwrite(data, Ledger.defaultBook()?.id ?: "book_default"),
            "overwrite",
            null
        )
        return true
    }
}
