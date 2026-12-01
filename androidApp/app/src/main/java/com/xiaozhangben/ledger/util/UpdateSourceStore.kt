package com.xiaozhangben.ledger.util

import com.xiaozhangben.ledger.data.Ledger

/** 更新源地址存 settings 的 update_url，只允许 HTTPS。 */
object UpdateSourceStore {
    private const val KEY = "update_url"

    fun load(): String = Ledger.getSetting(KEY).orEmpty()

    fun save(raw: String): String {
        val value = UpdateManifestCodec.requireHttpsUrl(raw, "更新源地址")
        Ledger.putSetting(KEY, value)
        return value
    }
}
