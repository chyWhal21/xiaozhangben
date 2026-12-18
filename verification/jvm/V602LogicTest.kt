package acceptance

import com.sun.net.httpserver.HttpServer
import com.xiaozhangben.ledger.data.Category
import com.xiaozhangben.ledger.data.RecurringRule
import com.xiaozhangben.ledger.data.Template
import com.xiaozhangben.ledger.data.resolveTemplateCategory
import com.xiaozhangben.ledger.data.templateCategoryInvalid
import com.xiaozhangben.ledger.util.AiOcrParser
import com.xiaozhangben.ledger.util.AiImagePlan
import com.xiaozhangben.ledger.util.AiImportDuplicateScanner
import com.xiaozhangben.ledger.util.Http
import com.xiaozhangben.ledger.util.HttpCallControl
import com.xiaozhangben.ledger.util.HttpErrorKind
import com.xiaozhangben.ledger.util.HttpException
import com.xiaozhangben.ledger.util.ImportAccountRef
import com.xiaozhangben.ledger.util.ImportCandidate
import com.xiaozhangben.ledger.util.ImportCategoryRef
import com.xiaozhangben.ledger.util.ImportContext
import com.xiaozhangben.ledger.util.ImportExistingTransaction
import com.xiaozhangben.ledger.util.RecurringRefs
import com.xiaozhangben.ledger.util.RecurringRules
import com.xiaozhangben.ledger.util.UpdateCheckCoordinator
import com.xiaozhangben.ledger.util.UpdateCheckState
import com.xiaozhangben.ledger.util.UpdateFetchOutcome
import com.xiaozhangben.ledger.util.UpdateFormatException
import com.xiaozhangben.ledger.util.UpdateManifest
import com.xiaozhangben.ledger.util.UpdateManifestCodec
import com.xiaozhangben.ledger.util.formatUpdateClock
import com.xiaozhangben.ledger.util.updateCacheLabel
import com.xiaozhangben.ledger.util.updateResultLabel
import java.net.InetSocketAddress
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private var passed = 0

private fun check(value: Boolean, name: String) {
    if (!value) throw AssertionError("失败：$name")
    passed++
    println("[通过] $name")
}

private fun section(title: String) = println("\n===== $title =====")

private const val NOW_ISO = "2026-12-17T00:00:00.000Z"

private fun cat(id: String, name: String, kind: String, sort: Int = 0) =
    Category(id, name, "🍜", kind, true, sort, NOW_ISO, NOW_ISO)

private fun templateTests() {
    section("快捷填入模板：旧 JSON 兼容 / 分类解析")
    val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    val old = json.decodeFromString<Template>("""{"n":"早餐","a":1500}""")
    check(old.n == "早餐" && old.a == 1500L && old.c == "", "旧模板 JSON 没有 c 字段可解码，c 默认空串")
    val encodedNew = json.encodeToString(Template("早餐", 1500, "cat_expense_0"))
    check(encodedNew.contains("\"c\":\"cat_expense_0\""), "新模板 JSON 持久化分类 ID")
    val categories = listOf(
        cat("c_food", "餐饮", "expense", 0),
        cat("c_traffic", "交通", "expense", 1),
        cat("c_income", "工资", "income", 2)
    )
    check(resolveTemplateCategory(old, "expense", categories)?.id == "c_food", "旧模板继续按名称映射到餐饮")
    check(!templateCategoryInvalid(old, "expense", categories), "旧模板 c 为空不算分类失效")
    val explicit = Template("随便的名字", 100, "c_traffic")
    check(resolveTemplateCategory(explicit, "expense", categories)?.id == "c_traffic", "显式分类有效时优先于名称映射")
    check(!templateCategoryInvalid(explicit, "expense", categories), "显式分类同类型有效")
    val deleted = explicit.copy(c = "c_deleted")
    check(resolveTemplateCategory(deleted, "expense", categories) == null, "显式分类已删除且无名称映射时回退 null 保留当前分类")
    check(templateCategoryInvalid(deleted, "expense", categories), "已删除显式分类标记为失效")
    val wrongKind = Template("早餐", 1500, "c_income")
    check(templateCategoryInvalid(wrongKind, "expense", categories), "显式分类属于另一收支类型则失效")
    check(resolveTemplateCategory(wrongKind, "expense", categories)?.id == "c_food", "失效后回退名称映射")
    val incomeWrong = Template("工资", 0, "c_food")
    check(resolveTemplateCategory(incomeWrong, "income", categories) == null, "收入模板指向支出分类则失效且不映射，保留当前")
    check(resolveTemplateCategory(Template("工资", 0), "income", categories) == null, "预设未映射的工资保留当前分类")
}

private val refs = RecurringRefs(
    categoryKinds = mapOf("c_exp" to "expense", "c_inc" to "income"),
    accountIds = setOf("acc"),
    bookIds = setOf("book")
)

