package com.xiaozhangben.ledger.util

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.IOException

enum class ImageStage(val label: String) {
    READ("图片读取失败"),
    DECODE("图片解码失败"),
    COMPRESS("图片压缩失败"),
    UNSUPPORTED("图片格式不支持")
}

class ImageProcessingException(
    val stage: ImageStage,
    message: String,
    cause: Throwable? = null
) : Exception(message, cause)

/** 上传前预览与识别任务共用的图片结果；只在内存中保存，不落盘。 */
data class PreparedImage(
    val jpegBase64: String,
    val jpegBytes: Int,
    val width: Int,
    val height: Int,
    val originalWidth: Int,
    val originalHeight: Int,
    val orientation: Int,
    val compression: AiImagePlan.Compression,
    val segmentation: AiImagePlan.SegmentationDecision,
    /** 缩略图仅用于上传确认预览；调用方在丢弃任务时 recycle。 */
    val thumbnail: Bitmap?
)

/**
 * 截图/拍照图片只在内存中压缩，不落盘保存成永久副本。
 * v6.0.2：完整 EXIF 方向（含 TRANSPOSE/TRANSVERSE）、自适应分辨率、
 * 普通图 2048/88、长图 4096/90（自动分段未验证前仍单次识别）、捕获 OOM 降级重试。
 */
object AiImage {

    fun compressToJpegBase64(context: Context, uri: Uri): String = prepare(context, uri).jpegBase64

