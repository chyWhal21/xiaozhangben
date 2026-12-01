package com.xiaozhangben.ledger.util

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import java.io.File
import java.security.MessageDigest

/** 下载 APK 的签名证书、包名、版本核验和系统安装器接线。 */
object UpdateInstaller {

    const val EXPECTED_SIGNER_SHA256 =
        "84a51f27dce2c554336ae45337e343f3685db11f42f81fef8d0c7ba0964d400d"

    @Volatile
    private var startupCleaned = false

    @Synchronized
    fun cleanStartupCache(context: Context) {
        if (startupCleaned) return
        startupCleaned = true
        updateDirectory(context).listFiles()?.forEach { it.delete() }
    }

    fun updateDirectory(context: Context): File = File(context.cacheDir, "update")

    fun partialFile(context: Context): File = File(updateDirectory(context), "update-part.apk")

    fun verifiedFile(context: Context): File = File(updateDirectory(context), "update.apk")

    fun clearFiles(context: Context) {
        updateDirectory(context).listFiles()?.forEach { it.delete() }
    }

    /**
     * 只校验 APK 签名证书是否包含项目固定证书。API 28+ 走 SigningInfo，
     * API 24-27 走旧的 signatures 字段。
     */
    fun verifyApkSignature(context: Context, apkPath: String): Boolean {
        @Suppress("DEPRECATION")
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            PackageManager.GET_SIGNATURES
        }
        val info = context.packageManager.getPackageArchiveInfo(apkPath, flags)
            ?: return false
        val certs = if (Build.VERSION.SDK_INT >= 28) {
            val signingInfo = info.signingInfo ?: return false
            if (signingInfo.hasMultipleSigners()) {
                signingInfo.apkContentsSigners
            } else {
                signingInfo.signingCertificateHistory
            }
        } else {
            @Suppress("DEPRECATION")
            info.signatures ?: return false
        }
        return certs.any {
            sha256Hex(it.toByteArray()).equals(EXPECTED_SIGNER_SHA256, ignoreCase = true)
        }
    }

    /** 签名通过后，再拒绝包名或版本与 update.json 不一致的文件。 */
    fun packageMismatch(context: Context, apkPath: String, manifest: UpdateManifest): String? {
        val info = context.packageManager.getPackageArchiveInfo(apkPath, 0)
            ?: return "无法读取安装包信息"
        if (info.packageName != context.packageName) return "安装包包名不匹配"
        val actualVersion = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        if (actualVersion != manifest.versionCode.toLong()) {
            return "安装包 versionCode 与更新信息不一致"
        }
        return null
    }

    fun sha256Hex(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256")
        .digest(bytes)
        .joinToString("") { (it.toInt() and 0xFF).toString(16).padStart(2, '0') }

    fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(16 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") {
            (it.toInt() and 0xFF).toString(16).padStart(2, '0')
        }
    }

    fun canRequestPackageInstalls(context: Context): Boolean =
        Build.VERSION.SDK_INT < 26 || context.packageManager.canRequestPackageInstalls()

    fun unknownAppsSettingsIntent(context: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            Uri.parse("package:${context.packageName}")
        )

    fun installIntent(context: Context, apk: File): Intent {
        val uri = FileProvider.getUriForFile(
            context,
            "${context.packageName}.fileprovider",
            apk
        )
        return Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            clipData = ClipData.newRawUri("update_apk", uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }
}
