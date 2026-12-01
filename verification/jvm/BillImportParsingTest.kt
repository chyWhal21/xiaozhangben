package acceptance

import com.xiaozhangben.ledger.util.BillImporter
import com.xiaozhangben.ledger.util.ImportAccountRef
import com.xiaozhangben.ledger.util.ImportCandidate
import com.xiaozhangben.ledger.util.ImportCategoryRef
import com.xiaozhangben.ledger.util.ImportContext
import com.xiaozhangben.ledger.util.ImportFailureKind
import com.xiaozhangben.ledger.util.ImportFormatException
import com.xiaozhangben.ledger.util.ImportFormatKind
import com.xiaozhangben.ledger.util.ImportResult
import com.xiaozhangben.ledger.util.TableParser
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

private var checks = 0

private fun check(value: Boolean, name: String) {
    if (!value) throw AssertionError(name)
    checks++
    println("[通过] $name")
}

private val accounts = listOf(
    ImportAccountRef("a_cash", "现金", "cash"),
    ImportAccountRef("a_wechat", "微信", "wechat"),
    ImportAccountRef("a_alipay", "支付宝", "alipay"),
    ImportAccountRef("a_card", "储蓄卡", "card")
)

private val categories = listOf(
    ImportCategoryRef("c_exp_other", "其他", "expense"),
    ImportCategoryRef("c_exp_food", "餐饮", "expense"),
    ImportCategoryRef("c_inc_other", "其他", "income"),
    ImportCategoryRef("c_inc_salary", "工资", "income")
)

private fun context(existing: Set<String> = emptySet()) = ImportContext(
    accounts = accounts,
    categories = categories,
    defaultAccountId = "a_wechat",
    existingDuplicateKeys = existing
)

private fun parse(
    content: String,
    fileName: String = "账单.csv",
    hint: String = "generic",
    ctx: ImportContext = context(),
    charset: Charset = Charsets.UTF_8
): ImportResult = BillImporter.parse(content.toByteArray(charset), fileName, hint, ctx)

private fun expectFormatError(name: String, block: () -> Unit) {
    try {
        block()
        throw AssertionError("$name：预期失败但成功")
    } catch (_: ImportFormatException) {
        checks++
        println("[通过] $name")
    }
}

private fun candidatesOf(result: ImportResult): List<ImportCandidate> = result.candidates

private fun buildXlsx(
    workbook: String,
    rels: String,
    sharedStrings: String?,
    sheetPath: String,
    sheet: String
): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
        fun put(name: String, text: String) {
            zip.putNextEntry(ZipEntry(name))
            zip.write(text.toByteArray(Charsets.UTF_8))
            zip.closeEntry()
        }
        put("xl/workbook.xml", workbook)
        put("xl/_rels/workbook.xml.rels", rels)
        if (sharedStrings != null) put("xl/sharedStrings.xml", sharedStrings)
        put(sheetPath, sheet)
        put("xl/styles.xml", "<styleSheet/>")
    }
    return out.toByteArray()
}

private fun workbookXml(): String =
    """<?xml version="1.0" encoding="UTF-8"?>
<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"
 xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships">
<sheets>
<sheet name="账单" sheetId="1" r:id="rId7"/>
<sheet name="第二页" sheetId="2" r:id="rId8"/>
</sheets></workbook>"""

private fun relsXml(): String =
    """<?xml version="1.0" encoding="UTF-8"?>
<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">
<Relationship Id="rId7" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/custom.xml"/>
<Relationship Id="rId8" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/second.xml"/>
</Relationships>"""

private fun sharedXml(): String =
    """<?xml version="1.0" encoding="UTF-8"?>
<sst xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" count="3" uniqueCount="3">
<si><t>说明</t></si><si><t>45678</t></si><si><t>现金</t></si>
</sst>"""