private fun rule(
    day: Int = 5,
    enabled: Boolean = true,
    start: String = "2026-09",
    active: String = "2026-09",
    last: String = "",
    kind: String = "expense",
    categoryId: String = "c_exp",
    accountId: String = "acc",
    ledgerId: String = "book",
    amount: Long = 250000
) = RecurringRule(
    id = "r1", kind = kind, amount = amount, categoryId = categoryId,
    accountId = accountId, ledgerId = ledgerId, note = "房租", day = day,
    enabled = enabled, startMonth = start, activeFromMonth = active,
    lastGeneratedMonth = last
)

private fun recurringTests() {
    section("每月自动记账：纯逻辑")
    check(RecurringRules.dueDateForMonth("2026-02", 31) == "2026-02-28", "31 号在平年 2 月夹取到 28 号")
    check(RecurringRules.dueDateForMonth("2028-02", 31) == "2028-02-29", "31 号在闰年 2 月夹取到 29 号")
    check(RecurringRules.dueDateForMonth("2026-04", 31) == "2026-04-30", "31 号在 4 月夹取到 30 号")
    check(RecurringRules.firstEffectiveMonth(17, "2026-12-17") == "2026-12", "创建当天正好是到期日从本月生效")
    check(RecurringRules.firstEffectiveMonth(16, "2026-12-17") == "2027-01", "本月到期日已过从下个月生效")
    check(RecurringRules.firstEffectiveMonth(31, "2026-12-17") == "2026-12", "月底日期未过从本月生效")
    val newSameDay = RecurringRules.newRule("n1", "expense", 1500, "c_exp", "acc", "book", "午餐", 17, "2026-12-17")
    check(newSameDay.startMonth == "2026-12" && newSameDay.activeFromMonth == "2026-12", "新规则 startMonth/activeFromMonth 正确")
    check(RecurringRules.plan(newSameDay, "2026-12-17", refs).due.map { it.second } == listOf("2026-12-17"), "创建当天恰逢指定日期当天生成一次")
    val newPassed = RecurringRules.newRule("n2", "expense", 1500, "c_exp", "acc", "book", "早餐", 5, "2026-12-17")
    check(newPassed.activeFromMonth == "2027-01", "创建时本月日期已过从下月开始，不回溯创建前月份")
    check(RecurringRules.plan(newPassed, "2026-12-17", refs).due.isEmpty(), "不回溯创建前月份")

    val catchUp = RecurringRules.plan(rule(day = 5), "2026-12-17", refs)
    check(catchUp.issue == null && catchUp.due.map { it.second } == listOf(
        "2026-09-05", "2026-10-05", "2026-11-05", "2026-12-05"
    ), "跨月补记使用原到期日，不记成打开当天")
    check(catchUp.due.map { it.first } == listOf("2026-09", "2026-10", "2026-11", "2026-12"), "补记月份升序")

    val noFuture = RecurringRules.plan(rule(day = 25), "2026-12-17", refs)
    check(noFuture.due.map { it.second } == listOf("2026-09-25", "2026-10-25", "2026-11-25"), "不生成晚于今天的日期（当前月未到不加）")
    val clamp = RecurringRules.plan(rule(day = 31, start = "2026-01", active = "2026-01", last = "2026-01"), "2026-03-01", refs)
    check(clamp.due.map { it.second } == listOf("2026-02-28"), "跨月补记的 31 号月份夹取到月末且不生成未来")

    val afterGen = rule(day = 5, last = "2026-12")
    check(RecurringRules.plan(afterGen, "2026-12-17", refs).due.isEmpty(), "已记录 lastGeneratedMonth 后幂等不重复")
    check(RecurringRules.plan(rule(day = 5, enabled = false), "2026-12-17", refs).due.isEmpty(), "停用规则不生成")
    val reEnabled = RecurringRules.withEnabled(rule(day = 5, enabled = false, last = "2026-09"), true, "2026-12-17")
    check(reEnabled.activeFromMonth == "2027-01", "停用后重新启用（本月已过）从下个月生效")
    check(RecurringRules.plan(reEnabled, "2026-12-17", refs).due.isEmpty(), "重新启用不补停用期间月份")
    val reEnabledToday = RecurringRules.withEnabled(rule(day = 20, enabled = false, last = "2026-09"), true, "2026-12-17")
    check(reEnabledToday.activeFromMonth == "2026-12", "重新启用时本月到期日未过从本月开始")
    check(RecurringRules.plan(reEnabledToday, "2026-12-20", refs).due.map { it.second } == listOf("2026-12-20"), "重新启用只生成当前启用周期的到期月份")
    check(RecurringRules.withEnabled(rule(), false, "2026-12-17").enabled == false, "停用保持 enabled=false")

    val editToPassed = RecurringRules.applyEdit(rule(day = 20, start = "2026-12", active = "2026-12"), "expense", 250000, "c_exp", "acc", "book", "房租", 10, "2026-12-17")
    check(editToPassed.activeFromMonth == "2027-01", "修改日期为新日期已过：activeFromMonth 推到下月（不伪造 lastGeneratedMonth）")
    check(editToPassed.lastGeneratedMonth.isEmpty(), "跳过本月不改写 lastGeneratedMonth")
    check(RecurringRules.plan(editToPassed, "2026-12-17", refs).due.isEmpty(), "修改日期后本月跳过，下次启动不会补出本月")
    check(RecurringRules.plan(editToPassed, "2027-01-10", refs).due.map { it.second } == listOf("2027-01-10"), "修改日期后下月按新日期生效")

    val editToUpcoming = RecurringRules.applyEdit(rule(day = 5, start = "2026-12", active = "2027-01"), "expense", 250000, "c_exp", "acc", "book", "房租", 20, "2026-12-17")
    check(editToUpcoming.activeFromMonth == "2026-12", "修改日期为未到日期：activeFromMonth 拉回本月，当月可按新日期生成")
    check(RecurringRules.plan(editToUpcoming, "2026-12-20", refs).due.map { it.second } == listOf("2026-12-20"), "修改日期后当月按新日期生成一次")

    val alreadyGen = RecurringRules.applyEdit(rule(day = 10, start = "2026-12", active = "2026-12", last = "2026-12"), "expense", 250000, "c_exp", "acc", "book", "房租", 20, "2026-12-17")
    check(alreadyGen.activeFromMonth == "2026-12" && alreadyGen.lastGeneratedMonth == "2026-12", "当月已生成时修改日期不改动已生成月份")
    check(RecurringRules.plan(alreadyGen, "2026-12-20", refs).due.isEmpty(), "当月已生成修改日期不重复生成")

    val unchangedFields = RecurringRules.applyEdit(rule(day = 5, last = "2026-10"), "income", 999, "c_inc", "acc", "book", "新备注", 5, "2026-12-17")
    check(unchangedFields.lastGeneratedMonth == "2026-10" && unchangedFields.amount == 999L && unchangedFields.kind == "income", "修改金额/分类/备注不改变已生成进度，未来月份用新值")

    val capped = RecurringRules.plan(rule(day = 1, start = "2024-01", active = "2024-01"), "2026-12-17", refs)
    check(capped.due.size == 24, "每条规则每次最多处理 24 个符合条件月份")
    check(capped.due.first().first == "2024-01" && capped.due.last().first == "2025-12", "24 个月按升序从最早已到期月份开始")
    check(capped.hasMore, "超过 24 个月时标记 hasMore 留待下次启动")
    val nextBatch = RecurringRules.plan(capped.rule.copy(lastGeneratedMonth = "2025-12"), "2026-12-17", refs)
    check(nextBatch.due.size == 12 && nextBatch.due.first().first == "2026-01" && nextBatch.due.last().first == "2026-12", "下批从连续进度继续，不跳月")
    check(!nextBatch.hasMore, "剩余不足 24 个月时处理完并清除 hasMore")

    check(RecurringRules.plan(rule(categoryId = "gone"), "2026-12-17", refs).issue?.contains("分类") == true, "分类已删除：规则需修正并跳过")
    check(RecurringRules.plan(rule(kind = "income", categoryId = "c_exp"), "2026-12-17", refs).issue?.contains("类型") == true, "分类类型与 kind 不符：需修正并跳过")
    check(RecurringRules.plan(rule(accountId = "gone"), "2026-12-17", refs).issue?.contains("账户") == true, "账户已删除：需修正并跳过")
    check(RecurringRules.plan(rule(ledgerId = "gone"), "2026-12-17", refs).issue?.contains("账本") == true, "账本已删除：需修正并跳过")
    check(RecurringRules.referenceIssue(rule(categoryId = "gone", enabled = false), refs) != null, "停用规则引用缺失也标记需修正")
    check(RecurringRules.plan(rule(day = 31, start = "2025-01", active = "2025-01", last = "2026-12"), "2026-11-15", refs).due.isEmpty(), "系统日期回拨不会重新生成已处理月份")
    check(RecurringRules.plan(rule(day = 0), "2026-12-17", refs).issue != null, "非法日期 0 拒绝执行")
    check(RecurringRules.plan(rule(amount = 0), "2026-12-17", refs).issue != null, "非法金额 0 拒绝执行")
    check(RecurringRules.nextDueDate(rule(day = 5, start = "2026-12", active = "2027-01"), "2026-12-17", refs) == "2027-01-05", "下一个到期日计算")
    check(RecurringRules.nextDueDate(rule(day = 31, start = "2026-01", active = "2026-01", last = "2026-01"), "2026-02-01", refs) == "2026-02-28", "下一个到期日按月末夹取")
}

