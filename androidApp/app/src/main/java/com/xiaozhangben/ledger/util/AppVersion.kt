package com.xiaozhangben.ledger.util

import android.content.Context
import android.os.Build

data class InstalledAppVersion(val versionName: String, val versionCode: Int)

object AppVersion {
    fun read(context: Context): InstalledAppVersion {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        } else {
            @Suppress("DEPRECATION")
            info.versionCode
        }
        return InstalledAppVersion(info.versionName ?: "未知", code)
    }
}