    fun prepare(context: Context, uri: Uri): PreparedImage {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            val boundsStream = resolver.openInputStream(uri)
                ?: throw ImageProcessingException(ImageStage.READ, "无法打开所选图片，请重新选择")
            boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }
        } catch (e: ImageProcessingException) {
            throw e
        } catch (e: SecurityException) {
            throw ImageProcessingException(ImageStage.READ, "没有读取所选图片的权限，请重新选择", e)
        } catch (e: IOException) {
            throw ImageProcessingException(ImageStage.READ, "无法读取所选图片：${e.message ?: "IO 错误"}", e)
        } catch (e: Exception) {
            throw ImageProcessingException(ImageStage.READ, "无法读取所选图片：${e.message ?: e.javaClass.simpleName}", e)
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            throw ImageProcessingException(
                ImageStage.UNSUPPORTED,
                "图片无法解码或格式不支持（支持 JPG/PNG/WebP 及系统可解码的 HEIC），请重新选择"
            )
        }
        val orientation = readOrientation(context, uri)
        val swap = orientation in setOf(
            ExifInterface.ORIENTATION_TRANSPOSE,
            ExifInterface.ORIENTATION_ROTATE_90,
            ExifInterface.ORIENTATION_TRANSVERSE,
            ExifInterface.ORIENTATION_ROTATE_270
        )
        val originalWidth = if (swap) bounds.outHeight else bounds.outWidth
        val originalHeight = if (swap) bounds.outWidth else bounds.outHeight
        val plan = AiImagePlan.compressionFor(originalWidth, originalHeight)
        val segmentation = AiImagePlan.segmentationFor(originalWidth, originalHeight)

        val edges = listOf(plan.maxEdge, maxOf(1024, plan.maxEdge / 2), 1024).distinct()
        val qualities = listOf(plan.jpegQuality, 82, 78)
        var outOfMemory = false
        var lastDecodeFailed = false
        for (index in edges.indices) {
            val edge = edges[index]
            val quality = qualities.getOrElse(index) { 78 }
            try {
                return render(context, uri, orientation, bounds.outWidth, bounds.outHeight, edge, quality, plan, segmentation,
                    originalWidth, originalHeight)
            } catch (e: OutOfMemoryError) {
                outOfMemory = true
            } catch (e: ImageProcessingException) {
                if (e.stage == ImageStage.DECODE) {
                    lastDecodeFailed = true
                    break
                }
                throw e
            }
        }
        if (outOfMemory) {
            throw ImageProcessingException(ImageStage.COMPRESS, "图片过大，内存不足；已自动降级重试仍失败，请换一张较小的图片")
        }
        if (lastDecodeFailed) {
            throw ImageProcessingException(ImageStage.DECODE, "无法解码所选图片，文件可能已损坏，请换一张 JPG/PNG/WebP 图片")
        }
        throw ImageProcessingException(ImageStage.COMPRESS, "图片压缩失败，请重试或换一张图片")
    }

    private fun render(
        context: Context,
        uri: Uri,
        orientation: Int,
        rawWidth: Int,
        rawHeight: Int,
        maxEdge: Int,
        quality: Int,
        plan: AiImagePlan.Compression,
        segmentation: AiImagePlan.SegmentationDecision,
        originalWidth: Int,
        originalHeight: Int
    ): PreparedImage {
        val resolver = context.contentResolver
        val options = BitmapFactory.Options().apply {
            inSampleSize = sampleSize(rawWidth, rawHeight, maxEdge)
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = try {
            resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        } catch (e: OutOfMemoryError) {
            throw e
        } catch (e: SecurityException) {
            throw ImageProcessingException(ImageStage.READ, "没有读取所选图片的权限，请重新选择", e)
        } catch (e: IOException) {
            throw ImageProcessingException(ImageStage.READ, "无法读取所选图片：${e.message ?: "IO 错误"}", e)
        } catch (e: Exception) {
            throw ImageProcessingException(ImageStage.DECODE, "无法解码所选图片：${e.message ?: e.javaClass.simpleName}", e)
        } ?: throw ImageProcessingException(ImageStage.DECODE, "无法解码所选图片，文件可能已损坏，请换一张图片")

        var working: Bitmap = decoded
        try {
            val oriented = rotate(decoded, orientation)
            if (oriented !== working) {
                working.recycle()
                working = oriented
            }
            val scaled = scaleDown(working, maxEdge)
            if (scaled !== working) {
                working.recycle()
                working = scaled
            }
            val width = working.width
            val height = working.height
            val out = ByteArrayOutputStream()
            val ok = try {
                working.compress(Bitmap.CompressFormat.JPEG, quality, out)
            } catch (e: OutOfMemoryError) {
                throw e
            } catch (e: Exception) {
                throw ImageProcessingException(ImageStage.COMPRESS, "图片压缩失败：${e.message ?: e.javaClass.simpleName}", e)
            }
            if (!ok) throw ImageProcessingException(ImageStage.COMPRESS, "图片压缩失败")
            val bytes = out.toByteArray()
            if (bytes.isEmpty()) throw ImageProcessingException(ImageStage.COMPRESS, "图片压缩结果为空")
            val thumbnail = makeThumbnail(working)
            return PreparedImage(
                jpegBase64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                jpegBytes = bytes.size,
                width = width,
                height = height,
                originalWidth = originalWidth,
                originalHeight = originalHeight,
                orientation = orientation,
                compression = plan.copy(maxEdge = maxEdge, jpegQuality = quality),
                segmentation = segmentation,
                thumbnail = thumbnail
            )
        } finally {
            if (!working.isRecycled) working.recycle()
        }
    }

    private fun makeThumbnail(source: Bitmap): Bitmap? = try {
        val longEdge = maxOf(source.width, source.height)
        if (longEdge <= 360) {
            source.copy(Bitmap.Config.ARGB_8888, false)
        } else {
            val scale = 360f / longEdge
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).toInt().coerceAtLeast(1),
                (source.height * scale).toInt().coerceAtLeast(1),
                true
            )
        }
    } catch (_: OutOfMemoryError) {
        null
    } catch (_: Exception) {
        null
    }

    private fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
        var sample = 1
        var w = width
        var h = height
        while (maxOf(w, h) > maxEdge * 3 / 2) {
            w /= 2
            h /= 2
            sample *= 2
        }
        return sample.coerceAtLeast(1)
    }

    private fun scaleDown(bitmap: Bitmap, maxEdge: Int): Bitmap {
        val longest = maxOf(bitmap.width, bitmap.height)
        if (longest <= maxEdge) return bitmap
        val scale = maxEdge.toFloat() / longest
        return Bitmap.createScaledBitmap(
            bitmap,
            (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1),
            true
        )
    }

    private fun rotate(bitmap: Bitmap, orientation: Int): Bitmap {
        val matrix = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
            else -> return bitmap
        }
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    }

    private fun readOrientation(context: Context, uri: Uri): Int = try {
        context.contentResolver.openInputStream(uri)?.use {
            ExifInterface(it).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        } ?: ExifInterface.ORIENTATION_NORMAL
    } catch (_: Exception) {
        ExifInterface.ORIENTATION_NORMAL
    } catch (_: OutOfMemoryError) {
        ExifInterface.ORIENTATION_NORMAL
    }
}
