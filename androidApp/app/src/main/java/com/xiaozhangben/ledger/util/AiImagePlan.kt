package com.xiaozhangben.ledger.util

/**
 * 长截图检测与图片压缩档位（纯逻辑，可 JVM 测试）。
 *
 * 蓝图要求：长截图自动检测/分段必须先经 5–10 张脱敏真实样本验证；当前仓库没有样本，
 * 因此 [AUTO_SEGMENTATION_VERIFIED] 为 false，正式流程默认一次识别整张图、不默认启用自动分段。
 * 阈值仅用于验证脚本/后续版本，不是已启用的需求常量。
 */
object AiImagePlan {

    const val AUTO_SEGMENTATION_VERIFIED = false
    const val LONG_ASPECT_RATIO = 3.0
    const val LONG_MIN_EDGE = 3000

    data class Compression(
        val maxEdge: Int,
        val jpegQuality: Int,
        val isLongScreenshot: Boolean
    )

    data class SegmentationDecision(
        val enabled: Boolean,
        val isLongScreenshot: Boolean,
        val estimatedSegments: Int,
        val note: String
    )

    fun isLongScreenshot(width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val longEdge = maxOf(width, height)
        val shortEdge = minOf(width, height)
        return longEdge >= LONG_MIN_EDGE && longEdge.toDouble() / shortEdge >= LONG_ASPECT_RATIO
    }

    /** 普通截图：长边约 2048 / 质量 88；长截图保留更高分辨率（长边至多 4096 / 质量 90）。 */
    fun compressionFor(width: Int, height: Int): Compression =
        if (isLongScreenshot(width, height)) Compression(4096, 90, true)
        else Compression(2048, 88, false)

    /** 未通过真实样本验证前始终返回单次识别；验证通过并显式打开开关后才估计段数。 */
    fun segmentationFor(width: Int, height: Int): SegmentationDecision {
        val isLong = isLongScreenshot(width, height)
        if (!AUTO_SEGMENTATION_VERIFIED) {
            val note = if (isLong) {
                "检测到长截图：当前版本未启用自动分段（等待真实样本验证），本次按高分辨率整图识别 1 次"
            } else {
                "普通图片：整图识别 1 次，不自动分段"
            }
            return SegmentationDecision(false, isLong, 1, note)
        }
        if (!isLong) return SegmentationDecision(false, false, 1, "普通图片：整图识别 1 次，不自动分段")
        // 纵向分段、段间约 12% 重叠；只在验证开启后使用。
        val stride = maxOf(1.0, width.toDouble() * 1.45 - 1.0)
        val segments = kotlin.math.ceil(height / stride).toInt().coerceIn(2, 12)
        return SegmentationDecision(true, true, segments, "长截图：预计自动分 $segments 段，将增加识别请求与费用")
    }
}