private fun manifestJson(extra: String = ""): String = """
    {
      "versionCode": 603,
      "versionName": "6.0.3",
      "downloadUrl": "https://github.com/acme/xiaozhangben/releases/download/v6.0.3/app.apk",
      "sha256": "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789",
      "notes": "更新说明"$extra
    }
""".trimIndent()

private fun updateTests() {
    section("检查更新：size 兼容 / 状态机 / 缓存时间 / 并发 generation")
    fun withSize(raw: String): String =
        manifestJson().replace("\"notes\": \"更新说明\"", "\"notes\": \"更新说明\", \"size\": $raw")
    check(UpdateManifestCodec.parse(manifestJson()).size == null, "旧清单没有 size 解析为 null")
    check(UpdateManifestCodec.parse(withSize("1234567")).size == 1234567L, "合法 size 解析为 Long 字节数")
    check(UpdateManifestCodec.parse(withSize("\"1234567\"")).size == null, "size 为字符串按缺失处理")
    check(UpdateManifestCodec.parse(withSize("-1")).size == null, "size 为负数按缺失处理")
    check(UpdateManifestCodec.parse(withSize("12.5")).size == null, "size 为小数按缺失处理")
    check(UpdateManifestCodec.parse(withSize("999999999999999999999")).size == null, "size 溢出按缺失处理")
    check(UpdateManifestCodec.parse(withSize("999999999")).size == null, "size 明显异常大（超过下载上限）按缺失处理")
    check(UpdateManifestCodec.parse(withSize("52428800")).size == 52428800L, "size 恰好 50MB 可接受")
    val oldManifest = UpdateManifestCodec.parse(manifestJson())
    val newManifest = UpdateManifestCodec.parse(withSize("3000000"))
    check(UpdateManifestCodec.isNewer(newManifest, 602), "versionCode 603 高于 602 算新版")
    check(!UpdateManifestCodec.isNewer(oldManifest, 603), "相同或更低版本不算新版")

    var now = 1_000_000L
    val coordinator = UpdateCheckCoordinator { now }
    val t1 = coordinator.begin(602, "https://example.com/update.json")
    check(t1 != null, "首次检查开始")
    check(coordinator.begin(602, "https://example.com/update.json") == null, "进行中再次检查复用同一任务，不并发重复请求")
    now = 1_010_000L
    val s1 = coordinator.complete(t1!!, UpdateFetchOutcome.Success(newManifest))!!
    check(!s1.checking && s1.lastGood?.state == UpdateCheckState.UPDATE_AVAILABLE, "成功且更新：发现新版本")
    check(s1.lastAttempt?.checkedAt == 1_010_000L && s1.lastAttempt?.manifest?.versionCode == 603, "缓存同时记录检查时间和结果")
    check(updateResultLabel(s1.lastAttempt!!).contains("6.0.3"), "发现新版文案含版本号")

    now = 1_020_000L
    val t2 = coordinator.begin(602, "https://example.com/update.json")
    val s2 = coordinator.complete(t2!!, UpdateFetchOutcome.Failure(HttpException(HttpErrorKind.DNS, "无法解析")))!!
    check(s2.lastAttempt?.state == UpdateCheckState.NETWORK_FAILED, "网络失败是独立状态")
    check(s2.lastGood?.state == UpdateCheckState.UPDATE_AVAILABLE && s2.lastGood?.checkedAt == 1_010_000L, "复查失败保留上次成功结果")
    check(!s2.lastAttempt!!.error.isNullOrBlank(), "本次失败原因单独保留")

    now = 1_030_000L
    val t3 = coordinator.begin(602, "https://example.com/update.json")
    val s3 = coordinator.complete(t3!!, UpdateFetchOutcome.Failure(UpdateFormatException("清单缺少 versionCode")))!!
    check(s3.lastAttempt?.state == UpdateCheckState.PARSE_FAILED, "清单解析失败与网络失败区分")
    check(s3.lastGood?.state == UpdateCheckState.UPDATE_AVAILABLE, "解析失败同样保留上次成功结果")

    now = 1_040_000L
    val oldTicket = coordinator.begin(602, "https://example.com/update.json")!!
    coordinator.invalidate()
    val freshTicket = coordinator.begin(602, "https://example.com/update.json")!!
    val rejected = coordinator.complete(oldTicket, UpdateFetchOutcome.Success(oldManifest))
    check(rejected == null, "过期 generation 的旧响应被丢弃")
    check(coordinator.snapshot().checking && coordinator.snapshot().lastAttempt?.state == UpdateCheckState.PARSE_FAILED, "旧响应不覆盖新检查中的状态/缓存")
    now = 1_050_000L
    val sameVersionManifest = newManifest.copy(versionCode = 602, versionName = "6.0.2")
    val s4 = coordinator.complete(freshTicket, UpdateFetchOutcome.Success(sameVersionManifest))!!
    check(s4.lastAttempt?.state == UpdateCheckState.UP_TO_DATE && !s4.checking, "确认已是最新是第四种独立状态")
    check(s4.completionCount == 4L, "被丢弃的旧响应不计入完成数")

    val fresh = s4.lastAttempt!!
    check(updateCacheLabel(fresh, now).startsWith("上次检查于"), "缓存未超时显示“上次检查于 HH:mm”")
    check(updateCacheLabel(fresh, now + 11 * 60 * 1000L).startsWith("上次检查结果"), "超过 10 分钟标记为“上次检查结果”")
    check(formatUpdateClock(now).matches(Regex("""\d{2}:\d{2}""")), "检查时间格式化为本地 HH:mm")
}

