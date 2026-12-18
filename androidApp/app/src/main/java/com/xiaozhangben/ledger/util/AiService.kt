package com.xiaozhangben.ledger.util

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

data class AiProviderPreset(
    val id: String,
    val name: String,
    val baseUrl: String,
    val model: String
)

data class AiConfig(
    val providerId: String,
    val baseUrl: String,
    val model: String
) {
    val providerName: String
        get() = aiProviderPreset(providerId)?.name ?: "自定义"
}

val AI_PROVIDER_PRESETS = listOf(
    AiProviderPreset("openai", "OpenAI", "https://api.openai.com/v1", "gpt-4o"),
    AiProviderPreset("deepseek", "DeepSeek", "https://api.deepseek.com/v1", "deepseek-v4-flash-vision-exp"),
    AiProviderPreset("kimi", "Kimi", "https://api.moonshot.cn/v1", "kimi-k3.1-pro"),
    AiProviderPreset(
        "qwen", "通义千问",
        "https://dashscope.aliyuncs.com/compatible-mode/v1", "qwen3-vl-plus"
    ),
    AiProviderPreset("glm", "智谱 GLM", "https://open.bigmodel.cn/api/paas/v4", "glm-4v-plus"),
    AiProviderPreset("doubao", "豆包", "", ""),
    AiProviderPreset("custom", "自定义", "", "")
)

fun aiProviderPreset(id: String): AiProviderPreset? = AI_PROVIDER_PRESETS.find { it.id == id }

fun validateAiConfig(config: AiConfig): String? {
    if (!config.baseUrl.startsWith("https://") && !config.baseUrl.startsWith("http://")) {
        return "接口地址必须以 http:// 或 https:// 开头"
    }
    if (config.model.isBlank()) return "请填写模型名"
    return null
}

object AiService {

    private val json = Json { ignoreUnknownKeys = true }

    /** AI 视觉请求：连接短超时，读超时放宽到 120 秒，上传阶段单独 60 秒看门狗，可取消。 */
    const val AI_CONNECT_TIMEOUT_MS = 10_000
    const val AI_READ_TIMEOUT_MS = 120_000
    const val AI_UPLOAD_TIMEOUT_MS = 60_000

    fun testConnection(config: AiConfig, apiKey: String) {
        validateAiConfig(config)?.let { throw IllegalArgumentException(it) }
        if (apiKey.isBlank()) throw IllegalArgumentException("请先填写 API Key")
        Http.getText(
            endpoint(config.baseUrl, "models"),
            headers = mapOf("Authorization" to "Bearer $apiKey")
        )
    }

