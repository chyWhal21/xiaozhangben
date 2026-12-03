package com.xiaozhangben.ledger.ui

import com.xiaozhangben.ledger.data.Ledger

/**
 * 底部「＋」的默认记账方式。
 *
 * 三种状态：
 *  - 未设置（null）：用户还没选过，第一次短按会弹出选择，选完自动成为默认；
 *  - [ASK]：每次短按都重新询问（用户在首次弹窗取消勾选，或在设置里选“每次询问”）；
 *  - [MANUAL] / [AI_OCR]：短按直接使用该方式。
 *
 * 长按「＋」始终打开选择弹窗，勾选“记住本次选择”才会更新默认，否则只临时使用一次。
 */
object AddEntryPreference {

    const val MANUAL = "manual"
    const val AI_OCR = "ai_ocr"
    const val ASK = "ask"

    private const val KEY = "add_entry_default_mode"

    fun load(): String? = Ledger.getSetting(KEY)?.takeIf {
        it == MANUAL || it == AI_OCR || it == ASK
    }

    fun save(mode: String) {
        require(mode == MANUAL || mode == AI_OCR || mode == ASK) { "未知的记账方式：$mode" }
        Ledger.putSetting(KEY, mode)
    }

    fun label(mode: String?): String = when (mode) {
        MANUAL -> "手动填写"
        AI_OCR -> "AI 识别截图"
        else -> "每次询问"
    }
}
