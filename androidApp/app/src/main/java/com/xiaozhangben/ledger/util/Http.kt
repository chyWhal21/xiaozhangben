package com.xiaozhangben.ledger.util

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicBoolean

enum class HttpErrorKind { DNS, TIMEOUT, IO, HTTP, CANCELLED }

class HttpException(
    val kind: HttpErrorKind,
    message: String,
    cause: Throwable? = null,
    val statusCode: Int? = null
) : Exception(message, cause)

data class HttpDownloadResult(val bytes: Long, val sha256: String)

/**
 * 可取消的 HTTP 调用控制器。取消会断开正在阻塞的连接（上传/读取均可被唤醒）。
 * 同一控制器只对应一次请求。
 */
class HttpCallControl {
    @Volatile
    private var connection: HttpURLConnection? = null

    @Volatile
    var isCancelled: Boolean = false
        private set

    fun cancel() {
        isCancelled = true
        runCatching { connection?.disconnect() }
    }

    internal fun attach(target: HttpURLConnection) {
        connection = target
        if (isCancelled) {
            runCatching { target.disconnect() }
            throw HttpException(HttpErrorKind.CANCELLED, "请求已取消")
        }
    }

    internal fun detach(target: HttpURLConnection) {
        if (connection === target) connection = null
    }
}

/**
 * 仅由用户主动操作触发的简单 HTTP 客户端。
 *
 * 调用方必须在子线程执行，并在完成后切回主线程；本工具不记录日志、不自动重试。
 * v6.0.2：连接 / 上传 / 读取分别计时；更新检查使用短超时，AI 视觉请求使用更宽松的读超时。
 */
object Http {

    private const val CONNECT_TIMEOUT_MS = 10_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val MAX_RESPONSE_CHARS = 4 * 1024 * 1024

    fun getText(
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Int = 15_000,
        readTimeoutMs: Int = READ_TIMEOUT_MS
    ): String = request(
        method = "GET",
        url = url,
        headers = headers,
        body = null,
        connectTimeoutMs = normalizedConnectTimeout(timeoutMs),
        readTimeoutMs = if (readTimeoutMs > 0) readTimeoutMs else READ_TIMEOUT_MS,
        uploadTimeoutMs = 0,
        cancellation = null
    )

    fun postJson(
        url: String,
        headers: Map<String, String>,
        body: String,
        timeoutMs: Int = 15_000,
        readTimeoutMs: Int = READ_TIMEOUT_MS,
        uploadTimeoutMs: Int = 0,
        cancellation: HttpCallControl? = null
    ): String = request(
        method = "POST",
        url = url,
        headers = headers,
        body = body,
        connectTimeoutMs = normalizedConnectTimeout(timeoutMs),
        readTimeoutMs = if (readTimeoutMs > 0) readTimeoutMs else READ_TIMEOUT_MS,
        uploadTimeoutMs = uploadTimeoutMs,
        cancellation = cancellation
    )

    private fun normalizedConnectTimeout(timeoutMs: Int): Int =
        if (timeoutMs > 0) minOf(CONNECT_TIMEOUT_MS, timeoutMs) else CONNECT_TIMEOUT_MS

