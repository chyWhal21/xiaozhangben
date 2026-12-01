package acceptance

import com.xiaozhangben.ledger.data.Account
import com.xiaozhangben.ledger.data.Category
import com.xiaozhangben.ledger.data.LedgerBook
import com.xiaozhangben.ledger.data.Transaction
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.system.exitProcess

@Serializable
private data class Payload(
    val accounts: List<Account>,
    val categories: List<Category>,
    val transactions: List<Transaction>,
    val books: List<LedgerBook> = emptyList()
)

private val json = Json { encodeDefaults = true }
private var passed = 0

private fun check(value: Boolean, name: String) {
    if (!value) throw AssertionError(name)
    passed++
    println("[通过] $name")
}

fun main() {
    val now = "2026-12-01T00:00:00.000Z"
    val account = Account("acc_cash", "现金", "cash", 0, 0, now, now)
    val category = Category("cat_expense_0", "餐饮", "🍜", "expense", true, 0, now, now)
    val oldV1 = """
        {"accounts":[{"id":"acc_cash","name":"现金","type":"cash","initBalance":0,"sort":0,"createdAt":"$now","updatedAt":"$now"}],
         "categories":[{"id":"cat_expense_0","name":"餐饮","icon":"🍜","kind":"expense","preset":true,"sort":0,"createdAt":"$now","updatedAt":"$now"}],
         "transactions":[{"id":"t1","kind":"expense","amount":123456,"categoryId":"cat_expense_0","fromAccountId":"acc_cash","toAccountId":"","date":"2026-12-01","note":"旧备份","createdAt":"$now","updatedAt":"$now"}]}
    """.trimIndent()
    val decodedV1 = json.decodeFromString(Payload.serializer(), oldV1)
    check(decodedV1.transactions.single().ledgerId == "", "v1 流水缺省 ledgerId 可解析")
    check(decodedV1.transactions.single().sort == 0, "v1 流水缺省 sort 可解析")
    check(decodedV1.books.isEmpty(), "v1 data 缺省 books 可解析")
    check(decodedV1.transactions.single().amount == 123456L, "v1 整数分金额不变")

    val book = LedgerBook("book_default", "日常账本", true, 0, now, now)
    val tx = decodedV1.transactions.single().copy(ledgerId = book.id)
    val encodedV2 = json.encodeToString(Payload(listOf(account), listOf(category), listOf(tx), listOf(book)))
    val tree = json.parseToJsonElement(encodedV2).jsonObject
    check(tree["books"] != null, "v2 导出包含 books")
    check(tree["transactions"]!!.toString().contains("\"ledgerId\":\"book_default\""), "v2 流水写出 ledgerId")
    check(tree["transactions"]!!.toString().contains("\"sort\":0"), "encodeDefaults=true 写出 sort 默认值")
    val decodedV2 = json.decodeFromString(Payload.serializer(), encodedV2)
    check(decodedV2 == Payload(listOf(account), listOf(category), listOf(tx), listOf(book)), "v2 全字段往返完全一致")
    check(decodedV2.books.single().isDefault, "默认账本标记往返不变")

    println("\n真实 Models.kt + kotlinx.serialization 验证通过：$passed 项。")
}
