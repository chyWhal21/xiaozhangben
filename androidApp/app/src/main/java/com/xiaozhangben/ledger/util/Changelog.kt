package com.xiaozhangben.ledger.util

/**
 * 一个版本的更新内容。
 *
 * 6.0.1 起统一按「新增 / 优化 / 修复」三段展示，每条一句话；
 * 6.0.0 及更早版本保留原来的平铺列表（[highlights]）。
 */
data class ChangelogEntry(
    val versionName: String,
    val versionCode: Int,
    val added: List<String> = emptyList(),
    val improved: List<String> = emptyList(),
    val fixed: List<String> = emptyList(),
    val highlights: List<String> = emptyList()
) {
    val sections: List<Pair<String, List<String>>>
        get() {
            val list = mutableListOf<Pair<String, List<String>>>()
            if (added.isNotEmpty()) list += "新增" to added
            if (improved.isNotEmpty()) list += "优化" to improved
            if (fixed.isNotEmpty()) list += "修复" to fixed
            if (list.isEmpty() && highlights.isNotEmpty()) list += "更新内容" to highlights
            return list
        }
}

/**
 * 内置更新日志。每个发布版本在这里加一条，最新的放最前面。
 *
 * 更新后首次进入时，会读取当前安装版本的 versionCode 对应的条目并弹窗；
 * “关于”页也可以打开完整的更新日志页面。
 */
object Changelog {

    val entries: List<ChangelogEntry> = listOf(
        ChangelogEntry(
            versionName = "6.0.1",
            versionCode = 601,
            added = listOf(
                "首页预算栏下方新增账户余额预览，点卡片可进入账户管理。",
                "记账页新增返回按钮，返回时保留已填内容。",
                "更新后首次进入会弹窗显示本次更新内容。",
                "关于页新增「查看更新日志」入口。"
            ),
            improved = listOf(
                "「＋」会记住首次选择，之后短按直接进入，长按可随时切换，默认方式可在设置中修改。",
                "AI 导入查重放宽：同账户金额或多笔合计相同即提示重复，备注不再参与判断。",
                "AI 核对页默认勾选可导入项。"
            ),
            fixed = listOf(
                "修复「记账默认方式」弹窗只显示说明、没有选项的问题。"
            )
        ),
        ChangelogEntry(
            versionName = "6.0.0",
            versionCode = 600,
            highlights = listOf(
                "多账本：日常、旅游等可分开统计，账户余额仍为全局合计",
                "月度预算：支持全局预算和分账本预算，首页与统计页显示进度、剩余和超支提醒",
                "账单导入：自动识别微信、支付宝或标准表格；无法识别时可用 AI 列映射",
                "AI 识别截图与 AI 表格列映射，核对页可统一账户并重新查重",
                "应用内检查更新：默认 GitHub 更新源，冷启动自动检查一次，下载前后校验 SHA-256 与 APK 签名",
                "全局视图也可以记账；统计页预算跟随浏览月份；设置子页保留底部加号",
                "修复编辑账户导致余额异常、账单多选误保存、截图无法打开等问题"
            )
        )
    )

    fun forVersion(versionCode: Int): ChangelogEntry? =
        entries.firstOrNull { it.versionCode == versionCode }

    /** 某一条目的纯文本（用于弹窗与日志页）。 */
    fun textOf(entry: ChangelogEntry): String = buildString {
        entry.sections.forEachIndexed { index, (title, items) ->
            if (index > 0) append('\n')
            append(title).append('\n')
            items.forEach { append("· ").append(it).append('\n') }
        }
    }.trimEnd()

    /** 关于页“更新日志”的完整文本。 */
    fun allText(): String = buildString {
        append("小账本 更新日志")
        entries.forEach { entry ->
            append("\n\n").append(entry.versionName)
                .append("（versionCode ").append(entry.versionCode).append("）\n")
            append(textOf(entry))
        }
    }
}
