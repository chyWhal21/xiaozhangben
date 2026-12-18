package com.xiaozhangben.ledger.util

import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

class UpdateFormatException(message: String, cause: Throwable? = null) :
    Exception(message, cause)

data class UpdateManifest(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String,
    val notes: String,
    /** v6.0.2：可选安装包字节数；缺失、类型不对、负数或异常大时按缺失处理（null）。 */
    val size: Long? = null
)

/** 50 MB 下载硬上限，Content-Length 与实际字节数都检查。 */
const val UPDATE_MAX_BYTES = 50L * 1024L * 1024L

/** 更新信息解析与版本策略；不依赖 Android，便于 JVM 验证。 */
object UpdateManifestCodec {

    private val json = Json { ignoreUnknownKeys = true }
    private val sha256Pattern = Regex("^[0-9a-fA-F]{64}$")

    fun parse(text: String): UpdateManifest {
        val root = try {
            json.parseToJsonElement(text) as? JsonObject
                ?: throw UpdateFormatException("更新信息必须是 JSON 对象")
        } catch (e: UpdateFormatException) {
            throw e
        } catch (e: Exception) {
            throw UpdateFormatException("更新信息不是合法 JSON", e)
        }

        val versionCodeElement = root["versionCode"] as? JsonPrimitive
            ?: throw UpdateFormatException("缺少 versionCode")
        if (versionCodeElement.isString) {
            throw UpdateFormatException("versionCode 必须是整数，不能是字符串")
        }
        val versionCode = versionCodeElement.contentOrNull?.toIntOrNull()
            ?: throw UpdateFormatException("versionCode 必须是 32 位整数")
        if (versionCode <= 0) throw UpdateFormatException("versionCode 必须大于 0")

        val versionName = requiredString(root, "versionName")
        val downloadUrl = requireHttpsUrl(requiredString(root, "downloadUrl"), "downloadUrl")
        val sha256 = requiredString(root, "sha256").lowercase()
        if (!sha256Pattern.matches(sha256)) {
            throw UpdateFormatException("sha256 必须是 64 位十六进制字符串")
        }
        val notes = requiredString(root, "notes", allowBlank = true)
        return UpdateManifest(versionCode, versionName, downloadUrl, sha256, notes, parseOptionalSize(root["size"]))
    }

    /**
     * size 是可选增强字段：任何异常都降级为 null，绝不能让一个仅用于展示的字段拖垮整次检查。
     * 非负整数（字节）且不超过下载硬上限才接受；字符串、小数、负数、溢出和异常大值均视为缺失。
     */
    fun parseOptionalSize(element: kotlinx.serialization.json.JsonElement?): Long? {
        val primitive = element as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        val content = primitive.contentOrNull ?: return null
        if (!Regex("^\\d+$").matches(content)) return null
        val value = content.toLongOrNull() ?: return null
        if (value < 0L || value > UPDATE_MAX_BYTES) return null
        return value
    }

    /** 更新源与下载地址都必须显式使用 HTTPS，不允许 HTTP。 */
    fun requireHttpsUrl(raw: String, fieldName: String): String {
        val value = raw.trim()
        if (!value.startsWith("https://", ignoreCase = true)) {
            throw UpdateFormatException("$fieldName 必须使用 HTTPS")
        }
        val uri = try {
            URI(value)
        } catch (e: Exception) {
            throw UpdateFormatException("$fieldName 不是合法网址", e)
        }
        if (!uri.scheme.equals("https", ignoreCase = true) || uri.host.isNullOrBlank()) {
            throw UpdateFormatException("$fieldName 必须使用 HTTPS")
        }
        if (uri.userInfo != null) {
            throw UpdateFormatException("$fieldName 不允许包含账号密码")
        }
        return value
    }

    fun isNewer(manifest: UpdateManifest, currentVersionCode: Int): Boolean =
        manifest.versionCode > currentVersionCode

    fun formatBytes(bytes: Long?): String {
        if (bytes == null || bytes <= 0L) return "大小未知"
        val mb = bytes / (1024.0 * 1024.0)
        return if (mb >= 1.0) {
            String.format(java.util.Locale.US, "%.2f MB", mb)
        } else {
            String.format(java.util.Locale.US, "%.1f KB", bytes / 1024.0)
        }
    }

    private fun requiredString(
        root: JsonObject,
        key: String,
        allowBlank: Boolean = false
    ): String {
        val element = root[key] as? JsonPrimitive
            ?: throw UpdateFormatException("缺少 $key")
        if (!element.isString) throw UpdateFormatException("$key 必须是字符串")
        val value = element.content
        if (!allowBlank && value.isBlank()) {
            throw UpdateFormatException("$key 不能为空")
        }
        return value
    }
}

/** 网络错误只按可证实的原因分类，不猜测“被墙”。 */
fun updateErrorMessage(error: Throwable): String = when (error) {
    is UpdateFormatException -> error.message ?: "更新信息格式错误"
    is HttpException -> when (error.kind) {
        HttpErrorKind.DNS -> "无法连接更新服务器（域名解析失败），请检查网络后重试"
        HttpErrorKind.TIMEOUT -> "连接更新服务器超时，可能是网络不稳定"
        HttpErrorKind.IO -> "网络请求失败：${error.message ?: "IO 错误"}"
        HttpErrorKind.CANCELLED -> "请求已取消"
        HttpErrorKind.HTTP -> if (error.statusCode == 404) {
            "更新信息不存在（可能尚未发布）"
        } else {
            "更新服务器返回错误：${error.message ?: "HTTP 错误"}"
        }
    }
    else -> "更新失败：${error.message ?: error.javaClass.simpleName}"
}