private fun httpTests() {
    section("Http：更新短超时生效 / AI 请求可取消")
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/slow") { exchange ->
        Thread.sleep(1500)
        runCatching {
            val body = "late".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        exchange.close()
    }
    server.executor = java.util.concurrent.Executors.newCachedThreadPool()
    server.start()
    try {
        val base = "http://127.0.0.1:${server.address.port}"
        val start = System.currentTimeMillis()
        var kind: HttpErrorKind? = null
        try {
            Http.getText("$base/slow", timeoutMs = 300, readTimeoutMs = 300)
        } catch (e: HttpException) {
            kind = e.kind
        }
        val elapsed = System.currentTimeMillis() - start
        check(kind == HttpErrorKind.TIMEOUT, "读取超时按 readTimeoutMs 返回 TIMEOUT")
        check(elapsed < 1300, "读超时不再固定 30 秒（实测约 ${elapsed}ms）")

        val control = HttpCallControl()
        var cancelKind: HttpErrorKind? = null
        val worker = Thread {
            try {
                Http.postJson(
                    "$base/slow", mapOf("Content-Type" to "application/json"), """{"a":1}""",
                    timeoutMs = 1000, readTimeoutMs = 5000, uploadTimeoutMs = 5000, cancellation = control
                )
            } catch (e: HttpException) {
                cancelKind = e.kind
            } catch (_: Exception) {
            }
        }
        worker.start()
        Thread.sleep(200)
        control.cancel()
        worker.join(2500)
        check(!worker.isAlive, "cancel() 断开连接后请求线程能及时返回")
        check(cancelKind == HttpErrorKind.CANCELLED, "用户取消归类为 CANCELLED")
        check(com.xiaozhangben.ledger.util.UpdateNet.CHECK_CONNECT_TIMEOUT_MS == 5000, "更新检查连接超时 5 秒")
        check(com.xiaozhangben.ledger.util.UpdateNet.CHECK_READ_TIMEOUT_MS == 8000, "更新检查读取超时 8 秒")
        check(com.xiaozhangben.ledger.util.AiService.AI_READ_TIMEOUT_MS == 120000, "AI 读取超时 120 秒")
        check(com.xiaozhangben.ledger.util.AiService.AI_UPLOAD_TIMEOUT_MS == 60000, "AI 上传阶段单独 60 秒看门狗")
    } finally {
        server.stop(0)
    }
}

