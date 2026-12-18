package com.xiaozhangben.ledger.util

import android.os.Handler
import android.os.Looper
import java.util.concurrent.CopyOnWriteArraySet

/**
 * 进程级更新检查中心：冷启动自动检查与「检查更新」页复用同一个任务和缓存。
 * 网络请求发生在后台线程，监听器始终在主线程被回调。
 */
object UpdateCenter {

    private val coordinator = UpdateCheckCoordinator()
    private val listeners = CopyOnWriteArraySet<(UpdateCheckSnapshot) -> Unit>()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    fun snapshot(): UpdateCheckSnapshot = coordinator.snapshot()

    /**
     * 开始检查。已有进行中的任务时直接返回 false（复用同一任务，不再发请求）。
     */
    fun startCheck(sourceUrl: String, currentVersionCode: Int): Boolean {
        val ticket = coordinator.begin(currentVersionCode, sourceUrl) ?: return false
        notifyChanged()
        Thread({
            val outcome = try {
                UpdateFetchOutcome.Success(UpdateNet.fetch(ticket.sourceUrl))
            } catch (e: Throwable) {
                UpdateFetchOutcome.Failure(e)
            }
            coordinator.complete(ticket, outcome)
            notifyChanged()
        }, "xiaozhangben-update-check").start()
        return true
    }

    fun isChecking(): Boolean = coordinator.snapshot().checking

    fun addListener(listener: (UpdateCheckSnapshot) -> Unit) {
        listeners.add(listener)
        listener(coordinator.snapshot())
    }

    fun removeListener(listener: (UpdateCheckSnapshot) -> Unit) {
        listeners.remove(listener)
    }

    private fun notifyChanged() {
        mainHandler.post {
            val snapshot = coordinator.snapshot()
            listeners.forEach { it(snapshot) }
        }
    }
}
