package acceptance

import com.xiaozhangben.ledger.data.*
import com.xiaozhangben.ledger.util.Backup
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import kotlin.system.exitProcess

private val json = Json { encodeDefaults = true }
private var passed = 0
private const val NOW = "2026-12-01T00:00:00.000Z"

private fun check(value: Boolean, name: String) {
    if (!value) throw AssertionError(name)
    passed++
    println("[通过] $name")
}

private fun account(id: String = "acc_cash", name: String = "现金") =
    Account(id, name, "cash", 0, 0, NOW, NOW)
private fun category() = Category("cat_expense_0", "餐饮", "🍜", "expense", true, 0, NOW, NOW)
private fun book(id: String, name: String, default: Boolean = false, sort: Int = 0) =
    LedgerBook(id, name, default, sort, NOW, NOW)
private fun tx(id: String = "t1", bookId: String = "book_default", amount: Long = 123456) =
    Transaction(id, "expense", amount, "cat_expense_0", "acc_cash", "", "2026-12-01", "测试", NOW, NOW, bookId)
private fun element(payload: Backup.DataPayload): JsonElement =
    json.parseToJsonElement(json.encodeToString(Backup.DataPayload.serializer(), payload))

private fun reset() {
    Ledger.accounts = listOf(account())
    Ledger.categories = listOf(category())
    Ledger.books = listOf(book("book_default", "日常账本", true))
    Ledger.transactions = listOf(tx())
    Ledger.currentBookId = "book_default"
    Ledger.history.clear()
    Ledger.failSyncHistory = false
}

private fun legacyData(): JsonElement {
    val current = json.parseToJsonElement(Backup.dataJson()).jsonObject.toMutableMap()
    current.remove("books")
    val oldTxs = JsonArray((current["transactions"] as JsonArray).map { item ->
        JsonObject(item.jsonObject.toMutableMap().apply { remove("ledgerId"); remove("sort") })
    })
    current["transactions"] = oldTxs
    return JsonObject(current)
}

