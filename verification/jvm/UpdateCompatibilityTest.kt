package acceptance

import com.sun.net.httpserver.HttpServer
import com.xiaozhangben.ledger.util.Http
import com.xiaozhangben.ledger.util.HttpErrorKind
import com.xiaozhangben.ledger.util.HttpException
import com.xiaozhangben.ledger.util.UpdateFormatException
import com.xiaozhangben.ledger.util.UpdateManifestCodec
import com.xiaozhangben.ledger.util.updateErrorMessage
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest

private var checks = 0

private fun check(value: Boolean, name: String) {
    if (!value) throw AssertionError(name)
    checks++
    println("[通过] $name")
}

private fun expectFailure(name: String, block: () -> Unit): Exception {
    try {
        block()
        throw AssertionError("$name：预期失败但成功")
    } catch (e: Exception) {
        checks++
        println("[通过] $name")
        return e
    }
}

private fun sha256(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
    .digest(bytes)
    .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

fun main() {
    val validJson = """
        {
          "versionCode": 600,
          "versionName": "6.0.0",
          "downloadUrl": "https://github.com/acme/xiaozhangben/releases/download/v6.0.0/app.apk",
          "sha256": "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789",
          "notes": "更新说明"
        }
    """.trimIndent()
    val manifest = UpdateManifestCodec.parse(validJson)
    check(manifest.versionCode == 600, "严格解析 versionCode")
    check(manifest.versionName == "6.0.0", "严格解析 versionName")
    check(manifest.sha256 ==
        "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
        "SHA-256 统一小写")
    check(manifest.notes == "更新说明", "严格解析 notes")
    check(UpdateManifestCodec.isNewer(manifest, 560), "600 高于当前 560")
    check(!UpdateManifestCodec.isNewer(manifest, 600), "相同版本不算更新")
    check(!UpdateManifestCodec.isNewer(manifest, 601), "低版本不算更新")
    check(UpdateManifestCodec.formatBytes(6_500_000L).contains("MB"), "安装包大小格式化")

    expectFailure("缺失 versionName 拒绝") {
        UpdateManifestCodec.parse(validJson.replace("\"versionName\": \"6.0.0\",", ""))
    }
    expectFailure("versionCode 字符串拒绝") {
        UpdateManifestCodec.parse(validJson.replace("\"versionCode\": 600", "\"versionCode\": \"600\""))
    }
    expectFailure("versionCode 小数拒绝") {
        UpdateManifestCodec.parse(validJson.replace("\"versionCode\": 600", "\"versionCode\": 600.5"))
    }
    expectFailure("sha256 位数不对拒绝") {
        UpdateManifestCodec.parse(validJson.replace(
            "ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789ABCDEF0123456789",
            "1234"
        ))
    }
    expectFailure("downloadUrl 为 HTTP 拒绝") {
        UpdateManifestCodec.parse(validJson.replace(
            "https://github.com/acme/", "http://github.com/acme/"
        ))
    }
    expectFailure("downloadUrl 不是 https 域名拒绝") {
        UpdateManifestCodec.parse(validJson.replace(
            "https://github.com/acme/", "https:///acme/"
        ))
    }
    expectFailure("notes 类型错误拒绝") {
        UpdateManifestCodec.parse(validJson.replace("\"notes\": \"更新说明\"", "\"notes\": 1"))
    }
    expectFailure("更新源 HTTP 拒绝") {
        UpdateManifestCodec.requireHttpsUrl("http://example.com/update.json", "更新源地址")
    }
    val dnsError = updateErrorMessage(HttpException(HttpErrorKind.DNS, "x"))
    check(dnsError == "无法连接更新服务器（域名解析失败），请检查网络后重试", "DNS 文案")
    val timeoutError = updateErrorMessage(HttpException(HttpErrorKind.TIMEOUT, "x"))
    check(timeoutError == "连接更新服务器超时，可能是网络不稳定", "超时文案")
    val notFound = HttpException(HttpErrorKind.HTTP, "HTTP 404", statusCode = 404)
    check(updateErrorMessage(notFound) == "更新信息不存在（可能尚未发布）", "404 文案")

    val payload = ByteArray(80_000) { ((it * 31) and 0xFF).toByte() }
    val payloadSha = sha256(payload)
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/apk") { exchange ->
        exchange.sendResponseHeaders(200, payload.size.toLong())
        exchange.responseBody.use { it.write(payload) }
    }
    server.createContext("/head") { exchange ->
        exchange.responseHeaders.add("Content-Length", payload.size.toString())
        exchange.sendResponseHeaders(200, -1)
        exchange.close()
    }
    server.createContext("/notfound") { exchange ->
        val body = "missing".toByteArray()
        exchange.sendResponseHeaders(404, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }
    server.start()
    val tempDir = Files.createTempDirectory("xzb-update-test").toFile()
    try {
        val base = "http://127.0.0.1:${server.address.port}"
        check(Http.headContentLength("$base/head") == payload.size.toLong(), "HEAD 获取包大小")
        val target = File(tempDir, "download.apk")
        var lastProgress = -1L
        var contentLength = -1L
        val result = Http.downloadToFile("$base/apk", target, 1024 * 1024) { done, total ->
            lastProgress = done
            if (total != null) contentLength = total
        }
        check(target.isFile, "下载文件写入")
        check(result.bytes == payload.size.toLong(), "下载字节数正确")
        check(result.sha256 == payloadSha, "下载计算 SHA-256 正确")
        check(lastProgress == payload.size.toLong(), "下载进度到达 100%")
        check(contentLength == payload.size.toLong(), "下载读取 Content-Length")

        val tooLarge = File(tempDir, "too-large.apk.part")
        val sizeError = expectFailure("超过大小上限中止") {
            Http.downloadToFile("$base/apk", tooLarge, 1024) { _, _ -> }
        }
        check(sizeError is HttpException, "超限抛出 HttpException")
        check(!tooLarge.exists(), "超限临时文件删除")

        val missing = File(tempDir, "missing.apk.part")
        val notFoundError = expectFailure("下载 404 失败") {
            Http.downloadToFile("$base/notfound", missing, 1024 * 1024) { _, _ -> }
        }
        check(notFoundError is HttpException && notFoundError.statusCode == 404, "下载 404 状态保留")
        check(!missing.exists(), "下载失败删除临时文件")

        val headMissingError = expectFailure("HEAD 404 失败") {
            Http.headContentLength("$base/notfound")
        }
        check(headMissingError is HttpException && headMissingError.statusCode == 404,
            "HEAD 404 状态保留")
    } finally {
        server.stop(0)
        tempDir.deleteRecursively()
    }

    println("\n更新协议、HTTPS、下载上限、SHA-256 与错误分类本地验证通过：$checks 项。")
    println("APK 签名校验与真实安装仍需 Android 设备；D6.1-D6.10 未执行。")
}
