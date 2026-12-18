package com.xiaozhangben.ledger.data

/** 仅供 JVM 执行真实 Backup.kt；不是 Android Ledger 的替代品，也不参与 APK。 */
object Ledger {
    var accounts: List<Account> = emptyList()
    var categories: List<Category> = emptyList()
    var transactions: List<Transaction> = emptyList()
    var books: List<LedgerBook> = emptyList()
    var currentBookId: String = ""
    var reloadCount = 0
    var failSyncHistory = false
    val history = mutableListOf<SyncHistoryRow>()
    private val automatic = linkedMapOf<String, AutoBackupRow>()
    private val settings = linkedMapOf<String, String>()

    fun getSetting(key: String): String? = settings[key]
    fun putSetting(key: String, value: String) { settings[key] = value }
    fun quickTemplatesSettingJson(): String? = settings["quickTemplates"]
    fun recurringRulesSettingJson(): String? = settings["recurringRules"]

    fun deviceId(): String = "test-device"
    fun defaultBook(): LedgerBook? = books.find { it.isDefault } ?: books.firstOrNull()
    fun bookById(id: String): LedgerBook? = books.find { it.id == id }

    fun <T> transaction(block: () -> T): T {
        val snapshot = Snapshot(accounts, categories, transactions, books, history.toList())
        try {
            return block()
        } catch (e: Throwable) {
            accounts = snapshot.accounts
            categories = snapshot.categories
            transactions = snapshot.transactions
            books = snapshot.books
            history.clear(); history.addAll(snapshot.history)
            throw e
        }
    }

    fun clearData() {
        accounts = emptyList(); categories = emptyList(); transactions = emptyList(); books = emptyList()
    }

    private inline fun <T> replaceById(local: List<T>, incoming: List<T>, id: (T) -> String): List<T> {
        val result = local.associateByTo(linkedMapOf(), id)
        incoming.forEach { result[id(it)] = it }
        return result.values.toList()
    }

    fun putAccounts(list: List<Account>) { accounts = replaceById(accounts, list) { it.id } }
    fun putCategories(list: List<Category>) { categories = replaceById(categories, list) { it.id } }
    fun putTransactions(list: List<Transaction>) { transactions = replaceById(transactions, list) { it.id } }
    fun putBooks(list: List<LedgerBook>) { books = replaceById(books, list) { it.id } }
    fun reload() { reloadCount++ }

    fun addSyncHistory(direction: String, mode: String, added: Int, updated: Int, skipped: Int,
                       removed: Int, deviceId: String, exportedAt: String) {
        if (failSyncHistory) throw IllegalStateException("模拟写历史失败")
        history += SyncHistoryRow("history-${history.size}", nowForTest(), direction, mode,
            added, updated, skipped, removed, deviceId, exportedAt)
    }

    private fun nowForTest() = "2026-12-01T00:00:00.000Z"
    fun putAutoBackup(row: AutoBackupRow) { automatic[row.id] = row }
    fun listAutoBackups(): List<AutoBackupRow> = automatic.values.toList().sortedByDescending { it.at }
    fun deleteAutoBackups(ids: List<String>) { ids.forEach(automatic::remove) }
    fun getAutoBackup(id: String): AutoBackupRow? = automatic[id]

    private data class Snapshot(
        val accounts: List<Account>, val categories: List<Category>,
        val transactions: List<Transaction>, val books: List<LedgerBook>,
        val history: List<SyncHistoryRow>
    )
}
