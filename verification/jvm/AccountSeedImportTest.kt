package acceptance

import com.xiaozhangben.ledger.data.*
import com.xiaozhangben.ledger.util.Backup
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement

private const val OLD = "2026-01-01T00:00:00.000Z"
private const val NEW = "2026-12-01T17:51:00.000Z"
private val seedJson = Json { encodeDefaults = true }
private var seedChecks = 0

private fun seedCheck(value: Boolean, name: String) {
    if (!value) throw AssertionError(name)
    seedChecks++
    println("[通过] $name")
}

private fun seedAccount(id: String, name: String, type: String) =
    Account(id, name, type, 0, 0, NEW, NEW)

private fun backupAccount(id: String, name: String, type: String, initial: Long, sort: Int = 0) =
    Account(id, name, type, initial, sort, OLD, OLD)

private fun seedTx(id: String, kind: String, amount: Long, accountId: String) =
    Transaction(id, kind, amount, "cat", accountId, "", "2026-12-01", "", OLD, OLD)

private fun seedBook() = LedgerBook("book_default", "日常账本", true, 0, OLD, OLD)
private fun seedCategory() = Category("cat", "测试", "🧾", "expense", true, 0, OLD, OLD)

private fun installFreshSeeds() {
    Ledger.accounts = listOf(
        seedAccount("acc_cash", "现金", "cash"),
        seedAccount("acc_wechat", "微信", "wechat"),
        seedAccount("acc_alipay", "支付宝", "alipay"),
        seedAccount("acc_card", "储蓄卡", "card")
    )
    Ledger.categories = listOf(seedCategory())
    Ledger.transactions = emptyList()
    Ledger.books = listOf(seedBook())
    Ledger.currentBookId = "book_default"
}

private fun payload(accounts: List<Account>, transactions: List<Transaction>): JsonElement =
    seedJson.parseToJsonElement(seedJson.encodeToString(Backup.DataPayload.serializer(),
        Backup.DataPayload(accounts, listOf(seedCategory()), transactions, emptyList())))

private fun balance(account: Account): Long {
    var result = account.initBalance
    Ledger.transactions.filter { it.fromAccountId == account.id || it.toAccountId == account.id }.forEach { t ->
        when (t.kind) {
            "expense" -> if (t.fromAccountId == account.id) result -= t.amount
            "income" -> if (t.fromAccountId == account.id) result += t.amount
            "transfer" -> {
                if (t.fromAccountId == account.id) result -= t.amount
                if (t.toAccountId == account.id) result += t.amount
            }
        }
    }
    return result
}