private val parserAccounts = listOf(ImportAccountRef("a1", "现金", "cash"))
private val parserCategories = listOf(
    ImportCategoryRef("ce_food", "餐饮", "expense"),
    ImportCategoryRef("ce_other", "其他", "expense"),
    ImportCategoryRef("ci_other", "其他", "income"),
    ImportCategoryRef("ci_salary", "工资", "income")
)

private fun parserContext() = ImportContext(
    accounts = parserAccounts,
    categories = parserCategories,
    defaultAccountId = "a1",
    existingDuplicateKeys = emptySet()
)

private fun parserTests() {
    section("AI OCR 解析：金额精度 / 日期 / 待确认 / 特殊交易 / 原始字段")
    check(AiOcrParser.parseAiAmount("126.10") == 12610L, "十进制金额 126.10 → 12610 分")
    check(AiOcrParser.parseAiAmount("¥126.10") == 12610L, "¥ 前缀金额")
    check(AiOcrParser.parseAiAmount("￥126.10") == 12610L, "￥ 前缀金额")
    check(AiOcrParser.parseAiAmount("1,234.50") == 123450L, "千分位金额精确转分")
    check(AiOcrParser.parseAiAmount("126.10元") == 12610L, "元后缀金额")
    check(AiOcrParser.parseAiAmount("-126.10") == 12610L, "负号金额取绝对值")
    check(AiOcrParser.parseAiAmount("+126.10") == 12610L, "正号金额")
    check(AiOcrParser.parseAiAmount("0.1") == 10L && AiOcrParser.parseAiAmount("0.29") == 29L, "0.1/0.29 无浮点误差")
    check(AiOcrParser.parseAiAmount("126.123") == null, "超过两位小数拒绝")
    check(AiOcrParser.parseAiAmount("126元5角") == null, "非规范金额拒绝")
    check(AiOcrParser.parseAiAmount("abc") == null, "非数字金额拒绝")
    check(AiOcrParser.parseAiAmount("0") == null && AiOcrParser.parseAiAmount("-0.00") == null, "绝对值为 0 的金额拒绝")
    check(AiOcrParser.parseAiAmount("999999999999999999999999.99") == null, "溢出 Long 的金额安全返回 null")

    val mixed = """
    {"transactions":[
      {"date":"2026-12-17","amount":126.10,"rawAmount":"-126.10","kind":"expense","merchant":"超市","suggestCategory":"餐饮"},
      {"date":"2026/12/16","amount":"￥1,234.50","kind":"收入","merchant":"老婆发红包","suggestCategory":"不存在","account":"支付宝"},
      {"date":"12月3日","amount":"126.10元","kind":"expense","merchant":"无年份","suggestCategory":"餐饮"},
      {"date":"2026-02-30","amount":20,"kind":"expense","merchant":"无效日期"},
      {"date":"2026-12-18","amount":30,"kind":"expense","merchant":"未来日期"},
      {"date":"2026-12-17","amount":40,"kind":"expense","merchant":"冲突日期","rawDate":"2026-12-16"},
      {"date":"2026-12-17","amount":50,"kind":"unknown","merchant":"收支不明"},
      {"date":"2026-12-17","amount":60,"kind":"income","specialType":"refund","merchant":"退款"},
      {"date":"2026-12-17","amount":70,"kind":"expense","merchant":"字段不确定","uncertainFields":["date"]},
      {"date":"2026-12-17","kind":"expense","merchant":"缺少金额"},
      {"date":"45678","amount":1,"kind":"expense","merchant":"坏日期"},
      {"date":"2026-12-17","amount":0,"kind":"expense","merchant":"零元"},
      {"date":"昨天","amount":"12.34元","kind":"income","merchant":"昨天收入","suggestCategory":"工资"},
      {"date":"今天","amount":"+9.90","kind":"expense","merchant":"今天支出","suggestCategory":"不存在的分类"},
      {"date":"2026.12.15","amount":88.8,"kind":"消费","merchant":"点分成","suggestCategory":"餐饮"}
    ]}
    """.trimIndent()
    val r = AiOcrParser.parse(mixed, parserContext(), "2026-12-17")
    check(r.format.name == "AI_OCR", "结果格式为 AI_OCR")
    check(r.candidates.size == 5, "正常可导入候选 5 条（期望实际 ${r.candidates.size}）")
    check(r.failures.size == 2, "硬格式错误保留失败 2 条（期望实际 ${r.failures.size}）")
    check(r.pendingAi.size == 8, "待确认记录 8 条（期望实际 ${r.pendingAi.size}）")
    val c1 = r.candidates.first { it.sourceRow == 1 }
    check(c1.amount == 12610L && c1.kind == "expense" && c1.date == "2026-12-17", "负号金额转正数且 kind=expense 保留")
    check(c1.accountId == "a1" && c1.accountName == "现金", "候选默认挂页面默认账户")
    val c2 = r.candidates.first { it.sourceRow == 2 }
    check(c2.kind == "income" && c2.amount == 123450L && c2.categoryName == "其他", "收入别名、千分位/￥ 金额、分类回退其他")
    check(c2.accountId == "a1" && c2.accountHint == "支付宝", "AI 返回账户名仅作参考不覆盖默认账户")
    val c13 = r.candidates.first { it.sourceRow == 13 }
    check(c13.date == "2026-12-16" && c13.kind == "income" && c13.amount == 1234L && c13.categoryName == "工资", "昨天按 recognitionDate 换算并精确转分")
    val c14 = r.candidates.first { it.sourceRow == 14 }
    check(c14.date == "2026-12-17" && c14.amount == 990L && c14.categoryName == "其他", "今天换算+正号金额+分类回退")
    val c15 = r.candidates.first { it.sourceRow == 15 }
    check(c15.date == "2026-12-15" && c15.kind == "expense" && c15.amount == 8880L, "yyyy.M.d 日期与消费别名")
    val p3 = r.pendingAi.first { it.sourceRow == 3 }
    check(p3.date.isEmpty() && p3.rawDate == "12月3日" && p3.amount == 12610L && p3.reason.contains("月日"), "只有月日不补当前年，转待确认并保留原始日期")
    check(p3.rawAmount == "126.10元" && p3.rawKind == "expense" && p3.rawCategory == "餐饮", "待确认保留 AI 原始字段")
    check(r.pendingAi.first { it.sourceRow == 4 }.reason.contains("日期不存在"), "2026-02-30 无效日历日期转待确认")
    check(r.pendingAi.first { it.sourceRow == 5 }.reason.contains("晚于识别日期"), "未来日期转待确认不误导入")
    check(r.pendingAi.first { it.sourceRow == 6 }.reason.contains("rawDate"), "rawDate 与归一化日期冲突转待确认")
    check(r.pendingAi.first { it.sourceRow == 7 }.reason.contains("无法判断收支"), "unknown 收支转待确认")
    val p8 = r.pendingAi.first { it.sourceRow == 8 }
    check(p8.specialType == "refund" && p8.reason.contains("特殊交易"), "退款特殊交易不直接当普通收入")
    check(r.pendingAi.first { it.sourceRow == 9 }.reason.contains("不确定字段"), "uncertainFields 含 date 转待确认")
    check(r.pendingAi.first { it.sourceRow == 10 }.reason.contains("缺少金额"), "缺少金额转待确认而非丢弃")
    val f11 = r.failures.first { it.sourceRow == 11 }
    check(f11.reason.contains("日期") && f11.rawFields["date"] == "45678" && f11.rawFields["merchant"] == "坏日期", "无法解析日期保留失败原因与原始字段")
    check(r.failures.first { it.sourceRow == 12 }.reason.contains("金额"), "零元金额拒绝并保留失败原因")
    check(r.warnings.any { it.contains("待确认") }, "待确认数量有警告提示")
    check(r.warnings.any { it.contains("逐条核对") }, "AI 识别结果保留逐条核对警告")

    val special = AiOcrParser.parse(
        """{"transactions":[{"date":"2026-12-17","amount":10,"kind":"expense","specialType":"reversal","merchant":"撤销"}]}""",
        parserContext(), "2026-12-17"
    )
    check(special.candidates.isEmpty() && special.pendingAi.single().specialType == "reversal", "撤销记录默认待确认")
    val hard = AiOcrParser.parse(
        """{"transactions":[{"date":"2026-12-17","amount":10,"kind":"expense","specialType":"normal","merchant":"ok"}]}""",
        parserContext(), "2026-12-17"
    )
    check(hard.candidates.single().specialType == "normal", "普通交易正常进入候选")
    val noOthers = ImportContext(
        accounts = parserAccounts,
        categories = listOf(ImportCategoryRef("ce_food", "餐饮", "expense")),
        defaultAccountId = "a1",
        existingDuplicateKeys = emptySet()
    )
    val categoryFail = AiOcrParser.parse(
        """{"transactions":[{"date":"2026-12-17","amount":10,"kind":"expense","merchant":"x","suggestCategory":"不存在"}]}""",
        noOthers, "2026-12-17"
    )
    check(categoryFail.candidates.isEmpty() && categoryFail.failures.single().kind.name == "CATEGORY", "无其他分类可回退时分类失败保留原始字段")
    check(runCatching { AiOcrParser.parse("""{"transactions":[]}""", parserContext()) }.isFailure, "空 transactions 安全失败")
    check(runCatching { AiOcrParser.parse("""{"foo":1}""", parserContext()) }.isFailure, "缺 transactions 数组安全失败")
}

