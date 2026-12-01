package com.xiaozhangben.ledger.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.util.fmtCents

/*
 * 三张统计图：Canvas 手绘，不依赖任何图表库（对应网页版 charts.js）。
 * 配色跟随参考图：收入绿、支出橙。
 *
 * 所有颜色从 res/values/colors.xml 读取，不在代码里重复写死，
 * 保证「图表里的绿」和「按钮里的绿」永远是同一个绿。
 */

/** 取色快捷方法：把 R.color.xxx 解析成 ARGB */
private fun Context.color(resId: Int): Int = ContextCompat.getColor(this, resId)

/** 给颜色换一个 alpha（0..255），保留原有 RGB */
private fun withAlpha(color: Int, alpha: Int): Int =
    (color and 0x00FFFFFF) or (alpha shl 24)

class PieChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var slices: List<Pair<String, Long>> = emptyList()
    private var emptyText = "本月暂无支出"
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var downSliceIndex: Int? = null

    /** 点击圆环扇区时回调其在 setData 列表中的下标；绘制方式保持不变。 */
    var onSliceClick: ((Int) -> Unit)? = null
        set(value) {
            field = value
            isClickable = value != null
            if (value == null) downSliceIndex = null
        }

    fun setEmptyText(text: String) {
        emptyText = text
        invalidate()
    }
    private val density = resources.displayMetrics.density
    private fun Int.dp(): Float = this * density
    private fun Float.dp(): Float = this * density

    /*
     * 色板顺序即图例顺序，直接对应 colors.xml 的 cat_1..cat_10。
     * 第 1 色是品牌绿（最大的一块），第 2 色是支出橙。
     * 原来这里复制了一份硬编码数组，且与 cat_1..cat_8 顺序不一致（第 4/5 位互换），
     * 现已改为引用统一色源。
     */
    private val palette: IntArray by lazy {
        intArrayOf(
            context.color(R.color.cat_1), context.color(R.color.cat_2),
            context.color(R.color.cat_3), context.color(R.color.cat_4),
            context.color(R.color.cat_5), context.color(R.color.cat_6),
            context.color(R.color.cat_7), context.color(R.color.cat_8),
            context.color(R.color.cat_9), context.color(R.color.cat_10)
        )
    }

    fun setData(list: List<Pair<String, Long>>) {
        slices = list
        downSliceIndex = null
        invalidate()
    }

    /** 按与 onDraw 相同的圆心、半径和起始角度识别扇区，仅响应圆环区域。 */
    private fun sliceIndexAt(x: Float, y: Float): Int? {
        val total = slices.sumOf { it.second }
        if (slices.isEmpty() || total <= 0) return null

        val cx = width * 0.30f
        val cy = height / 2f
        val stroke = 24f.dp()
        val radius = minOf(width * 0.22f, height * 0.40f)
        val dx = x - cx
        val dy = y - cy
        val distance = Math.hypot(dx.toDouble(), dy.toDouble()).toFloat()
        val tolerance = 4f.dp()
        if (distance < radius - stroke / 2f - tolerance ||
            distance > radius + stroke / 2f + tolerance
        ) {
            return null
        }

        var degrees = Math.toDegrees(
            Math.atan2(dy.toDouble(), dx.toDouble())
        ).toFloat()
        while (degrees < -90f) degrees += 360f
        while (degrees >= 270f) degrees -= 360f
        val angleFromTop = degrees + 90f

        var start = 0f
        slices.forEachIndexed { index, (_, value) ->
            if (value <= 0L) return@forEachIndexed
            val sweep = 360f * value / total
            if (angleFromTop >= start && angleFromTop < start + sweep) {
                return index
            }
            start += sweep
        }
        return null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (onSliceClick == null) return super.onTouchEvent(event)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downSliceIndex = sliceIndexAt(event.x, event.y)
                return downSliceIndex != null
            }
            MotionEvent.ACTION_UP -> {
                val down = downSliceIndex
                val up = sliceIndexAt(event.x, event.y)
                downSliceIndex = null
                if (down != null && up != null && down == up) {
                    performClick()
                    onSliceClick?.invoke(up)
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                downSliceIndex = null
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val total = slices.sumOf { it.second }
        if (slices.isEmpty() || total <= 0) {
            paint.textSize = 14f.dp()
            paint.color = context.color(R.color.muted_light)
            val txt = emptyText
            canvas.drawText(txt, (width - paint.measureText(txt)) / 2f, height / 2f, paint)
            return
        }

        /* 圆环（donut）：左图右例 */
        val cx = width * 0.30f
        val cy = height / 2f
        val stroke = 24f.dp()
        val radius = minOf(width * 0.22f, height * 0.40f)
        var start = -90f
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = stroke
        slices.forEachIndexed { i, (_, value) ->
            val sweep = 360f * value / total
            paint.color = palette[i % palette.size]
            canvas.drawArc(
                cx - radius, cy - radius, cx + radius, cy + radius,
                start, if (sweep > 359f) 359.9f else sweep, false, paint
            )
            start += sweep
        }

        /* 圆环中心：总支出 */
        paint.style = Paint.Style.FILL
        paint.textAlign = Paint.Align.CENTER
        paint.color = context.color(R.color.muted)
        paint.textSize = 11f.dp()
        canvas.drawText("总支出", cx, cy - 3f.dp(), paint)
        paint.color = context.color(R.color.ink)
        paint.textSize = 14f.dp()
        paint.isFakeBoldText = true
        canvas.drawText(fmtCents(total), cx, cy + 14f.dp(), paint)
        paint.isFakeBoldText = false
        paint.textAlign = Paint.Align.LEFT

        /* 右侧图例：色点 + 名称 + 占比 */
        paint.textSize = 11f.dp()
        val shown = slices.take(6)
        val startY = height / 2f - shown.size * 9f.dp()
        shown.forEachIndexed { i, (label, value) ->
            val y = startY + i * 18f.dp()
            paint.color = palette[i % palette.size]
            canvas.drawCircle(width * 0.62f, y, 5f.dp(), paint)
            paint.color = context.color(R.color.ink)
            val pct = value * 100 / total
            canvas.drawText("$label  $pct%", width * 0.62f + 12f.dp(), y + 4f.dp(), paint)
        }
    }
}

class LineChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var points: List<Triple<String, Long, Long>> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private fun Int.dp(): Float = this * density
    private fun Float.dp(): Float = this * density

    private val incomeColor = context.color(R.color.primary)
    private val expenseColor = context.color(R.color.expense)
    private val gridColor = context.color(R.color.grid)
    private val textColor = context.color(R.color.muted)

    fun setData(list: List<Triple<String, Long, Long>>) {
        points = list
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.textSize = 14f.dp()
        if (points.isEmpty()) {
            paint.color = context.color(R.color.muted_light)
            val txt = "暂无数据"
            canvas.drawText(txt, (width - paint.measureText(txt)) / 2f, height / 2f, paint)
            return
        }

        val n = points.size
        val left = 10f.dp()
        val right = 10f.dp()
        val top = 14f.dp()
        val bottom = 26f.dp()
        val w = (width - left - right).coerceAtLeast(1f)
        val h = (height - top - bottom).coerceAtLeast(1f)
        val maxV = maxOf(1L, points.maxOf { maxOf(it.second, it.third) })
        val step = (n - 1).coerceAtLeast(1)

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = gridColor
        for (i in 0..3) {
            val y = top + h * i / 3f
            canvas.drawLine(left, y, left + w, y, paint)
        }

        fun drawSeries(color: Int, valueOf: (Triple<String, Long, Long>) -> Long) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2.5f.dp()
            paint.color = color
            val path = Path()
            points.forEachIndexed { i, p ->
                val x = left + w * i / step
                val y = top + h * (1f - valueOf(p).toFloat() / maxV)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, paint)
            paint.style = Paint.Style.FILL
            points.forEachIndexed { i, p ->
                val x = left + w * i / step
                val y = top + h * (1f - valueOf(p).toFloat() / maxV)
                canvas.drawCircle(x, y, 3f.dp(), paint)
            }
        }
        drawSeries(incomeColor) { it.second }
        drawSeries(expenseColor) { it.third }

        paint.textSize = 9f.dp()
        paint.color = textColor
        points.forEachIndexed { i, p ->
            if (n <= 6 || i % 2 == 0) {
                val x = left + w * i / step
                val tw = paint.measureText(p.first)
                val tx = (x - tw / 2f).coerceIn(left, left + w - tw)
                canvas.drawText(p.first, tx, height - 6f.dp(), paint)
            }
        }
    }
}

class BarChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bars: List<Pair<Int, Long>> = emptyList()
    private var emptyText = "本月暂无支出"
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setEmptyText(text: String) {
        emptyText = text
        invalidate()
    }
    private val density = resources.displayMetrics.density
    private fun Int.dp(): Float = this * density
    private fun Float.dp(): Float = this * density

    // 支出橙压到 80% 不透明度，柱体不抢眼。
    // 用 R.color.expense 合成 alpha，而不是再写死一份 #F5A623。
    private val barColor = withAlpha(context.color(R.color.expense), 0xCC)
    private val barHighlight = context.color(R.color.expense_dark)
    private val textColor = context.color(R.color.muted)

    fun setData(list: List<Pair<Int, Long>>) {
        bars = list
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.textSize = 14f.dp()
        if (bars.isEmpty() || bars.all { it.second == 0L }) {
            paint.color = context.color(R.color.muted_light)
            val txt = emptyText
            canvas.drawText(txt, (width - paint.measureText(txt)) / 2f, height / 2f, paint)
            return
        }

        val n = bars.size
        val left = 8f.dp()
        val right = 8f.dp()
        val top = 10f.dp()
        val bottom = 24f.dp()
        val w = (width - left - right).coerceAtLeast(1f)
        val h = (height - top - bottom).coerceAtLeast(1f)
        val maxV = maxOf(1L, bars.maxOf { it.second })
        val slot = w / n
        val barW = slot * 0.55f
        val maxIndex = bars.indexOfFirst { it.second == maxV }

        bars.forEachIndexed { i, (_, v) ->
            val x = left + slot * i + (slot - barW) / 2f
            val barH = h * v.toFloat() / maxV
            paint.color = if (i == maxIndex) barHighlight else barColor
            canvas.drawRect(x, top + h - barH, x + barW, top + h, paint)
        }

        paint.textSize = 9f.dp()
        paint.color = textColor
        bars.forEachIndexed { i, (day, _) ->
            if (day == 1 || day % 5 == 0 || i == bars.lastIndex) {
                val x = left + slot * i + slot / 2f
                val tw = paint.measureText("$day")
                canvas.drawText("$day", x - tw / 2f, height - 6f.dp(), paint)
            }
        }
    }
}


/* 盈亏柱状图：正数绿色向上、负数橙色向下（年视图：12 个月结余） */
class ProfitBarChartView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var bars: List<Pair<String, Long>> = emptyList()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val density = resources.displayMetrics.density
    private fun Int.dp(): Float = this * density
    private fun Float.dp(): Float = this * density

    private val positiveColor = context.color(R.color.primary)
    private val negativeColor = context.color(R.color.expense)
    private val gridColor = context.color(R.color.grid)
    private val textColor = context.color(R.color.muted)

    fun setData(list: List<Pair<String, Long>>) {
        bars = list
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        paint.textSize = 14f.dp()
        if (bars.isEmpty() || bars.all { it.second == 0L }) {
            paint.color = context.color(R.color.muted_light)
            val txt = "暂无数据"
            canvas.drawText(txt, (width - paint.measureText(txt)) / 2f, height / 2f, paint)
            return
        }

        val n = bars.size
        val left = 10f.dp()
        val right = 10f.dp()
        val top = 12f.dp()
        val bottom = 26f.dp()
        val w = (width - left - right).coerceAtLeast(1f)
        val h = (height - top - bottom).coerceAtLeast(1f)
        val maxAbs = maxOf(1L, bars.maxOf { Math.abs(it.second) })
        val mid = top + h / 2f
        val slot = w / n
        val barW = slot * 0.55f

        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 1f
        paint.color = gridColor
        canvas.drawLine(left, mid, left + w, mid, paint)

        paint.style = Paint.Style.FILL
        bars.forEachIndexed { i, (_, v) ->
            val x = left + slot * i + (slot - barW) / 2f
            val barH = h / 2f * Math.abs(v).toFloat() / maxAbs
            val topY = if (v >= 0) mid - barH else mid
            paint.color = if (v >= 0) positiveColor else negativeColor
            canvas.drawRect(x, topY, x + barW, topY + barH, paint)
        }

        paint.textSize = 9f.dp()
        paint.color = textColor
        bars.forEachIndexed { i, (label, _) ->
            if (n <= 8 || i % 2 == 0) {
                val x = left + slot * i + slot / 2f
                val tw = paint.measureText(label)
                canvas.drawText(label, x - tw / 2f, height - 6f.dp(), paint)
            }
        }
    }
}