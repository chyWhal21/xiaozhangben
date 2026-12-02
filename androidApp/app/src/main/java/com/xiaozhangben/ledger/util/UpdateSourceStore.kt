package com.xiaozhangben.ledger.util

import com.xiaozhangben.ledger.data.Ledger

/** 更新源地址存 settings 的 update_url；首次使用默认指向本项目公开仓库，用户可改。 */
object UpdateSourceStore {
    const val DEFAULT_UPDATE_URL =
        "https://raw.githubusercontent.com/chyWhal21/xiaozhangben/main/update.json"

    private const val KEY = "update_url"

    fun load(): String = Ledger.getSetting(KEY)
        ?.trim()
        ?.takeIf { it.isNotEmpty() }
        ?: DEFAULT_UPDATE_URL

    fun save(raw: String): String {
        val value = UpdateManifestCodec.requireHttpsUrl(raw, "更新源地址")
        Ledger.putSetting(KEY, value)
        return value
    }
}