fun main() {
    reset()

    // 真实 buildExport/parse/unlock 路径。
    val plainText = Backup.buildExport("")
    val plain = Backup.parseBackupText(plainText) as Backup.Parsed.Plain
    check(plain.meta["schemaVersion"]?.jsonPrimitive?.int == 2, "明文导出 schemaVersion=2")
    check(plain.data.jsonObject["books"] is JsonArray, "明文导出包含 books")
    check(Backup.checksumOf(Backup.canonicalDataString(plain.data)) == plain.checksum, "明文校验和一致")
    val encryptedText = Backup.buildExport("secret")
    val encrypted = Backup.parseBackupText(encryptedText) as Backup.Parsed.Encrypted
    check(encrypted.meta["schemaVersion"]?.jsonPrimitive?.int == 2, "加密导出 schemaVersion=2")
    val unlocked = Backup.unlock(encrypted, "secret")
    check(Backup.checksumOf(Backup.canonicalDataString(unlocked.first)) == unlocked.second, "加密备份解锁后校验和一致")
    val beforeWrongPassword = Backup.dataJson()
    check(runCatching { Backup.unlock(encrypted, "wrong") }.isFailure, "错误密码被拒绝")
    check(Backup.dataJson() == beforeWrongPassword, "错误密码不修改当前数据")

    // v1 缺 books、ledgerId、sort 仍能进入真实计划函数。
    val v1 = legacyData()
    val v1Merge = Backup.planMerge(v1, "book_default")
    check(v1Merge.addedBooks.isEmpty(), "v1 合并不凭空增加账本")
    check(v1Merge.addedTxs.isEmpty() && v1Merge.updatedTxs.isEmpty(), "相同 ID/时间的 v1 流水被幂等跳过")
    val v1Other = JsonObject(v1.jsonObject.toMutableMap().apply {
        this["transactions"] = JsonArray(listOf(JsonObject(tx("legacy-new").let {
            json.parseToJsonElement(json.encodeToString(it)).jsonObject.toMutableMap().apply {
                remove("ledgerId"); remove("sort")
            }
        })))
    })
    val v1NewPlan = Backup.planMerge(v1Other, "book_default")
    check(v1NewPlan.addedTxs.single().ledgerId == "book_default", "v1 新流水归入指定账本")
    check(v1NewPlan.addedTxs.single().sort == 0, "v1 新流水 sort 默认 0")
    val v1Overwrite = Backup.planOverwrite(v1Other, "book_default")
    check((v1Overwrite.addedBooks + v1Overwrite.updatedBooks).single().isDefault, "v1 覆盖恢复保留一个默认账本")
    check(v1Overwrite.counts().removed == 1, "覆盖删除计数包含被替换的旧流水")

    // v2 同 ID 幂等；同名不同 ID 默认新建，明确批准后才合并。
    val sameV2 = json.parseToJsonElement(Backup.dataJson())
    val idempotent = Backup.planMerge(sameV2)
    check(idempotent.addedBooks.isEmpty() && idempotent.updatedBooks.isEmpty(), "v2 同 ID 账本服从不重复新增")
    check(idempotent.addedTxs.isEmpty() && idempotent.updatedTxs.isEmpty(), "v2 同 ID 流水服从幂等合并")

    Ledger.books = listOf(book("book_default", "日常账本", true), book("local-trip", "旅游账本", false, 1))
    val conflictPayload = Backup.DataPayload(
        accounts = listOf(account()), categories = listOf(category()),
        transactions = listOf(tx("remote-tx", "remote-trip")),
        books = listOf(book("remote-trip", "旅游账本"))
    )
    val conflictData = element(conflictPayload)
    val safePlan = Backup.planMerge(conflictData)
    check(safePlan.bookNameConflicts.single().incomingBookId == "remote-trip", "同名不同 ID 冲突被显式记录")
    check(safePlan.addedBooks.single().name == "旅游账本(2)", "未批准冲突时新建唯一名称")
    check(safePlan.addedTxs.single().ledgerId == "remote-trip", "冲突新建后流水仍指向正确账本 ID")
    val approvedPlan = Backup.planMerge(conflictData, mergeSameNameBookIds = setOf("remote-trip"))
    check(approvedPlan.addedBooks.isEmpty(), "明确批准后不重复新建同名账本")
    check(approvedPlan.addedTxs.single().ledgerId == "local-trip", "明确批准后流水映射到本地账本 ID")

    // 覆盖必须保留备份自己的默认账本，不得总抢回 book_default。
    val restorePayload = Backup.DataPayload(
        accounts = listOf(account()), categories = listOf(category()),
        transactions = listOf(tx("t-default", "book_default"), tx("t-trip", "book_trip")),
        books = listOf(book("book_default", "日常账本", false), book("book_trip", "旅游账本", true, 1))
    )
    val restorePlan = Backup.planOverwrite(element(restorePayload))
    check((restorePlan.addedBooks + restorePlan.updatedBooks).single { it.id == "book_trip" }.isDefault,
        "v2 覆盖恢复保留备份原默认账本")
    check((restorePlan.addedBooks + restorePlan.updatedBooks).count { it.isDefault } == 1,
        "v2 覆盖恢复恰好一个默认账本")

    // applyPlan 最后一步失败，stub 事务恢复全部列表；验证 Backup 没有提前 reload/autoBackup。
    val beforeFailure = Backup.dataJson()
    val beforeHistory = Ledger.history.size
    val beforeReload = Ledger.reloadCount
    Ledger.failSyncHistory = true
    check(runCatching { Backup.applyPlan(restorePlan, "overwrite", null) }.isFailure,
        "覆盖恢复末步失败会抛出错误")
    Ledger.failSyncHistory = false
    check(Backup.dataJson() == beforeFailure && Ledger.history.size == beforeHistory,
        "跨表写入与同步历史失败时整体回滚")
    check(Ledger.reloadCount == beforeReload, "失败事务没有刷新出半完成内存状态")

    Ledger.currentBookId = "book_removed_by_overwrite"
    Backup.applyPlan(restorePlan, "overwrite", null)
    check(Ledger.defaultBook()?.id == "book_trip", "成功覆盖后默认账本生效")
    check(Ledger.currentBookId == "book_trip", "当前账本失效时切到恢复后的默认账本")
    check(Ledger.reloadCount == beforeReload + 1, "成功恢复只 reload 一次")

    // 自动备份先校验再覆盖。
    val beforeBadRestore = Backup.dataJson()
    Ledger.putAutoBackup(AutoBackupRow("bad", NOW, "wrong-checksum", Backup.dataJson()))
    check(runCatching { Backup.restoreAutoBackup("bad") }.isFailure, "损坏自动备份被拒绝")
    check(Backup.dataJson() == beforeBadRestore, "损坏自动备份不修改当前数据")

    // v6.0.2 可选字段：快捷模板/自动记账规则随备份保存，旧备份缺字段仍兼容。
    val templatesJson = """{"expense":[{"n":"早餐","a":1500,"c":"cat_expense_0"}],"income":[]}"""
    val rulesJson = """[{"id":"r1","kind":"expense","amount":100,"categoryId":"cat_expense_0","accountId":"acc_cash","ledgerId":"book_default","note":"x","day":5,"enabled":true,"startMonth":"2026-12","activeFromMonth":"2026-12","lastGeneratedMonth":""}]"""
    Ledger.putSetting("quickTemplates", templatesJson)
    Ledger.putSetting("recurringRules", rulesJson)
    val withSettings = json.parseToJsonElement(Backup.dataJson()).jsonObject
    check(withSettings["quickTemplates"] is JsonObject, "v6.0.2 备份包含快捷模板可选字段")
    check(withSettings["recurringRules"] is JsonArray, "v6.0.2 备份包含自动记账规则可选字段")
    val exported = Backup.buildExport("")
    val exportedPlain = Backup.parseBackupText(exported) as Backup.Parsed.Plain
    check(Backup.checksumOf(Backup.canonicalDataString(exportedPlain.data)) == exportedPlain.checksum, "含可选字段的备份校验和一致")
    Ledger.putSetting("quickTemplates", "{}")
    Ledger.putSetting("recurringRules", "[]")
    Backup.applyPlan(Backup.planOverwrite(exportedPlain.data), "overwrite", null)
    check(Ledger.getSetting("quickTemplates") == templatesJson, "覆盖恢复还原快捷模板")
    check(Ledger.getSetting("recurringRules") == rulesJson, "覆盖恢复还原自动记账规则")
    val oldWithoutSettings = JsonObject(withSettings.toMutableMap().apply {
        remove("quickTemplates")
        remove("recurringRules")
    })
    Backup.applyPlan(Backup.planOverwrite(oldWithoutSettings), "overwrite", null)
    check(Ledger.getSetting("quickTemplates") == templatesJson, "旧备份缺少可选字段时不清空本机快捷模板")
    check(Ledger.getSetting("recurringRules") == rulesJson, "旧备份缺少可选字段时不清空本机自动记账规则")
    Ledger.putSetting("quickTemplates", """{"expense":[{"n":"午餐","a":2500,"c":""}]}""")
    Ledger.putSetting("recurringRules", "[]")
    Backup.applyPlan(Backup.planMerge(exportedPlain.data), "merge", null)
    val mergedTemplates = Ledger.getSetting("quickTemplates").orEmpty()
    check(mergedTemplates.contains("午餐") && !mergedTemplates.contains("早餐") && mergedTemplates.contains("income"),
        "合并恢复不覆盖本机已有模板类型，只补缺失类型")
    check(Ledger.getSetting("recurringRules")!!.contains("\"id\":\"r1\""), "合并恢复把本机没有的规则 ID 补入")

    println("\n真实 Backup.kt JVM 验证通过：$passed 项。")
}