    fun recognizeImage(
        config: AiConfig,
        apiKey: String,
        jpegBase64: String,
        recognitionDate: String = todayStr(),
        categories: List<ImportCategoryRef> = emptyList(),
        segment: Int = 0,
        totalSegments: Int = 1,
        cancellation: HttpCallControl? = null
    ): String {
        validateRequest(config, apiKey)
        if (cancellation?.isCancelled == true) throw HttpException(HttpErrorKind.CANCELLED, "请求已取消")
        val userContent = buildJsonArray {
            addJsonObject {
                put("type", "text")
                put("text", ocrInstruction(recognitionDate, segment, totalSegments))
            }
            addJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") {
                    put("url", "data:image/jpeg;base64,$jpegBase64")
                }
            }
        }
        val systemPrompt = ocrSystemPrompt(recognitionDate, categories, segment, totalSegments)
        return chat(
            config, apiKey, systemPrompt, userContent,
            readTimeoutMs = AI_READ_TIMEOUT_MS,
            uploadTimeoutMs = AI_UPLOAD_TIMEOUT_MS,
            cancellation = cancellation
        )
    }

    fun mapTableColumns(
        config: AiConfig,
        apiKey: String,
        previewText: String
    ): String {
        validateRequest(config, apiKey)
        val content = buildString {
            append(TABLE_MAPPING_INSTRUCTION)
            append("\n\n表格预览（制表符分隔）：\n")
            append(previewText)
        }
        return chat(config, apiKey, TABLE_MAPPING_SYSTEM_PROMPT, JsonPrimitive(content))
    }

    /** 去掉代码围栏并取第一个 { 到最后一个 }，不改动内容数值。 */
    fun extractJson(text: String): String {
        var value = text.trim()
        if (value.startsWith("```")) {
            value = value.removePrefix("```json").removePrefix("```JSON").removePrefix("```")
            val fence = value.lastIndexOf("```")
            if (fence >= 0) value = value.substring(0, fence)
            value = value.trim()
        }
        val start = value.indexOf('{')
        val end = value.lastIndexOf('}')
        if (start >= 0 && end > start) return value.substring(start, end + 1)
        val arrayStart = value.indexOf('[')
        val arrayEnd = value.lastIndexOf(']')
        if (arrayStart >= 0 && arrayEnd > arrayStart) return value.substring(arrayStart, arrayEnd + 1)
        throw IllegalArgumentException("AI 返回内容不是 JSON")
    }

    private fun validateRequest(config: AiConfig, apiKey: String) {
        validateAiConfig(config)?.let { throw IllegalArgumentException(it) }
        if (apiKey.isBlank()) throw IllegalArgumentException("请先配置 API Key")
    }

    private fun chat(
        config: AiConfig,
        apiKey: String,
        systemPrompt: String,
        userContent: JsonElement,
        readTimeoutMs: Int = HttpDefaults.READ_TIMEOUT_MS,
        uploadTimeoutMs: Int = 0,
        cancellation: HttpCallControl? = null
    ): String {
        val body = buildJsonObject {
            put("model", config.model.trim())
            put("temperature", 0)
            putJsonArray("messages") {
                addJsonObject {
                    put("role", "system")
                    put("content", systemPrompt)
                }
                addJsonObject {
                    put("role", "user")
                    put("content", userContent)
                }
            }
        }
        val response = Http.postJson(
            endpoint(config.baseUrl, "chat/completions"),
            headers = mapOf(
                "Authorization" to "Bearer $apiKey",
                "Content-Type" to "application/json; charset=utf-8"
            ),
            body = body.toString(),
            timeoutMs = AI_CONNECT_TIMEOUT_MS,
            readTimeoutMs = readTimeoutMs,
            uploadTimeoutMs = uploadTimeoutMs,
            cancellation = cancellation
        )
        return parseContent(response)
    }

    private fun parseContent(response: String): String {
        val root = try {
            json.parseToJsonElement(response).jsonObject
        } catch (_: Exception) {
            throw IllegalArgumentException("AI 返回内容不是有效 JSON")
        }
        root["error"]?.let { error ->
            val message = (error as? JsonObject)
                ?.get("message")?.jsonPrimitive?.contentOrNull
                ?: error.toString().take(200)
            throw IllegalArgumentException("AI 服务返回错误：$message")
        }
        val choices = root["choices"] as? JsonArray
            ?: throw IllegalArgumentException("AI 返回缺少 choices")
        val message = choices.firstOrNull()?.jsonObject?.get("message") as? JsonObject
            ?: throw IllegalArgumentException("AI 返回缺少 message")
        val content = message["content"]
        val text = when (content) {
            is JsonPrimitive -> content.contentOrNull.orEmpty()
            is JsonArray -> content.joinToString("") { part ->
                val obj = part as? JsonObject ?: return@joinToString ""
                when (val value = obj["text"]) {
                    is JsonPrimitive -> value.contentOrNull.orEmpty()
                    else -> ""
                }
            }
            else -> ""
        }
        if (text.isBlank()) throw IllegalArgumentException("AI 返回内容为空")
        return text
    }

    private fun endpoint(baseUrl: String, path: String): String =
        baseUrl.trim().trimEnd('/') + "/" + path.trimStart('/')

    /** 视觉识别系统提示词：固定识别日期、本地分类、结构化字段与“不确定就留空并标记”。 */
    fun ocrSystemPrompt(
        recognitionDate: String,
        categories: List<ImportCategoryRef>,
        segment: Int = 0,
        totalSegments: Int = 1
    ): String {
        val expense = categories.filter { it.kind == "expense" }.map { it.name }.distinct()
        val income = categories.filter { it.kind == "income" }.map { it.name }.distinct()
        val segmentLine = if (totalSegments > 1 && segment > 0) {
            "这是长截图分段识别的第 $segment / $totalSegments 段；只提取本段图中可辨认的交易，不要重复输出其他段，本段边缘被截断看不全的交易也照常保留并标记不确定字段。"
        } else ""
        return buildString {
            append("你是账单截图识别助手。只输出严格 JSON，不要 Markdown，不要解释。")
            append("格式：{\"transactions\":[{")
            append("\"date\":\"YYYY-MM-DD 或空串\",\"time\":\"HH:mm 或空串\",\"amount\":正数,\"rawAmount\":\"原始金额字符串\",")
            append("\"rawDate\":\"原始日期文本\",\"kind\":\"expense/income/unknown\",")
            append("\"specialType\":\"normal/refund/reversal/unknown\",\"merchant\":\"商户或交易对方\",")
            append("\"note\":\"备注或商品说明\",\"suggestCategory\":\"本地分类名\",\"account\":\"截图里的支付账户，仅作参考\",")
            append("\"uncertainFields\":[\"date\",\"amount\",\"kind\"]}]}。\n")
            append("识别日期 recognitionDate=$recognitionDate（同一次识别的全部分段共用）。\n")
            append("本地支出分类：").append(if (expense.isEmpty()) "（未提供）" else expense.joinToString("、")).append("。\n")
            append("本地收入分类：").append(if (income.isEmpty()) "（未提供）" else income.joinToString("、")).append("。\n")
            append("要求：\n")
            append("1. 尽量识别所有可辨认交易，不因某个字段不明确就整条丢弃；不确定的字段留空/标记并写入 uncertainFields，不能编造。\n")
            append("2. 金额统一输出正数；原始正负号只写入 rawAmount 作辅助证据，不能只凭正负号猜收支。\n")
            append("3. 日期分组标题下的行继承该分组日期。只有月日没有年份时，结合截图内其他日期推断并输出完整日期；无法可靠确定年份时 date 留空、rawDate 保留原文、uncertainFields 含 date，绝不擅自补当前年份。\n")
            append("4. 截图写“今天/昨天”时，先看截图内部日期分组、账单周期和相邻交易日期判断上下文；只有上下文明确指向当前账单日期时才结合 recognitionDate 换算。若像历史截图且缺可靠锚点，不要机械换算：date 留空并在 uncertainFields 写 date。\n")
            append("5. 收支优先看截图文字/交易类型（支出/收入/收款/付款等）。无法判断时 kind 用 unknown 并写入 uncertainFields。refund/reversal 等退回、撤销、冲正用 specialType 单独标记，kind 可为 unknown。\n")
            append("6. 分类优先从上面本地分类中选择并原样输出名称，不能创造新分类；不确定可留空。\n")
            append("7. account 只填截图里显示的支付方式/账户名供参考，不要决定最终入账账户。\n")
            append("8. 不要把账单余额、账户余额、累计金额、日期标题、支付渠道当成交易。不要输出 confidence。\n")
            if (segmentLine.isNotBlank()) append(segmentLine).append('\n')
        }
    }

    private fun ocrInstruction(recognitionDate: String, segment: Int, totalSegments: Int): String =
        "识别这张账单截图中的所有交易，严格按系统要求的 JSON 返回。识别日期是 $recognitionDate。" +
            (if (totalSegments > 1 && segment > 0) "本图是第 $segment/$totalSegments 段，只提取本段可见交易。" else "") +
            "不确定的字段留空并写入 uncertainFields，不要编造，也不要整条丢弃。"

    private const val TABLE_MAPPING_SYSTEM_PROMPT =
        "你是表格列映射助手。只输出严格 JSON，不要 Markdown，不要解释。"

    private const val TABLE_MAPPING_INSTRUCTION =
        "请识别下面制表符分隔表格的列映射。返回 0 基列索引：\n" +
            "{\"headerRow\":0,\"date\":0,\"direction\":1,\"amount\":2," +
            "\"category\":3,\"note\":4,\"account\":5}\n" +
            "date/金额/收支列必须存在；分类、备注、账户找不到时填 null。" +
            "方向列应表示支出/收入，不能是交易类型描述。headerRow 是表头所在行号。"
}

private object HttpDefaults {
    const val READ_TIMEOUT_MS = 30_000
}
