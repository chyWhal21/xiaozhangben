package com.xiaozhangben.ledger.util

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.xiaozhangben.ledger.data.Ledger
import java.io.File
import java.util.concurrent.CopyOnWriteArraySet

enum class AiRecognitionState {
    COMPRESSING, AWAITING_CONFIRM, UPLOADING, PARSING, SUCCESS, FAILED, CANCELLED
}

data class AiRecognitionTask(
    val taskId: String,
    val recognitionDate: String,
    val state: AiRecognitionState,
    val prepared: PreparedImage? = null,
    val errorStage: String? = null,
    val errorMessage: String? = null,
    val result: ImportResult? = null,
    val retryable: Boolean = false,
    val cleanupFilePath: String? = null
) {
    val isTerminal: Boolean
        get() = state == AiRecognitionState.SUCCESS || state == AiRecognitionState.FAILED ||
            state == AiRecognitionState.CANCELLED
}

/**
 * 识别任务的内存会话（v6.0.2）。
 *
 * - 不持有 Activity/View/Dialog；Activity 重建后重新订阅即可看到当前任务与结果；
 * - 每个任务有唯一 taskId，状态明确；成功/失败/取消是终态，只允许写入一次；
 * - 已成功但界面尚未取走的结果留在会话里，重建后直接取走，不会重复上传；
 * - 进程死亡后内存会话消失，只清理 App 自己 cache/ocr 目录下的遗留临时文件。
 */
object AiRecognitionManager {

    private val lock = Any()
    @Volatile
    private var current: AiRecognitionTask? = null
    private var control: HttpCallControl? = null
    private val listeners = CopyOnWriteArraySet<(AiRecognitionTask?) -> Unit>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun snapshot(): AiRecognitionTask? = current

    fun addListener(listener: (AiRecognitionTask?) -> Unit) {
        listeners.add(listener)
        listener(current)
    }

    fun removeListener(listener: (AiRecognitionTask?) -> Unit) {
        listeners.remove(listener)
    }

    private fun publish() {
        mainHandler.post {
            val snapshot = current
            listeners.forEach { it(snapshot) }
        }
    }

    /** 启动图片读取/压缩，后台线程不持有 Activity（只用 applicationContext）。 */
    fun startPrepare(appContext: Context, uri: Uri, cleanupFilePath: String?): String {
        val task = AiRecognitionTask(
            taskId = uuid(),
            recognitionDate = todayStr(),
            state = AiRecognitionState.COMPRESSING,
            cleanupFilePath = cleanupFilePath
        )
        synchronized(lock) {
            current = task
            control = null
        }
        publish()
        val app = appContext.applicationContext
        Thread({
            try {
                val prepared = AiImage.prepare(app, uri)
                var accepted = false
                synchronized(lock) {
                    val now = current
                    if (now?.taskId == task.taskId && now.state == AiRecognitionState.COMPRESSING) {
                        current = now.copy(state = AiRecognitionState.AWAITING_CONFIRM, prepared = prepared)
                        accepted = true
                    }
                }
                if (accepted) {
                    publish()
                } else {
                    prepared.thumbnail?.recycle()
                    cleanupFile(task.cleanupFilePath)
                }
            } catch (e: Throwable) {
                val stage = (e as? ImageProcessingException)?.stage?.label ?: "图片处理失败"
                val message = e.message ?: e.javaClass.simpleName
                finishFailure(task.taskId, stage, message, retryable = false)
            }
        }, "xiaozhangben-ai-prepare").start()
        return task.taskId
    }

    /** 用户在带预览的确认弹窗点“确认上传并识别”后才真正联网。 */
    fun confirmAndRecognize(taskId: String, config: AiConfig, apiKey: String): Boolean {
        val task: AiRecognitionTask
        val callControl = HttpCallControl()
        synchronized(lock) {
            val now = current
            if (now?.taskId != taskId || now.state != AiRecognitionState.AWAITING_CONFIRM || now.prepared == null) {
                return false
            }
            task = now.copy(state = AiRecognitionState.UPLOADING)
            current = task
            control = callControl
        }
        publish()
        startRecognition(task, config, apiKey, callControl)
        return true
    }