private fun inlineXlsxSheet(): String =
    """<?xml version="1.0" encoding="UTF-8"?>
<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">
<mergeCells count="1"><mergeCell ref="A1:A2"/></mergeCells>
<sheetData>
<row r="1">
<c r="A1" t="inlineStr"><is><t>日期</t></is></c>
<c r="B1" t="inlineStr"><is><t>类型</t></is></c>
<c r="C1" t="inlineStr"><is><t>金额</t></is></c>
<c r="D1" t="inlineStr"><is><t>分类</t></is></c>
<c r="E1" t="inlineStr"><is><t>备注</t></is></c>
<c r="F1" t="inlineStr"><is><t>账户</t></is></c>
<c r="G1" t="inlineStr"><is><t>已收</t></is></c>
</row>
<row r="2">
<c r="A2" t="inlineStr"><is><t>2026-11-03</t></is></c>
<c r="B2" t="inlineStr"><is><t>支出</t></is></c>
<c r="C2"><v>123.45</v></c>
<c r="D2" t="inlineStr"><is><t>其他</t></is></c>
<c r="E2" t="str"><f>A1</f><v>缓存备注</v></c>
<c r="F2" t="inlineStr"><is><t>现金</t></is></c>
<c r="G2" t="b"><v>1</v></c>
</row>
<row r="3">
<c r="A3" t="s"><v>1</v></c>
<c r="B3" t="inlineStr"><is><t>支出</t></is></c>
<c r="C3"><v>9.99</v></c>
<c r="D3" t="inlineStr"><is><t>其他</t></is></c>
<c r="E3" t="inlineStr"><is><t>Excel 日期序列号</t></is></c>
<c r="F3" t="inlineStr"><is><t>现金</t></is></c>
</row>
<row r="4">
<c r="A4" t="inlineStr"><is><t>2026/11/4</t></is></c>
<c r="B4" t="inlineStr"><is><t>收入</t></is></c>
<c r="C4"><v>88.00</v></c>
<c r="D4" t="inlineStr"><is><t>其他</t></is></c>
<c r="E4" t="inlineStr"><is><t>缺账号</t></is></c>
<c r="F4" t="inlineStr"><is><t>不存在账户</t></is></c>
</row>
</sheetData>
</worksheet>"""