    /**
     * HEAD 只用于展示安装包大小。服务器不支持 HEAD 时由调用方忽略。
     * v6.0.2 起更新检查清单直接携带 size，启动与手动检查不再调用它。
     */
    fun headContentLength(url: String, timeoutMs: Int = 10_000): Long? {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                useCaches = false
                connectTimeout = if (timeoutMs > 0) minOf(CONNECT_TIMEOUT_MS, timeoutMs)
                else CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/octet-stream")
            }
            val code = connection.responseCode
            ensureNoHttpsDowngrade(url, connection)
            if (code !in 200..299) {
                throw HttpException(
                    HttpErrorKind.HTTP,
                    "HTTP $code",
                    statusCode = code
                )
            }
            return connection.contentLengthLong.takeIf { it > 0L }
        } catch (e: UnknownHostException) {
            throw HttpException(HttpErrorKind.DNS, "无法解析服务器域名", e)
        } catch (e: SocketTimeoutException) {
            throw HttpException(HttpErrorKind.TIMEOUT, "网络请求超时", e)
        } catch (e: MalformedURLException) {
            throw HttpException(HttpErrorKind.IO, "下载地址格式不正确", e)
        } catch (e: HttpException) {
            throw e
        } catch (e: IOException) {
            throw HttpException(
                HttpErrorKind.IO,
                "网络连接失败：${e.message ?: "IO 错误"}",
                e
            )
        } finally {
            connection?.disconnect()
        }
    }

    /**
     * 流式下载到临时文件，同时计算 SHA-256。超过 maxBytes 立即中止并删除文件。
     * 下载安装包保持现有较长超时与 50 MB 上限，不跟随更新检查的短超时。
     * onProgress 在后台线程调用，调用方自行切回主线程并节流。
     */
    fun downloadToFile(
        url: String,
        destination: File,
        maxBytes: Long,
        onProgress: (downloaded: Long, total: Long?) -> Unit
    ): HttpDownloadResult {
        var connection: HttpURLConnection? = null
        var success = false
        destination.parentFile?.mkdirs()
        destination.delete()
        try {
            connection = URL(url).openConnection() as HttpURLConnection
            connection.requestMethod = "GET"
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("Accept", "application/octet-stream")
            val code = connection.responseCode
            ensureNoHttpsDowngrade(url, connection)
            if (code !in 200..299) {
                throw HttpException(
                    HttpErrorKind.HTTP,
                    "HTTP $code",
                    statusCode = code
                )
            }
            val total = connection.contentLengthLong.takeIf { it > 0L }
            if (total != null && total > maxBytes) {
                throw HttpException(HttpErrorKind.IO, "安装包超过 50 MB，已中止")
            }
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var lastReportAt = 0L
            connection.inputStream.use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        if (read == 0) continue
                        downloaded += read
                        if (downloaded > maxBytes) {
                            throw HttpException(
                                HttpErrorKind.IO,
                                "安装包超过 50 MB，已中止"
                            )
                        }
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        val now = System.currentTimeMillis()
                        if (now - lastReportAt >= 120L) {
                            lastReportAt = now
                            onProgress(downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
            if (downloaded <= 0L) {
                throw HttpException(HttpErrorKind.IO, "下载内容为空")
            }
            onProgress(downloaded, total ?: downloaded)
            success = true
            return HttpDownloadResult(
                bytes = downloaded,
                sha256 = digest.digest().joinToString("") {
                    (it.toInt() and 0xFF).toString(16).padStart(2, '0')
                }
            )
        } catch (e: UnknownHostException) {
            throw HttpException(HttpErrorKind.DNS, "无法解析更新服务器域名", e)
        } catch (e: SocketTimeoutException) {
            throw HttpException(HttpErrorKind.TIMEOUT, "下载连接超时", e)
        } catch (e: MalformedURLException) {
            throw HttpException(HttpErrorKind.IO, "下载地址格式不正确", e)
        } catch (e: HttpException) {
            throw e
        } catch (e: IOException) {
            throw HttpException(
                HttpErrorKind.IO,
                "网络连接失败：${e.message ?: "IO 错误"}",
                e
            )
        } finally {
            connection?.disconnect()
            if (!success) destination.delete()
        }
    }

    private fun request(
        method: String,
        url: String,
        headers: Map<String, String>,
        body: String?,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        uploadTimeoutMs: Int,
        cancellation: HttpCallControl?
    ): String {
        var connection: HttpURLConnection? = null
        val uploadPhase = AtomicBoolean(false)
        val uploadTimedOut = AtomicBoolean(false)
        var watchdog: Thread? = null
        try {
            if (cancellation?.isCancelled == true) {
                throw HttpException(HttpErrorKind.CANCELLED, "请求已取消")
            }
            connection = URL(url).openConnection() as HttpURLConnection
            cancellation?.attach(connection)
            connection.requestMethod = method
            connection.instanceFollowRedirects = true
            connection.useCaches = false
            connection.connectTimeout = connectTimeoutMs
            connection.readTimeout = readTimeoutMs
            connection.setRequestProperty("Accept", "application/json")
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                connection.doOutput = true
                if (uploadTimeoutMs > 0) {
                    uploadPhase.set(true)
                    val target = connection
                    watchdog = Thread({
                        try {
                            Thread.sleep(uploadTimeoutMs.toLong())
                        } catch (_: InterruptedException) {
                            return@Thread
                        }
                        if (uploadPhase.get()) {
                            uploadTimedOut.set(true)
                            runCatching { target.disconnect() }
                        }
                    }, "xiaozhangben-http-upload-watchdog").apply {
                        isDaemon = true
                        start()
                    }
                }
                try {
                    connection.outputStream.use { output ->
                        output.write(body.toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                } catch (e: IOException) {
                    if (cancellation?.isCancelled == true) {
                        throw HttpException(HttpErrorKind.CANCELLED, "请求已取消", e)
                    }
                    if (uploadTimedOut.get()) {
                        throw HttpException(HttpErrorKind.TIMEOUT, "上传超时，请检查网络后重试", e)
                    }
                    throw e
                }
            }
            val code = try {
                connection.responseCode
            } catch (e: IOException) {
                if (cancellation?.isCancelled == true) {
                    throw HttpException(HttpErrorKind.CANCELLED, "请求已取消", e)
                }
                if (uploadTimedOut.get()) {
                    throw HttpException(HttpErrorKind.TIMEOUT, "上传超时，请检查网络后重试", e)
                }
                throw e
            } finally {
                uploadPhase.set(false)
                watchdog?.interrupt()
            }
            ensureNoHttpsDowngrade(url, connection)
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                val builder = StringBuilder()
                val buffer = CharArray(8192)
                while (true) {
                    if (cancellation?.isCancelled == true) {
                        throw HttpException(HttpErrorKind.CANCELLED, "请求已取消")
                    }
                    val n = reader.read(buffer)
                    if (n < 0) break
                    builder.append(buffer, 0, n)
                    if (builder.length > MAX_RESPONSE_CHARS) {
                        throw HttpException(HttpErrorKind.IO, "服务器响应过大，已中止")
                    }
                }
                builder.toString()
            }.orEmpty()
            if (code !in 200..299) {
                val detail = text.trim().take(300).ifEmpty { "无错误详情" }
                throw HttpException(
                    HttpErrorKind.HTTP,
                    "HTTP $code：$detail",
                    statusCode = code
                )
            }
            return text
        } catch (e: UnknownHostException) {
            throw HttpException(HttpErrorKind.DNS, "无法解析服务器域名，请检查接口地址和网络", e)
        } catch (e: SocketTimeoutException) {
            val message = if (uploadTimedOut.get()) {
                "上传超时，请检查网络后重试"
            } else {
                "网络请求超时，请检查网络后重试"
            }
            throw HttpException(HttpErrorKind.TIMEOUT, message, e)
        } catch (e: MalformedURLException) {
            throw HttpException(HttpErrorKind.IO, "接口地址格式不正确", e)
        } catch (e: HttpException) {
            throw e
        } catch (e: IOException) {
            if (cancellation?.isCancelled == true) {
                throw HttpException(HttpErrorKind.CANCELLED, "请求已取消", e)
            }
            if (uploadTimedOut.get()) {
                throw HttpException(HttpErrorKind.TIMEOUT, "上传超时，请检查网络后重试", e)
            }
            throw HttpException(HttpErrorKind.IO, "网络连接失败：${e.message ?: "IO 错误"}", e)
        } finally {
            uploadPhase.set(false)
            watchdog?.interrupt()
            val target = connection
            if (target != null) {
                cancellation?.detach(target)
                target.disconnect()
            }
        }
    }

    /** 防止 HTTPS 初始地址被服务器重定向到明文 HTTP。 */
    private fun ensureNoHttpsDowngrade(originalUrl: String, connection: HttpURLConnection) {
        val originalHttps = runCatching { URL(originalUrl).protocol }
            .getOrNull()?.equals("https", ignoreCase = true) == true
        if (originalHttps && !connection.url.protocol.equals("https", ignoreCase = true)) {
            throw HttpException(
                HttpErrorKind.IO,
                "HTTPS 连接被重定向到不安全的 HTTP，已中止"
            )
        }
    }
}