    /** 网络/服务/解析失败后的手动重试：新 taskId、产生新的 AI 请求与费用，不自动重试。 */
    fun retry(taskId: String, config: AiConfig, apiKey: String): Boolean {
        val old = current ?: return false
        if (old.taskId != taskId || old.state != AiRecognitionState.FAILED || old.prepared == null) return false
        val callControl = HttpCallControl()
        val fresh = old.copy(
            taskId = uuid(),
            state = AiRecognitionState.UPLOADING,
            errorStage = null,
            errorMessage = null,
            result = null,
            retryable = false
        )
        synchronized(lock) {
            if (current?.taskId != taskId) return false
            current = fresh
            control = callControl
        }
        publish()
        startRecognition(fresh, config, apiKey, callControl)
        return true
    }

    private fun startRecognition(
        task: AiRecognitionTask,
        config: AiConfig,
        apiKey: String,
        callControl: HttpCallControl
    ) {
        val prepared = task.prepared ?: return
        val categories = Ledger.categories.map { ImportCategoryRef(it.id, it.name, it.kind) }
        Thread({
            try {
                val content = AiService.recognizeImage(
                    config, apiKey, prepared.jpegBase64,
                    recognitionDate = task.recognitionDate,
                    categories = categories,
                    cancellation = callControl
                )
                var parsing = false
                synchronized(lock) {
                    val now = current
                    if (now?.taskId == task.taskId && now.state == AiRecognitionState.UPLOADING) {
                        current = now.copy(state = AiRecognitionState.PARSING)
                        parsing = true
                    }
                }
                if (!parsing) return@Thread
                publish()
                val parsed = try {
                    AiOcrParser.parse(content, buildImportContext(), task.recognitionDate)
                } catch (e: Throwable) {
                    val (stage, message) = classifyParseError(e)
                    finishFailure(task.taskId, stage, message, retryable = true)
                    return@Thread
                }
                var won = false
                synchronized(lock) {
                    val now = current
                    if (now?.taskId == task.taskId && now.state == AiRecognitionState.PARSING) {
                        current = now.copy(state = AiRecognitionState.SUCCESS, result = parsed)
                        won = true
                    }
                }
                if (won) {
                    cleanupFile(task.cleanupFilePath)
                    publish()
                }
            } catch (e: Throwable) {
                val now = current
                if (now?.taskId == task.taskId && now.state == AiRecognitionState.CANCELLED) return@Thread
                if (e is HttpException && e.kind == HttpErrorKind.CANCELLED) return@Thread
                val (stage, message) = classifyRecognitionError(e)
                finishFailure(task.taskId, stage, message, retryable = true)
            }
        }, "xiaozhangben-ai-recognize").start()
    }

    private fun classifyRecognitionError(e: Throwable): Pair<String, String> = when (e) {
        is HttpException -> when (e.kind) {
            HttpErrorKind.TIMEOUT -> "请求超时" to (e.message ?: "AI 请求超时")
            HttpErrorKind.HTTP -> "AI 服务返回错误" to (e.message ?: "AI 服务返回 HTTP 错误")
            HttpErrorKind.DNS, HttpErrorKind.IO -> "上传失败" to (e.message ?: "网络连接失败")
            HttpErrorKind.CANCELLED -> "已取消" to "请求已取消"
        }
        is IllegalArgumentException -> {
            val msg = e.message ?: "AI 服务返回错误"
            when {
                msg.contains("返回内容为空") -> "AI 返回空内容" to msg
                msg.contains("AI 服务返回错误") || msg.contains("缺少 choices") ||
                    msg.contains("缺少 message") || msg.contains("不是有效 JSON") ->
                    "AI 服务返回错误" to msg
                else -> "AI 服务返回错误" to msg
            }
        }
        else -> "上传失败" to (e.message ?: e.javaClass.simpleName)
    }

