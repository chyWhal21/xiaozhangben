package com.xiaozhangben.ledger.util

/** 更新检查与大小探测；两个地址都再次强制 HTTPS。 */
object UpdateNet {

    fun fetch(url: String): UpdateManifest {
        val safeUrl = UpdateManifestCodec.requireHttpsUrl(url, "更新源地址")
        return UpdateManifestCodec.parse(Http.getText(safeUrl))
    }

    fun headSize(downloadUrl: String): Long? {
        val safeUrl = UpdateManifestCodec.requireHttpsUrl(downloadUrl, "downloadUrl")
        return Http.headContentLength(safeUrl)
    }
}
