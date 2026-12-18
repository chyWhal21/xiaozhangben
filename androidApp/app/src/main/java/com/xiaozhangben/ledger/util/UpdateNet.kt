package com.xiaozhangben.ledger.util

/** 更新检查；两个地址都再次强制 HTTPS。 */
object UpdateNet {

    /** 更新清单专用短超时：连接 5 秒，读取 8 秒。下载安装包不跟着改。 */
    const val CHECK_CONNECT_TIMEOUT_MS = 5_000
    const val CHECK_READ_TIMEOUT_MS = 8_000

    fun fetch(url: String): UpdateManifest {
        val safeUrl = UpdateManifestCodec.requireHttpsUrl(url, "更新源地址")
        return UpdateManifestCodec.parse(
            Http.getText(
                safeUrl,
                timeoutMs = CHECK_CONNECT_TIMEOUT_MS,
                readTimeoutMs = CHECK_READ_TIMEOUT_MS
            )
        )
    }

    /** 兼容保留：v6.0.2 的检查流程不再调用 HEAD，安装包大小直接取清单的 size。 */
    fun headSize(downloadUrl: String): Long? {
        val safeUrl = UpdateManifestCodec.requireHttpsUrl(downloadUrl, "downloadUrl")
        return Http.headContentLength(safeUrl)
    }
}