    private fun classifyParseError(e: Throwable): Pair<String, String> {
        val msg = e.message ?: e.javaClass.simpleName
        val stage = when {
            msg.contains("没有识别到") -> "AI 没有识别到交易"
            msg.contains("无法解析") || msg.contains("缺少 transactions") -> "AI 返回 JSON 无法解析"
            else -> "本地解析失败"
        }
        return stage to msg
    }

    private fun finishFailure(taskId: String, stage: String, message: String, retryable: Boolean) {
        var changed = false
        var cleanupPath: String? = null
        synchronized(lock) {
            val now = current
            if (now?.taskId == taskId && !now.isTerminal) {
                current = now.copy(
                    state = AiRecognitionState.FAILED,
                    errorStage = stage,
                    errorMessage = message,
                    retryable = retryable
                )
                cleanupPath = now.cleanupFilePath
                control = null
                changed = true
            }
        }
        cleanupFile(cleanupPath)
        if (changed) publish()
    }

    /**
     * 用户取消：断开进行中的请求、清理临时文件、释放图片内存；与成功回调竞争时先到终态者生效。
     */
    fun cancel(taskId: String): Boolean {
        var changed = false
        var cleanupPath: String? = null
        var thumbnail: android.graphics.Bitmap? = null
        synchronized(lock) {
            val now = current
            if (now?.taskId == taskId && !now.isTerminal) {
                current = now.copy(
                    state = AiRecognitionState.CANCELLED,
                    prepared = null,
                    errorStage = null,
                    errorMessage = null,
                    result = null
                )
                cleanupPath = now.cleanupFilePath
                thumbnail = now.prepared?.thumbnail
                val c = control
                control = null
                c?.cancel()
                changed = true
            }
        }
        cleanupFile(cleanupPath)
        runCatching { thumbnail?.recycle() }
        if (changed) publish()
        return changed
    }

    /** 用户关闭失败/取消提示后释放会话；失败任务若保留 prepared 也在此释放。 */
    fun acknowledge(taskId: String) {
        synchronized(lock) {
            val now = current
            if (now?.taskId == taskId && now.isTerminal) {
                if (now.state == AiRecognitionState.FAILED) now.prepared?.thumbnail?.recycle()
                current = null
                control = null
            }
        }
        publish()
    }

    /** 取走成功结果（只可成功取走一次），随后清空会话释放内存。 */
    fun consumeSuccess(taskId: String): ImportResult? {
        var result: ImportResult? = null
        var thumbnail: android.graphics.Bitmap? = null
        synchronized(lock) {
            val now = current
            if (now?.taskId == taskId && now.state == AiRecognitionState.SUCCESS) {
                result = now.result
                thumbnail = now.prepared?.thumbnail
                current = null
                control = null
            }
        }
        runCatching { thumbnail?.recycle() }
        if (result != null) publish()
        return result
    }

    private fun buildImportContext(): ImportContext {
        val accounts = Ledger.accounts.map { ImportAccountRef(it.id, it.name, it.type) }
        val categories = Ledger.categories.map { ImportCategoryRef(it.id, it.name, it.kind) }
        val keys = Ledger.transactions.mapTo(mutableSetOf()) {
            BillImporter.duplicateKey(
                it.date, it.amount, it.kind, it.fromAccountId, it.toAccountId, it.note
            )
        }
        return ImportContext(
            accounts = accounts,
            categories = categories,
            defaultAccountId = Ledger.accounts.firstOrNull()?.id.orEmpty(),
            existingDuplicateKeys = keys
        )
    }

    private fun cleanupFile(path: String?) {
        if (path.isNullOrBlank()) return
        runCatching { File(path).delete() }
    }

    /** 进程启动时只清 App 自己的 cache/ocr 目录，绝不触碰用户相册原图。 */
    @Volatile
    private var staleCacheCleaned = false

    fun cleanupStaleCacheOnProcessStart(context: Context) {
        if (staleCacheCleaned) return
        staleCacheCleaned = true
        runCatching {
            val dir = File(context.applicationContext.cacheDir, "ocr")
            if (dir.isDirectory) dir.listFiles()?.forEach { file ->
                if (file.isFile) runCatching { file.delete() }
            }
        }
    }
}
