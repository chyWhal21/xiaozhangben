package com.xiaozhangben.ledger.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 更新检查的完成态。检查中由 [UpdateCheckSnapshot.checking] 单独表示。 */
enum class UpdateCheckState { UP_TO_DATE, UPDATE_AVAILABLE, NETWORK_FAILED, PARSE_FAILED }

/** 一次已经结束的检查记录：必须同时带检查时间、状态与结果。 */
data class UpdateCheckRecord(
    val state: UpdateCheckState,
    val checkedAt: Long,
    val versionCode: Int,
    val manifest: UpdateManifest? = null,
    val error: String = ""
) {
    val isSuccess: Boolean get() = state == UpdateCheckState.UP_TO_DATE || state == UpdateCheckState.UPDATE_AVAILABLE
    val isFailure: Boolean get() = !isSuccess
    val isNewVersion: Boolean get() = state == UpdateCheckState.UPDATE_AVAILABLE
}

data class UpdateCheckSnapshot(
    val checking: Boolean,
    val checkStartedAt: Long?,
    /** 最近一次成功（已是最新 / 发现新版）的结果；之后失败不会被它覆盖。 */
    val lastGood: UpdateCheckRecord?,
    /** 最近一次尝试（含失败）的结果。 */
    val lastAttempt: UpdateCheckRecord?,
    val completionCount: Long
)

data class UpdateCheckTicket(
    val generation: Long,
    val startedAt: Long,
    val versionCode: Int,
    val sourceUrl: String
)

sealed class UpdateFetchOutcome {
    data class Success(val manifest: UpdateManifest) : UpdateFetchOutcome()
    data class Failure(val error: Throwable) : UpdateFetchOutcome()
}

/**
 * 纯状态机：同一时刻只允许一个进行中的检查；每次开始都有新的 generation，
 * 只有当前 generation 的结果才能写入缓存，旧响应永远无法覆盖新结果。
 */
class UpdateCheckCoordinator(private val now: () -> Long = { System.currentTimeMillis() }) {

    private var nextGeneration = 0L
    private var active: UpdateCheckTicket? = null
    private var lastGood: UpdateCheckRecord? = null
    private var lastAttempt: UpdateCheckRecord? = null
    private var completionCount = 0L

    @Synchronized
    fun snapshot(): UpdateCheckSnapshot {
        val ticket = active
        return UpdateCheckSnapshot(
            checking = ticket != null,
            checkStartedAt = ticket?.startedAt,
            lastGood = lastGood,
            lastAttempt = lastAttempt,
            completionCount = completionCount
        )
    }

    /** 已有检查在跑时返回 null，自动检查与手动检查因此复用同一任务，不重复发请求。 */
    @Synchronized
    fun begin(versionCode: Int, sourceUrl: String): UpdateCheckTicket? {
        if (active != null) return null
        val ticket = UpdateCheckTicket(++nextGeneration, now(), versionCode, sourceUrl)
        active = ticket
        return ticket
    }

    @Synchronized
    fun isCurrent(ticket: UpdateCheckTicket): Boolean = active?.generation == ticket.generation

    /** 只接受当前 generation 的完成结果；过期返回 null 且绝不改动缓存。 */
    @Synchronized
    fun complete(ticket: UpdateCheckTicket, outcome: UpdateFetchOutcome, at: Long = now()): UpdateCheckSnapshot? {
        if (active?.generation != ticket.generation) return null
        active = null
        val record = when (outcome) {
            is UpdateFetchOutcome.Success -> {
                val newer = UpdateManifestCodec.isNewer(outcome.manifest, ticket.versionCode)
                UpdateCheckRecord(
                    state = if (newer) UpdateCheckState.UPDATE_AVAILABLE else UpdateCheckState.UP_TO_DATE,
                    checkedAt = at,
                    versionCode = ticket.versionCode,
                    manifest = outcome.manifest
                )
            }
            is UpdateFetchOutcome.Failure -> {
                val error = outcome.error
                UpdateCheckRecord(
                    state = if (error is UpdateFormatException) {
                        UpdateCheckState.PARSE_FAILED
                    } else {
                        UpdateCheckState.NETWORK_FAILED
                    },
                    checkedAt = at,
                    versionCode = ticket.versionCode,
                    error = updateErrorMessage(error)
                )
            }
        }
        lastAttempt = record
        if (record.isSuccess) lastGood = record
        completionCount++
        return snapshot()
    }

    /** 让进行中的请求失效（例如测试或主动放弃）。之后它的结果会被 [complete] 丢弃。 */
    @Synchronized
    fun invalidate() {
        nextGeneration++
        active = null
    }
}

const val UPDATE_CHECK_FRESH_MS = 10 * 60 * 1000L

fun formatUpdateClock(timestamp: Long): String =
    SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestamp))

/** 结果本身的一句话（不含时间）。 */
fun updateResultLabel(record: UpdateCheckRecord): String = when (record.state) {
    UpdateCheckState.UP_TO_DATE -> "已是最新版本"
    UpdateCheckState.UPDATE_AVAILABLE -> "发现新版本 ${record.manifest?.versionName.orEmpty()}".trim()
    UpdateCheckState.NETWORK_FAILED, UpdateCheckState.PARSE_FAILED -> "检查更新失败"
}

/** 缓存结果的带时间标签：超过阈值明确写成“上次检查结果”，不当成当前最新。 */
fun updateCacheLabel(record: UpdateCheckRecord, now: Long): String {
    val clock = formatUpdateClock(record.checkedAt)
    return if (now - record.checkedAt <= UPDATE_CHECK_FRESH_MS) {
        "上次检查于 $clock"
    } else {
        "上次检查结果（$clock）"
    }
}
