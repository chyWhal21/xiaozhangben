package acceptance

import com.xiaozhangben.ledger.util.parseYuanToCents
import com.xiaozhangben.ledger.util.plainYuan

private var formatChecks = 0
private fun formatCheck(value: Boolean, name: String) {
    if (!value) throw AssertionError(name)
    formatChecks++
    println("[通过] $name")
}

fun main() {
    formatCheck(plainYuan(0) == "0.00", "plainYuan 零金额")
    formatCheck(plainYuan(1) == "0.01", "plainYuan 一分钱")
    formatCheck(plainYuan(123456) == "1234.56", "plainYuan 不产生千分位")
    formatCheck(plainYuan(-100000) == "-1000.00", "plainYuan 负一千元")
    formatCheck(plainYuan(Long.MIN_VALUE) == "-92233720368547758.08", "plainYuan Long.MIN_VALUE 不溢出")

    val valid = mapOf(
        "1,234.56" to 123456L,
        "1，234.56" to 123456L,
        "¥+1234.5" to 123450L,
        "+¥1234.5" to 123450L,
        "￥1,234.56" to 123456L,
        "-¥1000" to -100000L,
        "-1000" to -100000L,
        ".5" to 50L,
        "1." to 100L,
        "  0.01  " to 1L,
        "+0" to 0L,
        "92233720368547758.07" to Long.MAX_VALUE,
        "-92233720368547758.08" to Long.MIN_VALUE
    )
    valid.forEach { (input, expected) ->
        formatCheck(parseYuanToCents(input) == expected, "解析有效金额 [$input]")
    }

    listOf("", " ", ".", "abc", "1.2.3", "1.234", "-+1", "+-1", "1 2", "--1", "¥",
        "1,2", "12,34.56", "1¥2", "1,23,456", "1,234,56", "1234,567", "¥¥1", "+¥¥1",
        "92233720368547758.08", "-92233720368547758.09").forEach { input ->
        formatCheck(parseYuanToCents(input) == null, "拒绝非法或溢出金额 [$input]")
    }

    listOf(99999L, 100000L, 123456L, 1234567L, -100000L, Long.MAX_VALUE, Long.MIN_VALUE).forEach { cents ->
        formatCheck(parseYuanToCents(plainYuan(cents)) == cents, "金额回填解析往返 [$cents]")
    }
    println("\n真实 Format.kt 金额验证通过：$formatChecks 项。")
}