fun main() {
    val incomingAccounts = listOf(
        backupAccount("acc_wechat", "微信", "wechat", 213703),
        backupAccount("acc_alipay", "支付宝", "alipay", 6007),
        backupAccount("custom_wechat2", "微信2", "wechat", 42700),
        backupAccount("custom_campus", "校园卡", "other", 0),
        backupAccount("custom_metro", "上海交通卡", "card", 0)
    )
    val incomingTx = listOf(
        seedTx("t_wechat", "expense", 116152, "acc_wechat"),
        seedTx("t_alipay", "income", 124538, "acc_alipay"),
        seedTx("t_wechat2", "income", 27300, "custom_wechat2"),
        seedTx("t_campus", "income", 26830, "custom_campus"),
        seedTx("t_metro", "income", 4000, "custom_metro")
    )
    val data = payload(incomingAccounts, incomingTx)

    installFreshSeeds()
    val plan = Backup.planMerge(data)
    seedCheck(plan.updatedAccounts.filter { it.id == "acc_wechat" }.single().initBalance == 213703L,
        "新种子时间较新也恢复微信初始 ¥2,137.03")
    seedCheck(plan.updatedAccounts.filter { it.id == "acc_alipay" }.single().initBalance == 6007L,
        "新种子时间较新也恢复支付宝初始 ¥60.07")
    seedCheck(plan.addedAccounts.single { it.id == "custom_wechat2" }.initBalance == 42700L,
        "自定义微信2完整新增并保留初始 ¥427.00")

    Backup.applyPlan(plan, "merge", null)
    seedCheck(balance(Ledger.accounts.single { it.id == "acc_wechat" }) == 97551L,
        "导入后微信余额 ¥975.51")
    seedCheck(balance(Ledger.accounts.single { it.id == "acc_alipay" }) == 130545L,
        "导入后支付宝余额 ¥1,305.45")
    seedCheck(balance(Ledger.accounts.single { it.id == "custom_wechat2" }) == 70000L,
        "导入后微信2余额 ¥700.00")
    seedCheck(Ledger.accounts.sumOf(::balance) == 328926L,
        "导入后总资产 ¥3,289.26，与旧设备一致")
    seedCheck(Ledger.transactions.map { it.id }.toSet() == incomingTx.map { it.id }.toSet(),
        "账户修复不改变流水 ID 或数量")

    val repeated = Backup.planMerge(data)
    seedCheck(repeated.addedAccounts.isEmpty() && repeated.updatedAccounts.isEmpty() &&
        repeated.addedTxs.isEmpty() && repeated.updatedTxs.isEmpty(),
        "同一备份重复合并不重复新增或更新")

    // 不同 ID 的同名单内置种子也恢复金额，但保留本机固定 ID并改写流水引用。
    installFreshSeeds()
    val oldRandomId = payload(
        listOf(backupAccount("random_wechat", "微信", "wechat", 213703)),
        listOf(seedTx("random_tx", "expense", 116152, "random_wechat"))
    )
    val randomPlan = Backup.planMerge(oldRandomId)
    seedCheck(randomPlan.updatedAccounts.single().id == "acc_wechat" &&
        randomPlan.updatedAccounts.single().initBalance == 213703L,
        "同名不同 ID 的种子账户保留固定 ID并恢复初始金额")
    seedCheck(randomPlan.addedTxs.single().fromAccountId == "acc_wechat",
        "同名不同 ID 的流水账户引用同步改写")

    // 已有本机流水时不是未使用种子，不能被较旧备份自动覆盖。
    installFreshSeeds()
    Ledger.transactions = listOf(seedTx("local_tx", "expense", 100, "acc_wechat").copy(createdAt = NEW, updatedAt = NEW))
    val usedPlan = Backup.planMerge(payload(
        listOf(backupAccount("acc_wechat", "微信", "wechat", 213703)), emptyList()))
    seedCheck(usedPlan.updatedAccounts.isEmpty(), "已有本机流水的账户不触发种子覆盖例外")

    installFreshSeeds()
    Ledger.accounts = Ledger.accounts.map {
        if (it.id == "acc_wechat") it.copy(updatedAt = "2026-12-01T17:52:00.000Z") else it
    }
    val editedPlan = Backup.planMerge(payload(
        listOf(backupAccount("acc_wechat", "微信", "wechat", 213703)), emptyList()))
    seedCheck(editedPlan.updatedAccounts.isEmpty(), "已编辑过时间的账户不触发种子覆盖例外")

    // 非种子初始金额冲突：默认保留本机，明确选择后才采用备份。
    val localNewerFields = Account("custom", "本机名称", "wechat", 10000, 3, OLD, "2026-02-01T00:00:00.000Z")
    val incomingNewer = Account("custom", "备份名称", "wechat", 20000, 8, OLD, "2026-03-01T00:00:00.000Z")
    Ledger.accounts = listOf(localNewerFields)
    Ledger.transactions = emptyList()
    val newerData = payload(listOf(incomingNewer), emptyList())
    val keepLocal = Backup.planMerge(newerData)
    seedCheck(keepLocal.accountBalanceConflicts.single().localInitial == 10000L &&
        keepLocal.accountBalanceConflicts.single().incomingInitial == 20000L,
        "初始金额冲突记录本机与备份值")
    seedCheck(keepLocal.updatedAccounts.single().initBalance == 10000L &&
        keepLocal.updatedAccounts.single().name == "备份名称",
        "备份较新时默认更新资料但保留本机初始金额")
    val adoptNewer = Backup.planMerge(newerData, useBackupBalanceAccountIds = setOf("custom"))
    seedCheck(adoptNewer.updatedAccounts.single().initBalance == 20000L &&
        adoptNewer.updatedAccounts.single().name == "备份名称",
        "明确选择后采用较新备份完整账户")

    val localCurrent = localNewerFields.copy(updatedAt = NEW)
    Ledger.accounts = listOf(localCurrent)
    val olderData = payload(listOf(incomingNewer.copy(updatedAt = OLD)), emptyList())
    seedCheck(Backup.planMerge(olderData).updatedAccounts.isEmpty(),
        "较旧备份默认不修改本机账户")
    val adoptOlder = Backup.planMerge(olderData, useBackupBalanceAccountIds = setOf("custom"))
    seedCheck(adoptOlder.updatedAccounts.single().initBalance == 20000L &&
        adoptOlder.updatedAccounts.single().name == "本机名称" &&
        adoptOlder.updatedAccounts.single().sort == 3,
        "采用较旧备份金额时只改初始金额，不回退其它资料")

    Ledger.accounts = listOf(localCurrent)
    val differentIdData = payload(listOf(backupAccount("random", "本机名称", "wechat", 20000)), emptyList())
    seedCheck(Backup.planMerge(differentIdData).updatedAccounts.isEmpty(),
        "同名不同 ID 非种子冲突默认保留本机")
    val adoptDifferentId = Backup.planMerge(differentIdData, useBackupBalanceAccountIds = setOf("custom"))
    seedCheck(adoptDifferentId.updatedAccounts.single().id == "custom" &&
        adoptDifferentId.updatedAccounts.single().initBalance == 20000L,
        "同名不同 ID 采用备份金额时保留本机账户 ID")

    Ledger.accounts = listOf(localCurrent.copy(initBalance = 20000))
    val equalPlan = Backup.planMerge(olderData)
    seedCheck(equalPlan.accountBalanceConflicts.isEmpty(), "初始金额相同不产生冲突")

    println("\n账户种子合并及初始金额冲突专项验证通过：$seedChecks 项。")
}
