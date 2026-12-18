package com.xiaozhangben.ledger.data

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import com.xiaozhangben.ledger.util.Backup
import com.xiaozhangben.ledger.util.RecurringRefs
import com.xiaozhangben.ledger.util.RecurringRules
import com.xiaozhangben.ledger.util.nowIso
import com.xiaozhangben.ledger.util.todayStr
import com.xiaozhangben.ledger.util.uuid
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** 多选批量的最终字段值；只有和原流水不同的字段才会写库。 */
data class TransactionBatchEdit(
    val categoryId: String,
    val fromAccountId: String,
    val toAccountId: String,
    val ledgerId: String
)

/** 一次自动记账执行结果；备份失败单独反馈，不回滚已提交事务，也不触发重复生成。 */
data class RecurringRunResult(
    val generated: Int,
    val needsFix: Set<String>,
    val hasMore: Boolean,
    val backupOk: Boolean,
    val errors: List<String>
)

/*
 * 全局状态 + 数据访问（对应网页版 app.js 的 App 对象 + db.js 的 DB）。
 * 所有金额单位为“分”。
 */
object Ledger {

    const val DEFAULT_BOOK_ID = "book_default"
    private const val KEY_QUICK_TEMPLATES = "quickTemplates"
    private const val KEY_RECURRING_RULES = "recurringRules"
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }

    lateinit var db: SQLiteDatabase
        private set
    private var initialized = false

    var accounts: List<Account> = emptyList()
        private set
    var categories: List<Category> = emptyList()
        private set
    var transactions: List<Transaction> = emptyList()
        private set
    var books: List<LedgerBook> = emptyList()
        private set

    /** 空串表示全局视图；启动时按规则进入默认账本，不记忆上次选择。 */
    var currentBookId: String = ""

    val visibleTransactions: List<Transaction>
        get() = if (currentBookId.isEmpty()) transactions
        else transactions.filter { it.ledgerId == currentBookId }

    fun init(context: Context) {
        if (initialized) return
        db = DbHelper(context.applicationContext).writableDatabase
        transaction {
            ensureSchema()
            seed()
            db.execSQL(
                "UPDATE transactions SET ledgerId=? WHERE ledgerId=''",
                arrayOf(DEFAULT_BOOK_ID)
            )
        }
        reload()
        currentBookId = defaultBook()?.id ?: ""
        initialized = true
    }

    /** 只做幂等加表/加列，绝不删除、重建或升级旧表。 */
    private fun ensureSchema() {
        db.execSQL(
            "CREATE TABLE IF NOT EXISTS ledgers (" +
                "id TEXT PRIMARY KEY, name TEXT NOT NULL, isDefault INTEGER NOT NULL, " +
                "sort INTEGER NOT NULL, createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL)"
        )
        if (!hasColumn("transactions", "ledgerId")) {
            db.execSQL("ALTER TABLE transactions ADD COLUMN ledgerId TEXT NOT NULL DEFAULT ''")
        }
        if (!hasColumn("transactions", "sort")) {
            db.execSQL("ALTER TABLE transactions ADD COLUMN sort INTEGER NOT NULL DEFAULT 0")
        }
    }

    private fun hasColumn(table: String, col: String): Boolean =
        db.rawQuery("PRAGMA table_info($table)", null).use { c ->
            var found = false
            while (c.moveToNext()) {
                if (c.getString(c.getColumnIndexOrThrow("name")) == col) found = true
            }
            found
        }

    /* ---------- 基础读写 ---------- */

    private inline fun <T> queryList(sql: String, map: (Cursor) -> T): List<T> =
        db.rawQuery(sql, null).use { c ->
            val out = ArrayList<T>()
            while (c.moveToNext()) out.add(map(c))
            out
        }

    private fun countOf(table: String): Long =
        db.rawQuery("SELECT COUNT(*) FROM $table", null).use { c ->
            if (c.moveToFirst()) c.getLong(0) else 0L
        }

    private fun accountFromCursor(c: Cursor) = Account(
        c.getString(c.getColumnIndexOrThrow("id")),
        c.getString(c.getColumnIndexOrThrow("name")),
        c.getString(c.getColumnIndexOrThrow("type")),
        c.getLong(c.getColumnIndexOrThrow("initBalance")),
        c.getInt(c.getColumnIndexOrThrow("sort")),
        c.getString(c.getColumnIndexOrThrow("createdAt")),
        c.getString(c.getColumnIndexOrThrow("updatedAt"))
    )

    private fun categoryFromCursor(c: Cursor) = Category(
        c.getString(c.getColumnIndexOrThrow("id")),
        c.getString(c.getColumnIndexOrThrow("name")),
        c.getString(c.getColumnIndexOrThrow("icon")),
        c.getString(c.getColumnIndexOrThrow("kind")),
        c.getInt(c.getColumnIndexOrThrow("preset")) != 0,
        c.getInt(c.getColumnIndexOrThrow("sort")),
        c.getString(c.getColumnIndexOrThrow("createdAt")),
        c.getString(c.getColumnIndexOrThrow("updatedAt"))
    )

    private fun bookFromCursor(c: Cursor) = LedgerBook(
        c.getString(c.getColumnIndexOrThrow("id")),
        c.getString(c.getColumnIndexOrThrow("name")),
        c.getInt(c.getColumnIndexOrThrow("isDefault")) != 0,
        c.getInt(c.getColumnIndexOrThrow("sort")),
        c.getString(c.getColumnIndexOrThrow("createdAt")),
        c.getString(c.getColumnIndexOrThrow("updatedAt"))
    )

    private fun transactionFromCursor(c: Cursor) = Transaction(
        c.getString(c.getColumnIndexOrThrow("id")),
        c.getString(c.getColumnIndexOrThrow("kind")),
        c.getLong(c.getColumnIndexOrThrow("amount")),
        c.getString(c.getColumnIndexOrThrow("categoryId")),
        c.getString(c.getColumnIndexOrThrow("fromAccountId")),
        c.getString(c.getColumnIndexOrThrow("toAccountId")),
        c.getString(c.getColumnIndexOrThrow("date")),
        c.getString(c.getColumnIndexOrThrow("note")),
        c.getString(c.getColumnIndexOrThrow("createdAt")),
        c.getString(c.getColumnIndexOrThrow("updatedAt")),
        c.getString(c.getColumnIndexOrThrow("ledgerId")),
        c.getInt(c.getColumnIndexOrThrow("sort"))
    )

    private fun accountValues(a: Account) = ContentValues().apply {
        put("id", a.id); put("name", a.name); put("type", a.type)
        put("initBalance", a.initBalance); put("sort", a.sort)
        put("createdAt", a.createdAt); put("updatedAt", a.updatedAt)
    }

    private fun categoryValues(c: Category) = ContentValues().apply {
        put("id", c.id); put("name", c.name); put("icon", c.icon); put("kind", c.kind)
        put("preset", if (c.preset) 1 else 0); put("sort", c.sort)
        put("createdAt", c.createdAt); put("updatedAt", c.updatedAt)
    }

    private fun bookValues(b: LedgerBook) = ContentValues().apply {
        put("id", b.id); put("name", b.name); put("isDefault", if (b.isDefault) 1 else 0)
        put("sort", b.sort); put("createdAt", b.createdAt); put("updatedAt", b.updatedAt)
    }

    private fun transactionValues(t: Transaction) = ContentValues().apply {
        put("id", t.id); put("kind", t.kind); put("amount", t.amount)
        put("categoryId", t.categoryId); put("fromAccountId", t.fromAccountId)
        put("toAccountId", t.toAccountId); put("date", t.date); put("note", t.note)
        put("createdAt", t.createdAt); put("updatedAt", t.updatedAt)
        put("ledgerId", t.ledgerId); put("sort", t.sort)
    }

    private fun putAccount(a: Account) {
        db.insertWithOnConflict("accounts", null, accountValues(a), SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun putCategory(c: Category) {
        db.insertWithOnConflict("categories", null, categoryValues(c), SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun putBook(b: LedgerBook) {
        db.insertWithOnConflict("ledgers", null, bookValues(b), SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun putTransaction(t: Transaction) {
        db.insertWithOnConflict("transactions", null, transactionValues(t), SQLiteDatabase.CONFLICT_REPLACE)
    }

    // 不在此处开启事务：Backup.applyPlan 用外层 transaction 保证跨表整体原子性。
    fun putAccounts(list: List<Account>) = list.forEach(::putAccount)
    fun putCategories(list: List<Category>) = list.forEach(::putCategory)
    fun putTransactions(list: List<Transaction>) = list.forEach(::putTransaction)
    fun putBooks(list: List<LedgerBook>) = list.forEach(::putBook)

    /** 供备份恢复等多步写入使用：任一步抛错，整笔事务回滚。 */
    fun <T> transaction(block: () -> T): T {
        db.beginTransaction()
        try {
            val result = block()
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    private fun bulk(block: () -> Unit) {
        transaction(block)
    }

    /** 仅由备份覆盖事务调用；调用方负责紧接着写入完整快照并 reload。 */
    fun clearData() {
        db.delete("accounts", null, null)
        db.delete("categories", null, null)
        db.delete("transactions", null, null)
        db.delete("ledgers", null, null)
        // 本批预算不进入备份；覆盖恢复时清除本机旧预算，避免孤儿键和串账。
        db.delete("settings", "substr(key,1,7)=?", arrayOf("budget:"))
    }

    fun reload() {
        accounts = queryList("SELECT * FROM accounts ORDER BY sort ASC, createdAt ASC", ::accountFromCursor)
        categories = queryList("SELECT * FROM categories ORDER BY sort ASC, createdAt ASC", ::categoryFromCursor)
        transactions = queryList("SELECT * FROM transactions", ::transactionFromCursor)
        books = queryList("SELECT * FROM ledgers ORDER BY sort ASC, createdAt ASC", ::bookFromCursor)
    }

    /* ---------- 一键去重（修复旧版本导入导致的重复账户/分类） ---------- */

    data class DedupeResult(
        val mergedAccounts: Int,
        val mergedCategories: Int,
        val mergedTxs: Int
    )

    /*
     * 去重规则：
     * - 账户：同名同类型的只留一条（留流水多的，其次留创建早的），其余删除，流水重新挂到保留条上
     * - 分类：同名同收支类型的同理
     * - 流水：同日期、同金额、同类型、同备注的疑似重复，只留一条
     */
    fun dedupe(): DedupeResult {
        var mergedAcc = 0
        var mergedCat = 0
        var mergedTx = 0

        db.beginTransaction()
        try {
            // ---- 账户 ----
            val accGroups = accounts.groupBy { it.name.trim() to it.type }
            for ((_, group) in accGroups) {
                if (group.size < 2) continue
                val keeper = group.maxWithOrNull(
                    compareBy<Account>(
                        { a -> transactions.count { it.fromAccountId == a.id || it.toAccountId == a.id } },
                        { a -> -a.createdAt.hashCode().toLong() }
                    )
                ) ?: continue
                val dupIds = group.filter { it.id != keeper.id }.map { it.id }
                for (dupId in dupIds) {
                    db.execSQL("UPDATE transactions SET fromAccountId=? WHERE fromAccountId=?", arrayOf(keeper.id, dupId))
                    db.execSQL("UPDATE transactions SET toAccountId=? WHERE toAccountId=?", arrayOf(keeper.id, dupId))
                    db.delete("accounts", "id=?", arrayOf(dupId))
                    mergedAcc++
                }
            }

            // ---- 分类 ----
            val catGroups = categories.groupBy { it.name.trim() to it.kind }
            for ((_, group) in catGroups) {
                if (group.size < 2) continue
                val keeper = group.maxWithOrNull(
                    compareBy<Category>(
                        { c -> transactions.count { it.categoryId == c.id } },
                        { c -> -c.createdAt.hashCode().toLong() }
                    )
                ) ?: continue
                val dupIds = group.filter { it.id != keeper.id }.map { it.id }
                for (dupId in dupIds) {
                    db.execSQL("UPDATE transactions SET categoryId=? WHERE categoryId=?", arrayOf(keeper.id, dupId))
                    db.delete("categories", "id=?", arrayOf(dupId))
                    mergedCat++
                }
            }

            // ---- 流水疑似重复 ----
            reload()
            val txGroups = transactions.groupBy {
                listOf(it.kind, it.amount, it.date, it.note.trim(), it.categoryId, it.fromAccountId, it.toAccountId)
            }
            for ((_, group) in txGroups) {
                if (group.size < 2) continue
                val keeper = group.minByOrNull { it.createdAt } ?: continue
                for (dup in group.filter { it.id != keeper.id }) {
                    db.delete("transactions", "id=?", arrayOf(dup.id))
                    mergedTx++
                }
            }

            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        reload()
        return DedupeResult(mergedAcc, mergedCat, mergedTx)
    }

    /* ---------- 首次启动种子数据（与网页版一致） ---------- */

    private fun seed() {
        if (countOf("accounts") == 0L) {
            val now = nowIso()
            // 固定 ID：所有设备的内置账户一致，双端互导不会因 ID 不同而重复
            val defaults = listOf(
                Account("acc_cash", "现金", "cash", 0L, 0, now, now),
                Account("acc_wechat", "微信", "wechat", 0L, 1, now, now),
                Account("acc_alipay", "支付宝", "alipay", 0L, 2, now, now),
                Account("acc_card", "储蓄卡", "card", 0L, 3, now, now)
            )
            defaults.forEach(::putAccount)
        }
        if (countOf("categories") == 0L) {
            val now = nowIso()
            // 固定 ID：所有设备的内置分类一致
            val list = PRESET_CATEGORIES.mapIndexed { i, p ->
                Category("cat_${p.kind}_$i", p.name, p.icon, p.kind, preset = true, sort = i, createdAt = now, updatedAt = now)
            }
            list.forEach(::putCategory)
        }

        // 仅在账本表为空时补建；允许用户日后删除已非默认且为空的 book_default。
        if (countOf("ledgers") == 0L) {
            val now = nowIso()
            putBook(LedgerBook(DEFAULT_BOOK_ID, "日常账本", false, 0, now, now))
        }
        val existing = queryList("SELECT * FROM ledgers ORDER BY sort ASC, createdAt ASC", ::bookFromCursor)
        val selected = existing.singleOrNull { it.isDefault }
            ?: existing.firstOrNull { it.isDefault }
            ?: existing.first()
        if (existing.count { it.isDefault } != 1 || !selected.isDefault) {
            db.execSQL("UPDATE ledgers SET isDefault=0")
            db.execSQL("UPDATE ledgers SET isDefault=1 WHERE id=?", arrayOf(selected.id))
        }
    }

    /* ---------- 设备 ID ---------- */

    fun deviceId(): String {
        db.rawQuery("SELECT value FROM settings WHERE key='deviceId'", null).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        val id = uuid()
        db.insertWithOnConflict(
            "settings", null,
            ContentValues().apply { put("key", "deviceId"); put("value", id) },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        return id
    }

    /* ---------- 设置 / 快捷填入 ---------- */

    fun getSetting(key: String): String? {
        db.rawQuery("SELECT value FROM settings WHERE key=?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) return c.getString(0)
        }
        return null
    }

    fun putSetting(key: String, value: String) {
        val row = db.insertWithOnConflict(
            "settings", null,
            ContentValues().apply { put("key", key); put("value", value) },
            SQLiteDatabase.CONFLICT_REPLACE
        )
        // 事务内必须能感知写入失败，否则流水提交而规则进度未提交会导致下次重复生成。
        if (row == -1L) throw IllegalStateException("保存设置失败：$key")
    }

    fun deleteSetting(key: String) {
        db.delete("settings", "key=?", arrayOf(key))
    }

    /* ---------- P5：全局 / 账本月预算 ---------- */

    private fun budgetKey(bookId: String, y: Int, m: Int): String {
        require(m in 1..12) { "月份无效" }
        return "budget:$bookId:%d-%02d".format(y, m)
    }

    /** bookId 为空表示全局预算；null 表示未设置。 */
    fun budgetOf(bookId: String, y: Int, m: Int): Long? =
        getSetting(budgetKey(bookId, y, m))?.toLongOrNull()

    /** cents=null 清除；设置时要求正整数分。 */
    fun setBudget(bookId: String, y: Int, m: Int, cents: Long?) {
        setBudgets(y, m, mapOf(bookId to cents))
    }

    /** 同一月份的多层预算一次事务写入，避免部分保存。 */
    fun setBudgets(y: Int, m: Int, values: Map<String, Long?>) {
        values.forEach { (bookId, cents) ->
            require(cents == null || cents > 0) { "预算必须大于 0" }
            if (bookId.isNotEmpty()) require(bookById(bookId) != null) { "账本不存在" }
        }
        transaction {
            values.forEach { (bookId, cents) ->
                val key = budgetKey(bookId, y, m)
                if (cents == null) db.delete("settings", "key=?", arrayOf(key))
                else putSetting(key, cents.toString())
            }
        }
    }

    fun clearMonthBudgets(y: Int, m: Int) {
        val ids = listOf("") + books.map { it.id }
        setBudgets(y, m, ids.associateWith { null })
    }

    /* 用户自定义快捷填入：优先取本地保存的，没有则用系统预设 */
    fun getTemplates(kind: String): List<Template> {
        val raw = getSetting(KEY_QUICK_TEMPLATES) ?: return TEMPLATES[kind] ?: emptyList()
        return try {
            val map = json.decodeFromString<Map<String, List<Template>>>(raw)
            map[kind] ?: (TEMPLATES[kind] ?: emptyList())
        } catch (e: Exception) {
            TEMPLATES[kind] ?: emptyList()
        }
    }

    fun saveTemplates(kind: String, list: List<Template>) {
        val map = try {
            getSetting(KEY_QUICK_TEMPLATES)?.let {
                json.decodeFromString<MutableMap<String, List<Template>>>(it)
            } ?: mutableMapOf()
        } catch (e: Exception) {
            mutableMapOf()
        }
        map[kind] = list
        putSetting(KEY_QUICK_TEMPLATES, json.encodeToString(map))
        Backup.autoBackup()
    }

    fun quickTemplatesSettingJson(): String? = getSetting(KEY_QUICK_TEMPLATES)

    /* ---------- v6.0.2：每月自动记账（规则存 settings，不新增数据库表） ---------- */

    fun recurringRulesSettingJson(): String? = getSetting(KEY_RECURRING_RULES)

    fun getRecurringRules(): List<RecurringRule> {
        val raw = getSetting(KEY_RECURRING_RULES) ?: return emptyList()
        return try {
            json.decodeFromString<List<RecurringRule>>(raw)
        } catch (e: Exception) {
            emptyList()
        }
    }

    /** 规则定义保存在 settings JSON；校验失败返回错误文案，不落库。 */
    fun saveRecurringRules(rules: List<RecurringRule>): String? {
        for (rule in rules) {
            RecurringRules.validateFields(rule)?.let { return it }
        }
        if (rules.map { it.id }.toSet().size != rules.size) return "规则 ID 重复"
        return try {
            transaction {
                putSetting(KEY_RECURRING_RULES, json.encodeToString(rules))
            }
            Backup.autoBackup()
            null
        } catch (e: Exception) {
            "保存失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun recurringRefs(): RecurringRefs = RecurringRefs(
        categoryKinds = categories.associate { it.id to it.kind },
        accountIds = accounts.mapTo(mutableSetOf()) { it.id },
        bookIds = books.mapTo(mutableSetOf()) { it.id }
    )

    /**
     * 到期的每月规则自动记账。每条规则一个 SQLite 事务：插入流水与更新
     * lastGeneratedMonth（settings JSON）要么一起提交、要么一起回滚。
     * 自动备份在事务提交之后执行；备份失败不影响已提交的流水和进度。
     */
    fun runRecurringRules(today: String = todayStr(), now: String = nowIso()): RecurringRunResult {
        val refs = recurringRefs()
        var working = getRecurringRules()
        var generated = 0
        val needsFix = linkedSetOf<String>()
        var hasMore = false
        val errors = mutableListOf<String>()
        for (i in working.indices) {
            val rule = working[i]
            val plan = RecurringRules.plan(rule, today, refs)
            if (plan.issue != null) {
                needsFix += rule.id
                continue
            }
            if (plan.due.isEmpty()) {
                if (plan.hasMore) hasMore = true
                continue
            }
            if (plan.hasMore) hasMore = true
            val newRule = rule.copy(lastGeneratedMonth = plan.due.last().first)
            val nextList = working.toMutableList().also { it[i] = newRule }
            try {
                transaction {
                    for ((_, dueDate) in plan.due) {
                        putTransaction(
                            Transaction(
                                id = uuid(), kind = rule.kind, amount = rule.amount,
                                categoryId = rule.categoryId, fromAccountId = rule.accountId,
                                toAccountId = "", date = dueDate, note = rule.note,
                                createdAt = now, updatedAt = now, ledgerId = rule.ledgerId, sort = 0
                            )
                        )
                    }
                    // putSetting 复用同一个 db（同一 SQLiteDatabase 连接），因此与上面流水插入同事务。
                    putSetting(KEY_RECURRING_RULES, json.encodeToString(nextList))
                }
                working = nextList
                generated += plan.due.size
            } catch (e: Exception) {
                errors += "规则「${rule.note.ifBlank { rule.id }}」生成失败：${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (generated > 0) reload()
        val backupOk = if (generated > 0) Backup.autoBackup() else true
        return RecurringRunResult(generated, needsFix, hasMore, backupOk, errors)
    }

    /* ---------- 账本（账户与分类仍为全局共享） ---------- */

    fun bookById(id: String): LedgerBook? = books.find { it.id == id }
    fun defaultBook(): LedgerBook? = books.find { it.isDefault } ?: books.firstOrNull()
    fun bookUsage(id: String): Int = transactions.count { it.ledgerId == id }

    fun addBook(name: String): String? {
        val nm = name.trim()
        if (nm.isEmpty()) return "账本名称不能为空"
        if (books.any { it.name.trim() == nm }) return "「$nm」已存在"
        val now = nowIso()
        val nextSort = (books.maxOfOrNull { it.sort } ?: -1) + 1
        return try {
            transaction {
                putBook(LedgerBook(uuid(), nm, false, nextSort, now, now))
            }
            reload()
            Backup.autoBackup()
            null
        } catch (e: Exception) {
            reload()
            "添加失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun renameBook(id: String, name: String): String? {
        val book = bookById(id) ?: return "账本不存在"
        val nm = name.trim()
        if (nm.isEmpty()) return "账本名称不能为空"
        if (books.any { it.id != id && it.name.trim() == nm }) return "「$nm」已存在"
        return try {
            transaction { putBook(book.copy(name = nm, updatedAt = nowIso())) }
            reload()
            Backup.autoBackup()
            null
        } catch (e: Exception) {
            reload()
            "重命名失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun deleteBook(id: String): String? {
        val book = bookById(id) ?: return "账本不存在"
        val used = bookUsage(id)
        if (used > 0) return "该账本还有 $used 笔账单，请先转移"
        if (book.isDefault) return "默认账本不能删除，请先设置其他默认账本"
        if (books.size <= 1) return "至少需要保留一个账本"
        return try {
            transaction {
                db.delete("ledgers", "id=?", arrayOf(id))
                // 使用 substr 等值匹配，避免账本 ID 中 LIKE 通配符造成误删。
                val prefix = "budget:$id:"
                db.delete(
                    "settings", "substr(key,1,?)=?",
                    arrayOf(prefix.length.toString(), prefix)
                )
            }
            reload()
            if (currentBookId == id) currentBookId = defaultBook()?.id ?: ""
            Backup.autoBackup()
            null
        } catch (e: Exception) {
            reload()
            "删除失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    fun setDefaultBook(id: String): Boolean {
        if (bookById(id) == null) return false
        return try {
            transaction {
                db.execSQL("UPDATE ledgers SET isDefault=0")
                val changed = db.update(
                    "ledgers",
                    ContentValues().apply { put("isDefault", 1); put("updatedAt", nowIso()) },
                    "id=?", arrayOf(id)
                )
                if (changed != 1) throw IllegalStateException("默认账本更新失败")
            }
            reload()
            Backup.autoBackup()
            true
        } catch (e: Exception) {
            reload()
            false
        }
    }

    fun moveBook(id: String, delta: Int): Boolean {
        val ordered = books.toMutableList()
        val from = ordered.indexOfFirst { it.id == id }
        if (from < 0) return false
        val to = from + delta
        if (to !in ordered.indices) return false
        val moved = ordered.removeAt(from)
        ordered.add(to, moved)
        return try {
            val now = nowIso()
            transaction {
                ordered.forEachIndexed { index, book ->
                    if (book.sort != index) putBook(book.copy(sort = index, updatedAt = now))
                }
            }
            reload()
            Backup.autoBackup()
            true
        } catch (e: Exception) {
            reload()
            false
        }
    }

    /** 整体事务转移流水；目标无效或任一更新失败时抛错并回滚。 */
    fun moveTransactionsToBook(txIds: List<String>, targetBookId: String): Int {
        require(bookById(targetBookId) != null) { "目标账本不存在" }
        val ids = txIds.distinct()
        if (ids.isEmpty()) return 0
        val now = nowIso()
        val changed = transaction {
            var count = 0
            for (id in ids) {
                count += db.update(
                    "transactions",
                    ContentValues().apply { put("ledgerId", targetBookId); put("updatedAt", now) },
                    "id=?", arrayOf(id)
                )
            }
            if (count != ids.size) throw IllegalStateException("部分账单不存在，操作已回滚")
            count
        }
        reload()
        Backup.autoBackup()
        return changed
    }

    /* ---------- P4：批量操作与手动排序 ---------- */

    private fun batchTransactions(txIds: List<String>): List<Transaction> {
        val ids = txIds.distinct()
        require(ids.size == txIds.size) { "账单选择重复" }
        return ids.map { id ->
            transactions.find { it.id == id } ?: throw IllegalArgumentException("部分账单不存在")
        }
    }

    private fun runBatchUpdate(
        selected: List<Transaction>,
        values: (Transaction) -> ContentValues
    ): Int {
        if (selected.isEmpty()) return 0
        val now = nowIso()
        val changed = transaction {
            for (tx in selected) {
                val cv = values(tx).apply { put("updatedAt", now) }
                if (db.update("transactions", cv, "id=?", arrayOf(tx.id)) != 1) {
                    throw IllegalStateException("账单更新失败，操作已回滚")
                }
            }
            selected.size
        }
        reload()
        Backup.autoBackup()
        return changed
    }

    fun batchSetCategory(txIds: List<String>, categoryId: String): Int {
        val selected = batchTransactions(txIds)
        if (selected.isEmpty()) return 0
        val category = categoryById(categoryId) ?: throw IllegalArgumentException("目标分类不存在")
        require(selected.all { it.kind == category.kind && it.kind != "transfer" }) {
            "所选账单与目标分类类型不一致"
        }
        return runBatchUpdate(selected) { _ ->
            ContentValues().apply { put("categoryId", category.id) }
        }
    }

    /**
     * 支出修改转出账户；收入同时写入 from/to，以兼容本 App 余额按 from 计算的既有口径；
     * 转账同时修改两个账户。每种调用只能选择同一种流水类型。
     */
    fun batchSetAccount(txIds: List<String>, fromAccountId: String, toAccountId: String): Int {
        val selected = batchTransactions(txIds)
        if (selected.isEmpty()) return 0
        val kind = selected.map { it.kind }.distinct().singleOrNull()
            ?: throw IllegalArgumentException("请按账单类型分开操作")
        return when (kind) {
            "expense" -> {
                require(accountById(fromAccountId) != null) { "目标账户不存在" }
                runBatchUpdate(selected) {
                    ContentValues().apply { put("fromAccountId", fromAccountId); put("toAccountId", "") }
                }
            }
            "income" -> {
                require(accountById(toAccountId) != null) { "目标账户不存在" }
                runBatchUpdate(selected) {
                    ContentValues().apply {
                        put("fromAccountId", toAccountId)
                        put("toAccountId", toAccountId)
                    }
                }
            }
            "transfer" -> {
                require(accountById(fromAccountId) != null && accountById(toAccountId) != null) {
                    "目标账户不存在"
                }
                require(fromAccountId != toAccountId) { "转出和转入账户不能相同" }
                runBatchUpdate(selected) {
                    ContentValues().apply {
                        put("fromAccountId", fromAccountId)
                        put("toAccountId", toAccountId)
                    }
                }
            }
            else -> throw IllegalArgumentException("未知账单类型")
        }
    }

    fun batchDelete(txIds: List<String>): Int {
        val selected = batchTransactions(txIds)
        if (selected.isEmpty()) return 0
        val changed = transaction {
            for (tx in selected) {
                if (db.delete("transactions", "id=?", arrayOf(tx.id)) != 1) {
                    throw IllegalStateException("账单删除失败，操作已回滚")
                }
            }
            selected.size
        }
        reload()
        Backup.autoBackup()
        return changed
    }

    /**
     * 多选页“完成”时一次性提交暂存的修改、删除和同日排序。
     * 所有字段校验、更新、删除和排序都在同一个 SQLite 事务内，任一失败整体回滚。
     */
    fun applyTransactionEdits(
        edits: Map<String, TransactionBatchEdit>,
        deleteIds: Set<String>,
        orderByDate: Map<String, List<String>> = emptyMap()
    ): Int {
        if (edits.isEmpty() && deleteIds.isEmpty() && orderByDate.isEmpty()) return 0
        require(edits.keys.intersect(deleteIds).isEmpty()) {
            "同一账单不能既修改又删除"
        }
        val byId = transactions.associateBy { it.id }
        val allIds = edits.keys + deleteIds
        require(allIds.all { byId.containsKey(it) }) { "部分账单已不存在" }

        val now = nowIso()
        val changed = transaction {
            var count = 0
            for ((id, edit) in edits) {
                val old = byId.getValue(id)
                val cv = ContentValues()
                var dirty = false

                if (edit.categoryId != old.categoryId) {
                    require(old.kind != "transfer") { "转账没有分类" }
                    val category = categoryById(edit.categoryId)
                        ?: throw IllegalArgumentException("目标分类不存在")
                    require(category.kind == old.kind) { "分类与账单收支类型不一致" }
                    cv.put("categoryId", edit.categoryId)
                    dirty = true
                }
                if (edit.fromAccountId != old.fromAccountId ||
                    edit.toAccountId != old.toAccountId
                ) {
                    when (old.kind) {
                        "expense" -> {
                            require(accountById(edit.fromAccountId) != null) {
                                "目标账户不存在"
                            }
                            require(edit.toAccountId.isEmpty()) {
                                "支出不能设置转入账户"
                            }
                        }
                        "income" -> {
                            require(accountById(edit.toAccountId) != null) {
                                "目标账户不存在"
                            }
                            require(edit.fromAccountId == edit.toAccountId) {
                                "收入账户格式不一致"
                            }
                        }
                        "transfer" -> {
                            require(accountById(edit.fromAccountId) != null &&
                                accountById(edit.toAccountId) != null) {
                                "目标账户不存在"
                            }
                            require(edit.fromAccountId != edit.toAccountId) {
                                "转出和转入账户不能相同"
                            }
                        }
                        else -> throw IllegalArgumentException("未知账单类型")
                    }
                    cv.put("fromAccountId", edit.fromAccountId)
                    cv.put("toAccountId", edit.toAccountId)
                    dirty = true
                }
                if (edit.ledgerId != old.ledgerId) {
                    require(bookById(edit.ledgerId) != null) { "目标账本不存在" }
                    cv.put("ledgerId", edit.ledgerId)
                    dirty = true
                }

                if (dirty) {
                    cv.put("updatedAt", now)
                    if (db.update("transactions", cv, "id=?", arrayOf(id)) != 1) {
                        throw IllegalStateException("账单更新失败，修改已回滚")
                    }
                    count++
                }
            }
            for (id in deleteIds) {
                if (db.delete("transactions", "id=?", arrayOf(id)) != 1) {
                    throw IllegalStateException("账单删除失败，修改已回滚")
                }
                count++
            }

            // 排序在更新/删除之后、同一事务内重编号，保证整页数据一致。
            for ((date, requestedOrder) in orderByDate) {
                val allDay = mutableListOf<Transaction>()
                db.rawQuery(
                    "SELECT * FROM transactions WHERE date=?",
                    arrayOf(date)
                ).use { c ->
                    while (c.moveToNext()) allDay.add(transactionFromCursor(c))
                }
                allDay.sortWith(
                    compareBy<Transaction> { if (it.sort == 0) Int.MAX_VALUE else it.sort }
                        .thenByDescending { it.createdAt }
                        .thenBy { it.id }
                )
                val visibleAfter = if (currentBookId.isEmpty()) {
                    allDay
                } else {
                    allDay.filter { it.ledgerId == currentBookId }
                }
                val requestedVisible = requestedOrder.distinct().mapNotNull { id ->
                    visibleAfter.firstOrNull { it.id == id }
                }
                require(requestedVisible.size == visibleAfter.size &&
                    requestedVisible.map { it.id }.toSet() == visibleAfter.map { it.id }.toSet()
                ) {
                    "排序范围已变化，修改已回滚，请取消后重试"
                }
                val requestedIds = requestedVisible.map { it.id }.toSet()
                val iterator = requestedVisible.iterator()
                val merged = allDay.map {
                    if (it.id in requestedIds) iterator.next() else it
                }
                merged.forEachIndexed { index, tx ->
                    val cv = ContentValues().apply {
                        put("sort", index + 1)
                        put("updatedAt", now)
                    }
                    if (db.update("transactions", cv, "id=?", arrayOf(tx.id)) != 1) {
                        throw IllegalStateException("排序保存失败，修改已回滚")
                    }
                }
                count++
            }
            count
        }
        reload()
        Backup.autoBackup()
        return changed
    }

    /** 当前账本/全局排序域必须完整；其他账本的隐藏项保留相对位置并一起重编号。 */
    fun reorderTransactions(idsInOrder: List<String>) {
        val selected = batchTransactions(idsInOrder)
        if (selected.isEmpty()) return
        val date = selected.first().date
        require(selected.all { it.date == date }) { "不能跨日期排序" }
        val expected = visibleTransactions.filter { it.date == date }
        require(selected.size == expected.size && selected.map { it.id }.toSet() == expected.map { it.id }.toSet()) {
            "当天排序记录不完整"
        }

        val selectedIds = selected.map { it.id }.toSet()
        val selectedIterator = selected.iterator()
        val allDay = transactions.filter { it.date == date }.sortedWith(
            compareBy<Transaction> { if (it.sort == 0) Int.MAX_VALUE else it.sort }
                .thenByDescending { it.createdAt }
                .thenBy { it.id }
        )
        // 单账本视图只替换这些 ID 在原全局序列中的槽位，隐藏账本记录不被遗漏或重复编号。
        val merged = allDay.map { if (it.id in selectedIds) selectedIterator.next() else it }
        val now = nowIso()
        transaction {
            merged.forEachIndexed { index, tx ->
                val cv = ContentValues().apply {
                    put("sort", index + 1)
                    put("updatedAt", now)
                }
                if (db.update("transactions", cv, "id=?", arrayOf(tx.id)) != 1) {
                    throw IllegalStateException("排序保存失败")
                }
            }
        }
        reload()
        Backup.autoBackup()
    }

    fun reorderAccounts(idsInOrder: List<String>) {
        require(idsInOrder.size == accounts.size && idsInOrder.toSet() == accounts.map { it.id }.toSet()) {
            "账户排序数据不完整"
        }
        val byId = accounts.associateBy { it.id }
        val now = nowIso()
        transaction {
            idsInOrder.forEachIndexed { index, id ->
                val acc = byId.getValue(id)
                val cv = ContentValues().apply { put("sort", index); put("updatedAt", now) }
                if (db.update("accounts", cv, "id=?", arrayOf(acc.id)) != 1) {
                    throw IllegalStateException("账户排序保存失败")
                }
            }
        }
        reload()
        Backup.autoBackup()
    }

    /** 分类全局顺序一次事务保存；同收支类型内部顺序随之保留。 */
    fun reorderCategories(idsInOrder: List<String>) {
        require(idsInOrder.size == categories.size &&
            idsInOrder.toSet() == categories.map { it.id }.toSet()) {
            "分类排序数据不完整"
        }
        val byId = categories.associateBy { it.id }
        val now = nowIso()
        transaction {
            idsInOrder.forEachIndexed { index, id ->
                val category = byId.getValue(id)
                val cv = ContentValues().apply { put("sort", index); put("updatedAt", now) }
                if (db.update("categories", cv, "id=?", arrayOf(category.id)) != 1) {
                    throw IllegalStateException("分类排序保存失败")
                }
            }
        }
        reload()
        Backup.autoBackup()
    }

    /* ---------- 账户 ---------- */

    fun addAccount(name: String, type: String, initBalance: Long) {
        val now = nowIso()
        // 新账户永远排在最后：取当前最大 sort + 1。
        // moveAccount() 会把 sort 重编号成连续的 0..n-1，所以这里用"数量"做兜底不会冲突。
        val maxSort = maxOf(
            (accounts.maxOfOrNull { it.sort } ?: -1) + 1,
            accounts.size
        )
        putAccount(Account(uuid(), name, type, initBalance, maxSort, now, now))
        reload()
        Backup.autoBackup()
    }

    fun updateAccount(acc: Account, name: String, type: String, initBalance: Long) {
        putAccount(acc.copy(name = name, type = type, initBalance = initBalance, updatedAt = nowIso()))
        reload()
        Backup.autoBackup()
    }

    fun deleteAccount(id: String): String? {
        val used = transactions.any { it.fromAccountId == id || it.toAccountId == id }
        if (used) return "该账户已有流水，不能删除"
        db.delete("accounts", "id=?", arrayOf(id))
        reload()
        // 删除后把 sort 压平成连续序号，避免出现"位置空洞"。
        // 历史账单不做任何改动；若删掉的是第一顺位，剩下的第一顺位会自动成为新默认账户。
        normalizeAccountSort()
        Backup.autoBackup()
        return null
    }

    /**
     * 把账户的 sort 重新编号成连续的 0..n-1。
     *
     * 为什么需要：删除账户后剩下的 sort 会变成"有空洞"（例如删掉第一个后是 1,2,3）。
     * 空洞本身不影响排序结果，但会让"位置 = sort 值"这个直觉失效，
     * 也给以后新增账户/迁移数据留下隐患。这里在删除后顺手压平一次。
     * 只改 sort，不动任何其它字段。
     */
    private fun normalizeAccountSort() {
        val ordered = accounts.sortedWith(compareBy({ it.sort }, { it.createdAt }))
        val now = nowIso()
        try {
            bulk {
                ordered.forEachIndexed { index, acc ->
                    if (acc.sort != index) putAccount(acc.copy(sort = index, updatedAt = now))
                }
            }
        } catch (e: Exception) {
            // 压平失败不影响功能（排序仍然正确），下次任何一次排序操作会再整理
        }
        reload()
    }

    /**
     * 把账户 [id] 上移/下移一位，返回是否成功。
     *
     * 排序规则（这是"新增账单默认账户"的唯一依据）：
     * - 顺序完全由 accounts.sort 决定，reload() 里就是 `ORDER BY sort ASC, createdAt ASC`
     * - 不参考余额、名称、创建时间，用户调成什么样就是什么样
     * - 排第一的账户就是新增账单的默认首选账户
     *
     * 实现要点：
     * - 只改 sort 字段，名称/类型/初始余额/createdAt 一律不动，所以余额和历史账单不受影响
     * - 整批更新放在一个事务里（bulk），并且把 sort 重新编号成 0..n-1，
     *   避免历史数据里出现重复 sort 导致"移动后位置不确定"或出现重复位置
     * - 失败则整体回滚并返回 false，界面据此提示，不会出现"看起来动了其实没存"
     */
    fun moveAccount(id: String, delta: Int): Boolean {
        val ordered = accounts.toMutableList()
        val from = ordered.indexOfFirst { it.id == id }
        if (from < 0) return false
        val to = from + delta
        if (to < 0 || to >= ordered.size) return false
        val moved = ordered.removeAt(from)
        ordered.add(to, moved)

        val now = nowIso()
        return try {
            bulk {
                ordered.forEachIndexed { index, acc ->
                    if (acc.sort != index) {
                        putAccount(acc.copy(sort = index, updatedAt = now))
                    }
                }
            }
            reload()
            Backup.autoBackup()
            true
        } catch (e: Exception) {
            reload()   // 回滚后再读一次，保证内存顺序与数据库一致
            false
        }
    }

    /* ---------- 分类 ---------- */

    fun addCategory(name: String, kind: String, icon: String): String? {
        val nm = name.trim()
        if (nm.isEmpty()) return "分类名称不能为空"
        if (categories.any { it.kind == kind && it.name.trim() == nm }) {
            return "「$nm」已存在（同类下名称不能重复）"
        }
        val now = nowIso()
        val maxSort = (categories.maxOfOrNull { it.sort } ?: -1) + 1
        return try {
            bulk {
                putCategory(
                    Category(
                        uuid(), nm, icon.trim().ifEmpty { "🧾" }, kind,
                        preset = false, sort = maxSort, createdAt = now, updatedAt = now
                    )
                )
            }
            reload()
            Backup.autoBackup()
            null
        } catch (e: Exception) {
            "添加失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /*
     * v4：系统默认分类（preset=true）现在也允许编辑和删除。
     *
     * 安全性说明（对应需求二.4、二.5、三.4）：
     * - 分类与流水靠 transactions.categoryId 关联，没有外键约束，所以
     *   改名/改图标只 UPDATE categories 一行，历史流水的金额、日期、备注、账户完全不动。
     * - 删除分类时，如果该分类下有流水，默认阻止（沿用原有安全规则）；
     *   用户可以确认"转移到另一个分类"（reassignToId）后再删，流水会保留并被重新归类。
     *   整个过程在一个事务里完成，失败整体回滚，不会出现"分类删了流水也丢了"。
     * - 同类下至少保留一个分类（checkDeleteCategory 会挡住最后一条），
     *   否则「记一笔」页会出现无分类可选、无法记账的死状态。
     *   目前没有"系统运行必需"的内部隐藏分类，唯一性靠这条规则保证。
     */

    /** 编辑前的校验，返回错误文案；null 表示可以继续 */
    fun checkUpdateCategory(id: String, name: String, kind: String): String? {
        val cat = categories.find { it.id == id } ?: return "分类不存在"
        val nm = name.trim()
        if (nm.isEmpty()) return "分类名称不能为空"
        val dup = categories.any { it.id != id && it.kind == kind && it.name.trim() == nm }
        if (dup) return "「$nm」已存在（同类下名称不能重复）"
        // 改动收支类型前确认不会让原类型变空
        if (kind != cat.kind) {
            val rest = categories.count { it.id != id && it.kind == cat.kind }
            if (rest <= 0) {
                return "「${if (cat.kind == "expense") "支出" else "收入"}」分类只剩这一个，不能改类型"
            }
        }
        return null
    }

    /** 保存分类的修改（名称 / 图标 / 收支类型）。只改分类表，不动流水。 */
    fun updateCategory(id: String, name: String, icon: String, kind: String): String? {
        val cat = categories.find { it.id == id } ?: return "分类不存在"
        checkUpdateCategory(id, name, kind)?.let { return it }
        return try {
            bulk {
                putCategory(
                    cat.copy(
                        name = name.trim(),
                        icon = icon.trim().ifEmpty { cat.icon },
                        kind = kind,
                        updatedAt = nowIso()
                    )
                )
            }
            reload()
            Backup.autoBackup()
            null
        } catch (e: Exception) {
            "保存失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** 删除前的校验，返回错误文案；null 表示可以直接删除 */
    fun checkDeleteCategory(id: String): String? {
        val cat = categories.find { it.id == id } ?: return "分类不存在"
        val rest = categories.count { it.id != id && it.kind == cat.kind }
        if (rest <= 0) {
            return "「${if (cat.kind == "expense") "支出" else "收入"}」分类至少保留一个，不能删除最后一个"
        }
        return null
    }

    fun categoryUsage(id: String): Int = transactions.count { it.categoryId == id }

    /**
     * 删除分类。
     * @param reassignToId 该分类下有流水时，把流水转移到这个分类；传 null 且存在流水则拒绝删除。
     * @return 错误文案；null 表示删除成功
     */
    fun deleteCategory(id: String, reassignToId: String? = null): String? {
        val cat = categories.find { it.id == id } ?: return "分类不存在"
        checkDeleteCategory(id)?.let { return it }

        val used = categoryUsage(id)
        if (used > 0) {
            if (reassignToId == null) return "该分类已有流水，不能直接删除"
            if (reassignToId == id) return "不能转移到自己"
            categories.find { it.id == reassignToId && it.kind == cat.kind }
                ?: return "目标分类不存在或收支类型不一致"
        }

        return try {
            bulk {
                if (used > 0 && reassignToId != null) {
                    // 只改 categoryId，其它字段（金额/日期/备注/账户/创建时间）保持原样
                    db.execSQL(
                        "UPDATE transactions SET categoryId=? WHERE categoryId=?",
                        arrayOf(reassignToId, id)
                    )
                }
                db.delete("categories", "id=?", arrayOf(id))
            }
            reload()
            Backup.autoBackup()
            null
        } catch (e: Exception) {
            "删除失败：${e.message ?: e.javaClass.simpleName}"
        }
    }

    /** 该分类下可用的转移目标（同类型、排除自己） */
    fun reassignTargets(id: String): List<Category> {
        val cat = categories.find { it.id == id } ?: return emptyList()
        return sortedCategories(cat.kind).filter { it.id != id }
    }

    /* ---------- 流水 ---------- */

    fun saveTransaction(
        kind: String,
        amount: Long,
        categoryId: String,
        fromAccountId: String,
        toAccountId: String,
        date: String,
        note: String,
        editId: String?,
        ledgerId: String? = null
    ) {
        val now = nowIso()
        val trimmedNote = note.trim()
        if (editId != null) {
            val old = transactions.find { it.id == editId } ?: return
            val targetBook = ledgerId ?: old.ledgerId
            require(bookById(targetBook) != null) { "目标账本不存在" }
            transaction {
                putTransaction(
                    old.copy(
                        kind = kind, amount = amount, categoryId = categoryId,
                        fromAccountId = fromAccountId, toAccountId = toAccountId,
                        date = date, note = trimmedNote, updatedAt = now,
                        ledgerId = targetBook
                    )
                )
            }
        } else {
            val requestedBook = ledgerId ?: currentBookId
            val targetBook = requestedBook.ifEmpty { defaultBook()?.id ?: DEFAULT_BOOK_ID }
            require(bookById(targetBook) != null) { "目标账本不存在" }
            transaction {
                putTransaction(
                    Transaction(
                        id = uuid(), kind = kind, amount = amount, categoryId = categoryId,
                        fromAccountId = fromAccountId, toAccountId = toAccountId,
                        date = date, note = trimmedNote, createdAt = now, updatedAt = now,
                        ledgerId = targetBook
                    )
                )
            }
        }
        reload()
        Backup.autoBackup()
    }

    fun deleteTransaction(id: String) {
        db.delete("transactions", "id=?", arrayOf(id))
        reload()
        Backup.autoBackup()
    }

    /**
     * 本地账单导入：先完整校验全部行，再强制自动备份，最后单事务写入。
     * 任一行非法、备份失败或写入失败都不会留下部分导入数据。
     */
    fun importTransactions(rows: List<Transaction>, bookId: String, sourceMode: String): Int {
        require(rows.isNotEmpty()) { "没有可导入的账单" }
        require(bookById(bookId) != null) { "目标账本不存在" }
        val existingIds = transactions.mapTo(mutableSetOf()) { it.id }
        val incomingIds = mutableSetOf<String>()
        for (row in rows) {
            require(row.id.isNotBlank() && incomingIds.add(row.id) && row.id !in existingIds) {
                "导入流水 ID 重复或已存在"
            }
            require(row.ledgerId == bookId) { "导入流水账本不一致" }
            require(row.kind == "expense" || row.kind == "income") { "只支持导入支出或收入" }
            require(row.amount > 0L) { "导入金额必须大于 0" }
            require(row.date.matches(Regex("""\d{4}-\d{2}-\d{2}"""))) { "导入日期格式不正确" }
            val category = categoryById(row.categoryId)
            require(category != null && category.kind == row.kind) { "导入分类不存在或收支类型不匹配" }
            require(accountById(row.fromAccountId) != null) { "导入账户不存在" }
            require(row.toAccountId.isEmpty()) { "导入支出/收入不能带转入账户" }
        }
        if (!Backup.autoBackup()) {
            throw IllegalStateException("导入前自动备份失败，已取消导入")
        }
        transaction {
            // 内存校验后仍可能发生页面切换或删除；在真正的写事务内按数据库重验引用。
            require(dbHasRow("ledgers", bookId)) { "目标账本已不存在" }
            val categoryKinds = rows.map { it.categoryId }.distinct().associateWith { categoryId ->
                dbCategoryKind(categoryId)
            }
            require(categoryKinds.values.none { it == null }) { "导入分类已不存在" }
            for (row in rows) {
                require(categoryKinds[row.categoryId] == row.kind) { "导入分类收支类型已变化" }
            }
            for (accountId in rows.map { it.fromAccountId }.distinct()) {
                require(dbHasRow("accounts", accountId)) { "导入账户已不存在" }
            }
            rows.forEach(::putTransaction)
            addSyncHistory(
                direction = "import",
                mode = sourceMode,
                added = rows.size,
                updated = 0,
                skipped = 0,
                removed = 0,
                deviceId = deviceId(),
                exportedAt = ""
            )
        }
        reload()
        return rows.size
    }

    private fun dbHasRow(table: String, id: String): Boolean {
        db.rawQuery("SELECT 1 FROM $table WHERE id=? LIMIT 1", arrayOf(id)).use { cursor ->
            return cursor.moveToFirst()
        }
    }

    private fun dbCategoryKind(id: String): String? {
        db.rawQuery("SELECT kind FROM categories WHERE id=? LIMIT 1", arrayOf(id)).use { cursor ->
            return if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }

    /* ---------- 派生计算（与网页版一致） ---------- */

    fun accountById(id: String): Account? = accounts.find { it.id == id }
    fun categoryById(id: String): Category? = categories.find { it.id == id }
    fun sortedCategories(kind: String): List<Category> = categories.filter { it.kind == kind }

    fun balanceOf(accId: String): Long {
        val acc = accountById(accId)
        var b = acc?.initBalance ?: 0L
        // 账户余额跨所有账本，绝不能使用 visibleTransactions。
        for (t in transactions) {
            when (t.kind) {
                "expense" -> if (t.fromAccountId == accId) b -= t.amount
                "income" -> if (t.fromAccountId == accId) b += t.amount
                "transfer" -> {
                    if (t.fromAccountId == accId) b -= t.amount
                    if (t.toAccountId == accId) b += t.amount
                }
            }
        }
        return b
    }

    fun totalAssets(): Long = accounts.sumOf { balanceOf(it.id) }

    data class MonthStat(val inc: Long, val exp: Long) {
        val balance: Long get() = inc - exp
    }

    data class BudgetView(
        val amount: Long,
        val spent: Long,
        val scope: String
    ) {
        val remaining: Long get() = amount - spent
        val over: Boolean get() = remaining < 0
        val percent: Int
            get() = if (amount <= 0) 0 else {
                val raw = java.math.BigInteger.valueOf(spent)
                    .multiply(java.math.BigInteger.valueOf(100))
                    .divide(java.math.BigInteger.valueOf(amount))
                raw.min(java.math.BigInteger.valueOf(Int.MAX_VALUE.toLong())).toInt()
            }
        val barPercent: Int get() = percent.coerceIn(0, 100)
    }

    private fun expenseForBudget(bookId: String, y: Int, m: Int): Long {
        val key = "%d-%02d".format(y, m)
        return transactions.filter { tx ->
            tx.kind == "expense" && tx.date.startsWith(key) &&
                (bookId.isEmpty() || tx.ledgerId == bookId)
        }.sumOf { it.amount }
    }

    /** 按当前视图解析预算；null 表示两层都未设置。 */
    fun currentBudgetView(y: Int, m: Int): BudgetView? {
        if (currentBookId.isEmpty()) {
            val amount = budgetOf("", y, m) ?: return null
            return BudgetView(amount, expenseForBudget("", y, m), "global")
        }
        if (bookById(currentBookId) == null) return null
        budgetOf(currentBookId, y, m)?.let { amount ->
            return BudgetView(amount, expenseForBudget(currentBookId, y, m), "book")
        }
        val global = budgetOf("", y, m) ?: return null
        return BudgetView(global, expenseForBudget("", y, m), "global")
    }

    fun monthStats(y: Int, m: Int): MonthStat {
        val key = "%d-%02d".format(y, m)
        var inc = 0L
        var exp = 0L
        for (t in visibleTransactions) {
            if (!t.date.startsWith(key)) continue
            when (t.kind) {
                "income" -> inc += t.amount
                "expense" -> exp += t.amount
            }
        }
        return MonthStat(inc, exp)
    }

    fun dayStats(ymd: String): MonthStat {
        var inc = 0L
        var exp = 0L
        for (t in visibleTransactions) {
            if (t.date != ymd) continue
            when (t.kind) {
                "income" -> inc += t.amount
                "expense" -> exp += t.amount
            }
        }
        return MonthStat(inc, exp)
    }

    /**
     * 某一天的全部流水（支出 + 收入 + 转账），按创建时间倒序。
     *
     * 这是「日视图当日账单」「月历选中日流水」唯一的取数入口，
     * 与 dayStats()/expenseByCategoryForDate()/dailyExpense() 使用同一个
     * `t.date == ymd` 判断，保证顶部卡片、饼图、日历金额标记和明细列表口径完全一致。
     *
     * 注意：这里是全量返回，没有 take(n) 之类的数量限制。
     * 「展开 / 收起」只影响界面显示多少条，不在这里过滤。
     */
    fun transactionsOn(ymd: String): List<Transaction> =
        visibleTransactions.filter { it.date == ymd }
            .sortedWith(compareByDescending<Transaction> { it.createdAt }.thenByDescending { it.id })

    fun yearStats(y: Int): MonthStat {
        val prefix = "$y-"
        var inc = 0L
        var exp = 0L
        for (t in visibleTransactions) {
            if (!t.date.startsWith(prefix)) continue
            when (t.kind) {
                "income" -> inc += t.amount
                "expense" -> exp += t.amount
            }
        }
        return MonthStat(inc, exp)
    }

    fun expenseByCategory(y: Int, m: Int): List<Pair<String, Long>> {
        val key = "%d-%02d".format(y, m)
        val map = LinkedHashMap<String, Long>()
        for (t in visibleTransactions) {
            if (t.kind != "expense" || !t.date.startsWith(key)) continue
            val nm = categoryById(t.categoryId)?.name ?: "未分类"
            map[nm] = (map[nm] ?: 0L) + t.amount
        }
        return map.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    fun expenseByCategoryForDate(ymd: String): List<Pair<String, Long>> {
        val map = LinkedHashMap<String, Long>()
        for (t in visibleTransactions) {
            if (t.kind != "expense" || t.date != ymd) continue
            val nm = categoryById(t.categoryId)?.name ?: "未分类"
            map[nm] = (map[nm] ?: 0L) + t.amount
        }
        return map.entries.sortedByDescending { it.value }.map { it.key to it.value }
    }

    /* 某一年 1-12 月每月的结余（盈亏），用于年视图 */
    fun monthlyProfit(y: Int): List<Pair<String, Long>> {
        val out = mutableListOf<Pair<String, Long>>()
        for (m in 1..12) {
            val s = monthStats(y, m)
            out.add("${m}月" to s.balance)
        }
        return out
    }

    fun last12Months(): List<Triple<String, Long, Long>> {
        val now = java.util.Calendar.getInstance()
        val out = mutableListOf<Triple<String, Long, Long>>()
        for (i in 11 downTo 0) {
            val c = java.util.Calendar.getInstance().apply {
                set(now.get(java.util.Calendar.YEAR), now.get(java.util.Calendar.MONTH) - i, 1)
            }
            val y = c.get(java.util.Calendar.YEAR)
            val m = c.get(java.util.Calendar.MONTH) + 1
            val s = monthStats(y, m)
            out.add(Triple("${m}月", s.inc, s.exp))
        }
        return out
    }

    fun dailyExpense(y: Int, m: Int): List<Pair<Int, Long>> {
        val last = com.xiaozhangben.ledger.util.lastDayOfMonth(y, m)
        val prefix = "%d-%02d-".format(y, m)
        val out = mutableListOf<Pair<Int, Long>>()
        for (d in 1..last) {
            val k = prefix + "%02d".format(d)
            var v = 0L
            for (t in visibleTransactions) {
                if (t.kind == "expense" && t.date == k) v += t.amount
            }
            out.add(d to v)
        }
        return out
    }

    /**
     * 每日「收入 + 支出」汇总，供月历格子显示。
     *
     * 与 [dailyExpense] 的区别：同时返回收入与支出，口径与 [dayStats] 完全一致
     * （只算 income / expense，转账不计入）。此前日历只用 dailyExpense，
     * 所以只有收入的日期（例如发工资那天）格子上什么都不显示。
     *
     * @return key = "yyyy-MM-dd"，value = (收入, 支出)，单位分
     */
    fun dailyIncomeExpense(y: Int, m: Int): Map<String, Pair<Long, Long>> {
        val last = com.xiaozhangben.ledger.util.lastDayOfMonth(y, m)
        val prefix = "%d-%02d-".format(y, m)
        val out = HashMap<String, Pair<Long, Long>>()
        for (d in 1..last) {
            val k = prefix + "%02d".format(d)
            var inc = 0L
            var exp = 0L
            for (t in visibleTransactions) {
                if (t.date != k) continue
                when (t.kind) {
                    "income" -> inc += t.amount
                    "expense" -> exp += t.amount
                }
            }
            out[k] = inc to exp
        }
        return out
    }

    /* ---------- 同步历史 / 自动备份 ---------- */

    fun addSyncHistory(
        direction: String,
        mode: String,
        added: Int,
        updated: Int,
        skipped: Int,
        removed: Int,
        deviceId: String,
        exportedAt: String
    ) {
        val row = SyncHistoryRow(
            id = uuid(), at = nowIso(), direction = direction, mode = mode,
            added = added, updated = updated, skipped = skipped, removed = removed,
            deviceId = deviceId, exportedAt = exportedAt
        )
        db.insertWithOnConflict(
            "syncHistory", null,
            ContentValues().apply {
                put("id", row.id); put("at", row.at); put("direction", row.direction); put("mode", row.mode)
                put("added", row.added); put("updated", row.updated); put("skipped", row.skipped); put("removed", row.removed)
                put("deviceId", row.deviceId); put("exportedAt", row.exportedAt)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun listSyncHistory(): List<SyncHistoryRow> =
        queryList("SELECT * FROM syncHistory ORDER BY at DESC") { c ->
            SyncHistoryRow(
                c.getString(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("at")),
                c.getString(c.getColumnIndexOrThrow("direction")),
                c.getString(c.getColumnIndexOrThrow("mode")),
                c.getInt(c.getColumnIndexOrThrow("added")),
                c.getInt(c.getColumnIndexOrThrow("updated")),
                c.getInt(c.getColumnIndexOrThrow("skipped")),
                c.getInt(c.getColumnIndexOrThrow("removed")),
                c.getString(c.getColumnIndexOrThrow("deviceId")),
                c.getString(c.getColumnIndexOrThrow("exportedAt"))
            )
        }

    fun putAutoBackup(row: AutoBackupRow) {
        db.insertWithOnConflict(
            "autoBackups", null,
            ContentValues().apply {
                put("id", row.id); put("at", row.at); put("checksum", row.checksum); put("data", row.data)
            },
            SQLiteDatabase.CONFLICT_REPLACE
        )
    }

    fun listAutoBackups(): List<AutoBackupRow> =
        queryList("SELECT * FROM autoBackups ORDER BY at DESC") { c ->
            AutoBackupRow(
                c.getString(c.getColumnIndexOrThrow("id")),
                c.getString(c.getColumnIndexOrThrow("at")),
                c.getString(c.getColumnIndexOrThrow("checksum")),
                c.getString(c.getColumnIndexOrThrow("data"))
            )
        }

    fun deleteAutoBackups(ids: List<String>) {
        ids.forEach { db.delete("autoBackups", "id=?", arrayOf(it)) }
    }

    fun getAutoBackup(id: String): AutoBackupRow? {
        db.rawQuery("SELECT * FROM autoBackups WHERE id=?", arrayOf(id)).use { c ->
            if (c.moveToFirst()) {
                return AutoBackupRow(
                    c.getString(c.getColumnIndexOrThrow("id")),
                    c.getString(c.getColumnIndexOrThrow("at")),
                    c.getString(c.getColumnIndexOrThrow("checksum")),
                    c.getString(c.getColumnIndexOrThrow("data"))
                )
            }
        }
        return null
    }
}