fun main() {
    val wechat = parse(
        content = "\uFEFF微信支付账单明细\n" +
            "导出时间,2026-12-01\n" +
            "交易时间,交易类型,交易对方,商品,收/支,金额(元),支付方式,当前状态,交易单号,商户单号,备注\n" +
            "2026-11-03 10:00:00,商户消费,\"小王,便利店\",\"咖啡\"\"拿铁\"\"\",支出,\"¥1,234.56\",零钱,支付成功,x,y,\"备注,含逗号\"\n" +
            "2026/11/4,转账,朋友,红包,收入,100.00,零钱,已收,x2,y2,多行\n",
        hint = "wechat"
    )
    check(wechat.format == ImportFormatKind.WECHAT, "微信账单格式识别")
    check(candidatesOf(wechat).size == 2, "微信账单解析两笔有效流水")
    val wechatFirst = candidatesOf(wechat)[0]
    check(wechatFirst.date == "2026-11-03", "微信日期时间截取为日期")
    check(wechatFirst.amount == 123456L, "金额 1,234.56 存为 123456 分")
    check(wechatFirst.kind == "expense", "正数支出类型正确")
    check(wechatFirst.note == "备注,含逗号", "引号包裹的逗号字段正确")
    check(wechatFirst.accountId == "a_wechat", "微信来源账户回退")
    check(wechatFirst.categoryName == "其他", "微信缺失分类回退其他")
    check(wechat.warnings.any { it.contains("按来源归入") }, "微信账户回退有明确提示")
    check(wechat.candidates[1].date == "2026-11-04", "斜杠日期规范化")

    expectFormatError("通用表不因交易时间金额冒充微信") {
        parse(
            "交易时间,收/支,金额(元),分类,备注\n" +
                "2026-11-03 10:00:00,支出,1.00,其他,缺少账户\n"
        )
    }

    val badDateText = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-03 备注,支出,1.00,其他,坏文本,现金\n"
    )
    check(badDateText.failures.single().reason.contains("日期格式无法识别"),
        "日期后的非时间文本不静默截断")
    val badTime = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-03 99:99,支出,1.00,其他,坏时间,现金\n"
    )
    check(badTime.failures.single().reason.contains("日期格式无法识别"),
        "非法时间不静默截断")
    val validTime = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-03 23:59:59,支出,1.00,其他,合法时间,现金\n"
    )
    check(validTime.candidates.single().date == "2026-11-03", "合法日期时间保留日期")

    val alipayBytes = (
        "支付宝交易记录明细查询\n" +
            "交易创建时间,类型,收/支,金额（元）,商品名称,收/付款方式,备注\n" +
            "2026年11月5日,即时到账交易,支出,12.34,午餐,余额宝,测试\n"
        ).toByteArray(Charset.forName("GBK"))
    val alipay = BillImporter.parse(alipayBytes, "支付宝.csv", "alipay", context())
    check(alipay.format == ImportFormatKind.ALIPAY, "支付宝格式识别")
    check(alipay.candidates.single().amount == 1234L, "GBK 支付宝金额正确")
    check(alipay.candidates.single().date == "2026-11-05", "中文日期规范化")
    check(alipay.candidates.single().accountId == "a_alipay", "支付宝来源账户回退")
    check(alipay.candidates.single().kind == "expense", "支付宝优先使用收/支列而非交易类型列")

    val standard = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-06,收入,\"1,234.56\",工资,工资到账,现金\n",
        hint = "generic"
    )
    check(standard.format == ImportFormatKind.STANDARD, "标准模板格式识别")
    check(standard.candidates.single().kind == "income", "收入类型正确")
    check(standard.candidates.single().amount == 123456L, "标准模板千分位金额正确")
    check(standard.candidates.single().categoryName == "工资", "分类名称匹配")

    val standardNoAccount = parse(
        "日期,类型,金额,分类,备注\n" +
            "2026-11-07,支出,20.00,餐饮,早餐\n"
    )
    check(standardNoAccount.candidates.single().accountId == "a_wechat", "标准模板无账户列使用默认账户")
    check(standardNoAccount.warnings.any { it.contains("默认账户") }, "标准模板默认账户有明确提示")

    val spacedAmount = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-07,支出,\"¥ 1,234.56\",餐饮,空格金额,现金\n"
    )
    check(spacedAmount.candidates.single().amount == 123456L, "金额中的空格与货币符号被去除")

    val genericTab = parse(
        "时间\t收、支\t数额\t类别\t摘要\t支付方式\n" +
            "2026-11-08\t支出\t9.90\t餐饮\t咖啡\t现金\n"
    )
    check(genericTab.format == ImportFormatKind.GENERIC, "通用列名映射格式识别")
    check(genericTab.candidates.single().accountId == "a_cash", "制表符与通用账户映射")
    check(genericTab.candidates.single().categoryId == "c_exp_food", "通用分类映射")

    val tooManyDecimals = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-09,支出,12.345,其他,测试,现金\n"
    )
    check(tooManyDecimals.candidates.isEmpty(), "超过两位小数不导入")
    check(
        tooManyDecimals.failures.single().reason.contains("最多两位小数"),
        "超过两位小数给出格式错误"
    )

    val refund = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-10,支出,-58.00,其他,退款,现金\n"
    )
    check(refund.candidates.single().kind == "income", "负数支出反转为收入")
    check(refund.candidates.single().amount == 5800L, "负数退款记为正金额")

    val unknownDirection = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-11,不计收支,-100.00,其他,冲正,现金\n"
    )
    check(unknownDirection.pendingDirections.size == 1, "不计收支进入待指定方向")
    val resolved = BillImporter.resolvePending(
        unknownDirection.pendingDirections.single(), "income", context()
    )
    check(resolved.candidate?.kind == "income", "预览页指定方向后生成候选")
    check(resolved.candidate?.amount == 10000L, "指定方向后金额仍为正数")

    val unknownAccount = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-12,支出,1.00,其他,测试,不存在\n"
    )
    check(unknownAccount.candidates.isEmpty(), "通用表格账户未匹配不导入")
    check(
        unknownAccount.failures.single().kind == ImportFailureKind.ACCOUNT,
        "账户未匹配错误分类"
    )

    val unknownCategory = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-13,支出,1.00,不存在分类,测试,现金\n"
    )
    check(unknownCategory.candidates.isEmpty(), "分类未匹配不导入")
    check(
        unknownCategory.failures.single().kind == ImportFailureKind.CATEGORY,
        "分类未匹配错误分类"
    )

    val key = BillImporter.duplicateKey("2026-11-06", 123456L, "income", "a_cash", "", "工资到账")
    val duplicate = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-06,收入,\"1,234.56\",工资,工资到账,现金\n",
        ctx = context(setOf(key))
    )
    check(duplicate.candidates.single().suspectedDuplicate, "相同日期金额类型账户备注标记疑似重复")
    check(duplicate.suspectedDuplicateCount == 1, "疑似重复计数正确")

    val zero = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-14,支出,0,其他,零,现金\n"
    )
    check(zero.failures.single().reason.contains("金额为 0"), "零金额报错")

    val numericDate = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "45678,支出,1.00,其他,Excel 日期,现金\n"
    )
    check(
        numericDate.failures.single().reason.contains("Excel 日期格式"),
        "纯数字日期给出 Excel 序列号提示"
    )

    val invalidDate = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-02-30,支出,1.00,其他,非法日期,现金\n"
    )
    check(invalidDate.failures.single().reason.contains("日期不存在"), "不存在的日期不猜测")

    val csvMultiline = parse(
        "日期,类型,金额,分类,备注,账户\n" +
            "2026-11-15,支出,5.00,其他,\"第一行\n第二行\",现金\n"
    )
    check(csvMultiline.candidates.single().note == "第一行\n第二行", "CSV 引号内换行保留")

    expectFormatError("CSV 未闭合引号安全失败") {
        parse("日期,类型,金额,分类,备注,账户\n2026-11-01,支出,1.00,其他,\"未闭合,现金\n")
    }
    expectFormatError("损坏的 xlsx 安全失败") {
        TableParser.parse(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 1, 2, 3, 4), "坏.xlsx")
    }
    expectFormatError("旧版 xls 直接拒绝") {
        TableParser.parse(byteArrayOf(0xD0.toByte(), 0xCF.toByte(), 0x11, 0xE0.toByte()), "旧.xls")
    }
    expectFormatError("超过 20MB 文件拒绝") {
        TableParser.parse(ByteArray((20 * 1024 * 1024) + 1), "大.csv")
    }
    expectFormatError("超过 50,000 数据行拒绝") {
        val rows = buildString {
            append("日期,类型,金额,分类,备注,账户\n")
            repeat(50_001) { append("2026-11-01,支出,1.00,其他,超限,现金\n") }
        }
        parse(rows)
    }
    expectFormatError("CSV 记录数在解析阶段即时上限") {
        val many = buildString { repeat(60_000) { append("a,b\n") } }
        TableParser.parse(many.toByteArray(Charsets.UTF_8), "many.csv")
    }

    val xlsx = buildXlsx(
        workbookXml(), relsXml(), sharedXml(), "xl/worksheets/custom.xml", inlineXlsxSheet()
    )
    val parsedXlsx = TableParser.parse(xlsx, "WPS导出.xlsx")
    check(parsedXlsx.warnings.contains("仅读取了第一个工作表"), "多工作表提示只读第一个")
    check(parsedXlsx.warnings.contains("检测到合并单元格，数据可能不完整"), "合并单元格提示")
    check(parsedXlsx.rows[1].cells[4] == "缓存备注", "公式只取 v 缓存值")
    check(parsedXlsx.rows[1].cells[6] == "TRUE", "布尔单元格转 TRUE")
    check(parsedXlsx.rows[0].cells[0] == "日期", "WPS inlineStr 文字正确读取")
    check(parsedXlsx.rows.size == 4, "xlsx 行数正确")

    val xlsxImport = BillImporter.parse(xlsx, "WPS导出.xlsx", "generic", context())
    check(xlsxImport.candidates.size == 1, "xlsx 目标自定义工作表只导入有效行")
    check(xlsxImport.candidates.single().amount == 12345L, "xlsx 金额按文本转分")
    check(
        xlsxImport.failures.any { it.reason.contains("Excel 日期格式") },
        "xlsx 日期序列号逐行报错"
    )
    check(
        xlsxImport.failures.any { it.kind == ImportFailureKind.ACCOUNT },
        "xlsx 账户不匹配逐行报错"
    )
    check(xlsxImport.format == ImportFormatKind.STANDARD, "xlsx 标准表头识别")

    expectFormatError("xlsx 拒绝 DOCTYPE 实体") {
        val hostile = buildXlsx(
            workbookXml().replaceFirst(
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?>",
                "<?xml version=\"1.0\" encoding=\"UTF-8\"?><!DOCTYPE workbook SYSTEM \"x.dtd\">"
            ),
            relsXml(), sharedXml(), "xl/worksheets/custom.xml", inlineXlsxSheet()
        )
        TableParser.parse(hostile, "hostile.xlsx")
    }

    println("\n构造样本解析与映射验证通过：$checks 项。真实微信/支付宝/Excel/WPS 导出样本与真机导入未执行。")
}
