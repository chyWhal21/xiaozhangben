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

    fun testConnection(config: AiConfig, apiKey: String) {
        validateAiConfig(config)?.let { throw IllegalArgumentException(it) }
        if (apiKey.isBlank()) throw IllegalArgumentException("请先填写 API Key")
        Http.getText(
            endpoint(config.baseUrl, "models"),
            headers = mapOf("Authorization" to "Bearer $apiKey")
        )
    }

    fun recognizeImage(config: AiConfig, apiKey: String, jpegBase64: String): String {
        validateRequest(config, apiKey)
        val userContent = buildJsonArray {
            addJsonObject {
                put("type", "text")
                put("text", OCR_INSTRUCTION)
            }
            addJsonObject {
                put("type", "image_url")
                putJsonObject("image_url") {
                    put("url", "data:image/jpeg;base64,$jpegBase64")
                }
            }
        }
        return chat(config, apiKey, OCR_SYSTEM_PROMPT, userContent)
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
        if (start < 0 || end <= start) throw IllegalArgumentException("AI 返回内容不是 JSON")
        return value.substring(start, end + 1)
    }

    private fun validateRequest(config: AiConfig, apiKey: String) {
        validateAiConfig(config)?.let { throw IllegalArgumentException(it) }
        if (apiKey.isBlank()) throw IllegalArgumentException("请先配置 API Key")
    }

    private fun chat(
        config: AiConfig,
        apiKey: String,
        systemPrompt: String,
        userContent: JsonElement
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
            body = body.toString()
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

    private const val OCR_SYSTEM_PROMPT =
        "你是账单截图识别助手。只输出严格 JSON，不要 Markdown，不要解释。格式：" +
            "{\"transactions\":[{\"date\":\"YYYY-MM-DD\",\"amount\":126.10," +
            "\"kind\":\"expense\",\"merchant\":\"商户或备注\",\"suggestCategory\":\"购物\"}]}。" +
            "amount 必须是正数，不得猜测；date 必须来自截图。无法确定的记录不要输出。支出用 expense，收入用 income。"

    private const val OCR_INSTRUCTION =
        "识别这张账单截图中的所有交易，严格按系统要求的 JSON 返回。不要编造看不到的字段。"

    private const val TABLE_MAPPING_SYSTEM_PROMPT =
        "你是表格列映射助手。只输出严格 JSON，不要 Markdown，不要解释。"

    private const val TABLE_MAPPING_INSTRUCTION =
        "请识别下面制表符分隔表格的列映射。返回 0 基列索引：\n" +
            "{\"headerRow\":0,\"date\":0,\"direction\":1,\"amount\":2," +
            "\"category\":3,\"note\":4,\"account\":5}\n" +
            "date/金额/收支列必须存在；分类、备注、账户找不到时填 null。" +
            "方向列应表示支出/收入，不能是交易类型描述。headerRow 是表头所在行号。"
}
