package com.xiaozhangben.ledger.data

import kotlinx.serialization.Serializable

/*
 * 数据模型：与网页版 ledger-web 完全一致。
 * 金额一律以“分”为整数存储；时间为 ISO-8601 UTC 字符串。
 * 字段顺序即备份 JSON 的序列化顺序（与网页版 JSON.stringify 保持兼容）。
 */

@Serializable
data class Account(
    val id: String,
    val name: String,
    val type: String,
    val initBalance: Long,
    val sort: Int,
    val createdAt: String,
    val updatedAt: String
)

@Serializable
data class Category(
    val id: String,
    val name: String,
    val icon: String,
    val kind: String,
    val preset: Boolean,
    val sort: Int,
    val createdAt: String,
    val updatedAt: String
)

@Serializable
data class LedgerBook(
    val id: String,
    val name: String,
    val isDefault: Boolean,
    val sort: Int,
    val createdAt: String,
    val updatedAt: String
)

@Serializable
data class Transaction(
    val id: String,
    val kind: String,
    val amount: Long,
    val categoryId: String,
    val fromAccountId: String,
    val toAccountId: String,
    val date: String,
    val note: String,
    val createdAt: String,
    val updatedAt: String,
    // 默认值保证 v1 备份缺少这两个字段时仍可反序列化。
    val ledgerId: String = "",
    val sort: Int = 0
)

/* 数据库行（不进备份文件） */
data class SyncHistoryRow(
    val id: String,
    val at: String,
    val direction: String,
    val mode: String,
    val added: Int,
    val updated: Int,
    val skipped: Int,
    val removed: Int,
    val deviceId: String,
    val exportedAt: String
)

data class AutoBackupRow(
    val id: String,
    val at: String,
    val checksum: String,
    val data: String
)

/* ---------- 常量（与网页版一致） ---------- */

data class AccountType(val v: String, val n: String, val e: String)

val ACCOUNT_TYPES = listOf(
    AccountType("cash", "现金", "💵"),
    AccountType("card", "银行卡", "💳"),
    AccountType("wechat", "微信", "📱"),
    AccountType("alipay", "支付宝", "🅰️"),
    AccountType("other", "其他", "👛")
)

data class PresetCategory(val name: String, val icon: String, val kind: String)

val PRESET_CATEGORIES = listOf(
    PresetCategory("餐饮", "🍜", "expense"),
    PresetCategory("交通", "🚌", "expense"),
    PresetCategory("购物", "🛒", "expense"),
    PresetCategory("居住", "🏠", "expense"),
    PresetCategory("娱乐", "🎮", "expense"),
    PresetCategory("医疗", "💊", "expense"),
    PresetCategory("教育", "📚", "expense"),
    PresetCategory("通讯", "📱", "expense"),
    PresetCategory("人情", "🎁", "expense"),
    PresetCategory("其他", "🧾", "expense"),
    PresetCategory("工资", "💰", "income"),
    PresetCategory("奖金", "🎉", "income"),
    PresetCategory("理财", "📈", "income"),
    PresetCategory("兼职", "💼", "income"),
    PresetCategory("红包", "🧧", "income"),
    PresetCategory("其他", "💵", "income")
)

@Serializable
data class Template(val n: String, val a: Long, /** 分类 ID；旧 JSON 没有 c 时默认为空串。 */ val c: String = "")

/** 每月自动记账规则；存于 settings 的 recurringRules JSON 数组，不新增数据库表。 */
@Serializable
data class RecurringRule(
    val id: String,
    val kind: String,
    val amount: Long,
    val categoryId: String,
    val accountId: String,
    val ledgerId: String,
    val note: String = "",
    val day: Int,
    val enabled: Boolean = true,
    val startMonth: String,
    val activeFromMonth: String,
    val lastGeneratedMonth: String = ""
)

/** 快捷项显式保存的分类是否失效（不存在或收支类型已变）；预设/旧模板 c 为空不算失效。 */
fun templateCategoryInvalid(t: Template, kind: String, categories: List<Category>): Boolean =
    t.c.isNotBlank() && categories.none { it.id == t.c && it.kind == kind }

/**
 * 点击/展示快捷项时解析分类：
 * 1) c 存在且 kind 相符 → 用它；2) 否则沿用 TEMPLATE_CATEGORY 名称映射；
 * 3) 都没有 → null（点击时保留用户当前分类，不强行覆盖）。
 */
fun resolveTemplateCategory(t: Template, kind: String, categories: List<Category>): Category? {
    if (t.c.isNotBlank()) {
        categories.firstOrNull { it.id == t.c && it.kind == kind }?.let { return it }
    }
    val mappedName = TEMPLATE_CATEGORY[t.n] ?: return null
    return categories.firstOrNull { it.kind == kind && it.name == mappedName }
}

/*
 * 快捷填入模板 → 默认分类 的对应关系。
 *
 * 为什么需要这张表（v4.2.1 修复）：
 * 原来的逻辑是"拿模板名去分类列表里找同名分类"，找不到就回退到列表第一个。
 * 但模板名（早餐/公交/房租…）和默认分类名（餐饮/交通/居住…）本来就不是一回事，
 * 结果 14 个模板里有 12 个都错误地落到了"餐饮"（或收入里的"工资"）。
 * 例：点「公交」本来想记交通，分类却变成餐饮。
 *
 * 现在改成显式映射，不依赖名称巧合。用户改分类名也不影响这里
 * （映射的是默认分类名，改名后若匹配不到则保留用户当前选择，不强行覆盖）。
 */
val TEMPLATE_CATEGORY: Map<String, String> = mapOf(
    "早餐" to "餐饮", "午餐" to "餐饮", "晚餐" to "餐饮", "咖啡" to "餐饮",
    "公交" to "交通", "地铁" to "交通", "打车" to "交通", "加油" to "交通",
    "话费" to "通讯", "水电" to "居住", "房租" to "居住",
    "理财收益" to "理财"
)

val TEMPLATES = mapOf(
    "expense" to listOf(
        Template("早餐", 1500), Template("午餐", 2500), Template("晚餐", 3000), Template("咖啡", 1800),
        Template("公交", 200), Template("地铁", 400), Template("打车", 2500), Template("加油", 30000),
        Template("话费", 5000), Template("水电", 20000), Template("房租", 250000)
    ),
    "income" to listOf(
        Template("工资", 0), Template("红包", 10000), Template("理财收益", 0)
    )
)