private fun candidate(
    row: Int,
    date: String,
    amount: Long,
    merchant: String = "",
    note: String = "",
    time: String = "",
    segment: Int = 0,
    account: String = "a",
    kind: String = "expense"
) = ImportCandidate(
    sourceRow = row, date = date, kind = kind, amount = amount,
    categoryId = "c", categoryName = "餐饮", accountId = account, accountName = "现金",
    note = note.ifBlank { merchant }, suspectedDuplicate = false,
    merchant = merchant, time = time, sourceSegment = segment
)

private fun local(date: String, amount: Long, note: String = "", kind: String = "expense", account: String = "a") =
    ImportExistingTransaction(date = date, amount = amount, kind = kind, accountId = account, note = note)

private fun duplicateTests() {
    section("AI 去重：同日/相邻日/组合/候选内部")
    val sameDay = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 1800, merchant = "甲店")),
        listOf(local("2026-12-17", 1800, note = "乙店"))
    )
    check(sameDay[1]?.contains("12-17") == true, "同日同额不同商户仍只标疑似重复并写明日期金额")

    val adjSimilar = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 1800, merchant = "星巴克")),
        listOf(local("2026-12-16", 1800, note = "星巴克咖啡"))
    )
    check(adjSimilar[1]?.contains("相邻日") == true, "相邻日同额且有商户/备注相似才标疑似重复")
    val adjNoAux = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 1800, merchant = "星巴克")),
        listOf(local("2026-12-16", 1800, note = "另一家"))
    )
    check(adjNoAux.isEmpty(), "相邻日仅金额相同、无辅助依据不标重复")
    val farAway = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 1800, merchant = "星巴克")),
        listOf(local("2026-12-05", 1800, note = "星巴克"))
    )
    check(farAway.isEmpty(), "相隔 12 天的同额（哪怕备注相同）不再凭 30 天窗口标重复")
    val diffKind = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 1800, merchant = "店")),
        listOf(local("2026-12-17", 1800, note = "店", kind = "income"))
    )
    check(diffKind.isEmpty(), "不同收支类型不比较")
    val diffAccount = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 1800, merchant = "店")),
        listOf(local("2026-12-17", 1800, note = "店", account = "b"))
    )
    check(diffAccount.isEmpty(), "不同账户不比较")

    val splitAux = AiImportDuplicateScanner.scan(
        listOf(
            candidate(1, "2026-12-17", 1000, merchant = "超市A"),
            candidate(2, "2026-12-17", 2000, merchant = "超市A")
        ),
        listOf(local("2026-12-17", 3000, note = "超市A"))
    )
    check(splitAux[1] != null && splitAux[2] != null, "同日 2 笔合计等于本地一笔且有商户相似依据 → 都提示疑似")
    check(splitAux[1]?.contains("2 笔合计") == true, "组合命中原因说明本次 2 笔合计与本地金额")
    val splitNoAux = AiImportDuplicateScanner.scan(
        listOf(
            candidate(1, "2026-12-17", 1000, merchant = "超市A"),
            candidate(2, "2026-12-17", 2000, merchant = "书店B")
        ),
        listOf(local("2026-12-17", 3000, note = "完全无关"))
    )
    check(splitNoAux.isEmpty(), "组合仅金额能凑上、无任何辅助依据不标重复")
    val adjacentSplit = AiImportDuplicateScanner.scan(
        listOf(
            candidate(1, "2026-12-17", 500, merchant = "咖啡店"),
            candidate(2, "2026-12-17", 700, merchant = "咖啡店")
        ),
        listOf(local("2026-12-16", 1200, note = "咖啡店"))
    )
    check(adjacentSplit[1] != null && adjacentSplit[2] != null, "相邻日 2 笔合计相同且有辅助依据标疑似")
    val singleVsLocalMulti = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 3000, merchant = "超市A")),
        listOf(local("2026-12-17", 1000, note = "超市A"), local("2026-12-17", 2000, note = "超市A"))
    )
    check(singleVsLocalMulti[1]?.contains("2 笔合计") == true, "本次一笔与本地同日 2 笔合计相同且有依据 → 提示疑似")
    val singleVsLocalMultiNoAux = AiImportDuplicateScanner.scan(
        listOf(candidate(1, "2026-12-17", 3000, merchant = "外卖")),
        listOf(local("2026-12-17", 1000, note = "菜市场"), local("2026-12-17", 2000, note = "电影院"))
    )
    check(singleVsLocalMultiNoAux.isEmpty(), "与本地多笔合计相同但无辅助依据不标重复")

    val normalTwo = AiImportDuplicateScanner.scan(
        listOf(
            candidate(1, "2026-12-17", 1800, merchant = "地铁"),
            candidate(2, "2026-12-17", 1800, merchant = "地铁")
        ),
        emptyList()
    )
    check(normalTwo.isEmpty(), "同日两笔同额正常消费不因金额相同标重复")
    val overlap = AiImportDuplicateScanner.scan(
        listOf(
            candidate(1, "2026-12-17", 1800, merchant = "便利店", time = "12:30", segment = 1),
            candidate(2, "2026-12-17", 1800, merchant = "便利店", time = "12:30", segment = 2)
        ),
        emptyList()
    )
    check(overlap[1] != null && overlap[2] != null, "不同分段重叠处日期/时间/金额/商户一致才标候选内部疑似重复")
    val sameSegment = AiImportDuplicateScanner.scan(
        listOf(
            candidate(1, "2026-12-17", 1800, merchant = "便利店", time = "12:30", segment = 1),
            candidate(2, "2026-12-17", 1800, merchant = "便利店", time = "12:30", segment = 1)
        ),
        emptyList()
    )
    check(sameSegment.isEmpty(), "同段同额同商户没有分段重叠证据不自动合并")
    val differentMerchantOverlap = AiImportDuplicateScanner.scan(
        listOf(
            candidate(1, "2026-12-17", 1800, merchant = "便利店", time = "12:30", segment = 1),
            candidate(2, "2026-12-17", 1800, merchant = "书店", time = "12:30", segment = 2)
        ),
        emptyList()
    )
    check(differentMerchantOverlap.isEmpty(), "分段重叠但商户明显不同不标内部重复")

    section("AI 图片：压缩档位 / 长截图检测未验证不启用")
    check(!AiImagePlan.isLongScreenshot(1080, 2400), "普通手机截图比例 2.22 不算长截图")
    check(AiImagePlan.isLongScreenshot(1080, 4000), "高宽比≥3 且长边≥3000 检测为长截图")
    val normal = AiImagePlan.compressionFor(1080, 2400)
    check(normal.maxEdge == 2048 && normal.jpegQuality == 88, "普通截图 2048 / 质量 88")
    val long = AiImagePlan.compressionFor(1080, 4000)
    check(long.maxEdge == 4096 && long.jpegQuality == 90 && long.isLongScreenshot, "长截图保留更高分辨率 4096 / 质量 90")
    val decision = AiImagePlan.segmentationFor(1080, 4000)
    check(!decision.enabled && decision.estimatedSegments == 1 && decision.isLongScreenshot, "没有脱敏真实样本验证前不默认启用自动分段")
    check(!AiImagePlan.segmentationFor(1080, 2400).enabled, "普通图片不进入分段增强")
}

fun main() {
    templateTests()
    recurringTests()
    updateTests()
    httpTests()
    parserTests()
    duplicateTests()
    println("\nv6.0.2 纯逻辑 JVM 验证通过：$passed 项。真实 AI 服务 / 相机 / 相册 / 模拟器界面未在此脚本执行。")
}
