package acceptance

import com.sun.net.httpserver.HttpServer
import com.xiaozhangben.ledger.util.AiOcrParser
import com.xiaozhangben.ledger.util.AiService
import com.xiaozhangben.ledger.util.AiTableFallback
import com.xiaozhangben.ledger.util.BillImporter
import com.xiaozhangben.ledger.util.Http
import com.xiaozhangben.ledger.util.HttpErrorKind
import com.xiaozhangben.ledger.util.HttpException
import com.xiaozhangben.ledger.util.ImportAccountRef
import com.xiaozhangben.ledger.util.ImportCategoryRef
import com.xiaozhangben.ledger.util.ImportContext
import com.xiaozhangben.ledger.util.ImportFailureKind
import com.xiaozhangben.ledger.util.ImportFormatKind
import java.net.InetSocketAddress

private var checks = 0

private fun check(value: Boolean, name: String) {
    if (!value) throw AssertionError(name)
    checks++
    println("[通过] $name")
}

private val accounts = listOf(
    ImportAccountRef("a_cash", "现金", "cash"),
    ImportAccountRef("a_alipay", "支付宝", "alipay")
)
private val categories = listOf(
    ImportCategoryRef("c_exp_food", "餐饮", "expense"),
    ImportCategoryRef("c_exp_shop", "购物", "expense"),
    ImportCategoryRef("c_exp_other", "其他", "expense"),
    ImportCategoryRef("c_inc_other", "其他", "income"),
    ImportCategoryRef("c_inc_salary", "工资", "income")
)

private fun context(existing: Set<String> = emptySet()) = ImportContext(
    accounts = accounts,
    categories = categories,
    defaultAccountId = "a_cash",
    existingDuplicateKeys = existing
)

private fun expectFailure(name: String, block: () -> Unit) {
    try {
        block()
        throw AssertionError("$name：预期失败但成功")
    } catch (_: Exception) {
        checks++
        println("[通过] $name")
    }
}

fun main() {
    val duplicateKey = BillImporter.duplicateKey(
        "2026-11-23", 12610L, "expense", "a_cash", "", "超市"
    )
    val ocrJson = """```json
{
  "transactions": [
    {"date":"2026-11-23","amount":126.10,"kind":"expense","merchant":"超市","suggestCategory":"购物"},
    {"date":"2026/11/24","amount":"88.8","kind":"收入","merchant":"退款","suggestCategory":"不存在"},
    {"date":"45678","amount":1,"kind":"expense","merchant":"坏日期","suggestCategory":"购物"},
    {"date":"2026-11-25","amount":0,"kind":"expense","merchant":"零元","suggestCategory":"购物"}
  ]
}
```"""
    val ocr = AiOcrParser.parse(ocrJson, context(setOf(duplicateKey)))
    check(ocr.format == ImportFormatKind.AI_OCR, "AI OCR 结果格式标记")
    check(ocr.candidates.size == 2, "AI OCR 只保留可校验记录")
    check(ocr.failures.size == 2, "AI OCR 日期/金额错误逐行记录")
    check(ocr.failures.any { it.kind == ImportFailureKind.FORMAT && it.reason.contains("日期") },
        "AI OCR 纯数字日期不猜测")
    check(ocr.candidates[0].amount == 12610L, "AI OCR 金额字符串转分")
    check(ocr.candidates[0].categoryName == "购物", "AI OCR 建议分类精确匹配")
    check(ocr.candidates[0].accountId == "a_cash", "AI OCR 未给账户时使用默认账户")
    check(ocr.candidates[0].suspectedDuplicate, "AI OCR 同样执行疑似重复检测")
    check(ocr.candidates[1].kind == "income", "AI OCR 中文收入类型正确")
    check(ocr.candidates[1].amount == 8880L, "AI OCR 字符串金额正确")
    check(ocr.candidates[1].categoryName == "其他", "AI OCR 分类未匹配回退其他并提示")
    check(ocr.warnings.any { it.contains("逐条核对") }, "AI OCR 明确提示逐条核对")
    check(AiService.extractJson("前文 {\"a\":1} 后文") == "{\"a\":1}", "AI JSON 代码围栏与前后文剥离")
    expectFailure("空 transactions 安全失败") {
        AiOcrParser.parse("""{"transactions":[]}""", context())
    }

    val tableCsv = buildString {
        append("消费日\t方向\t钱\t类别\t商户\t账户\n")
        repeat(25) { index ->
            append("2026-11-${(index % 20 + 1).toString().padStart(2, '0')}\t支出\t")
            append("${index + 1}.25\t餐饮\t测试$index\t现金\n")
        }
    }
    val payload = AiTableFallback.prepare(tableCsv.toByteArray(Charsets.UTF_8), "variant.csv")
        ?: throw AssertionError("AI 表格预览准备失败")
    check(payload.previewText.lines().size == 21, "AI 表格预览只含表头+20行")
    check(payload.previewText.contains("消费日"), "AI 表格预览保留表头内容")
    val mapping = """{"headerRow":0,"date":0,"direction":1,"amount":2,"category":3,"note":4,"account":5}"""
    val mapped = AiTableFallback.buildResult(payload, mapping, "variant.csv", context())
    check(mapped.format == ImportFormatKind.AI_TABLE, "AI 列映射结果标记")
    check(mapped.candidates.size == 25, "列映射只上传预览但本地校验完整文件")
    check(mapped.candidates[0].amount == 125L, "AI 列映射金额按本地规则转分")
    check(mapped.candidates[0].date == "2026-11-01", "AI 列映射日期正确")
    expectFailure("AI 列映射缺少必要列安全失败") {
        AiTableFallback.buildResult(payload, """{"headerRow":0,"date":0}""", "variant.csv", context())
    }
    expectFailure("AI 列映射越界安全失败") {
        AiTableFallback.buildResult(
            payload,
            """{"headerRow":0,"date":99,"direction":1,"amount":2}""",
            "variant.csv",
            context()
        )
    }

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/text") { exchange ->
        val body = "ok".toByteArray()
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.createContext("/echo") { exchange ->
        val body = exchange.requestBody.readBytes()
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.createContext("/error") { exchange ->
        val body = "bad request".toByteArray()
        exchange.sendResponseHeaders(500, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    try {
        val base = "http://127.0.0.1:${server.address.port}"
        check(Http.getText("$base/text") == "ok", "Http GET 返回文本")
        val posted = Http.postJson(
            "$base/echo",
            mapOf("X-Test" to "yes", "Content-Type" to "application/json"),
            """{"a":1}"""
        )
        check(posted == """{"a":1}""", "Http POST 发送 JSON")
        try {
            Http.getText("$base/error")
            throw AssertionError("HTTP 500 未抛错")
        } catch (e: HttpException) {
            check(e.kind == HttpErrorKind.HTTP, "Http 错误分类为 HTTP")
        }
    } finally {
        server.stop(0)
    }

    println("\nAI OCR / 表格映射 / HTTP 本地验证通过：$checks 项。真实服务商联网与真机未执行。")
}
