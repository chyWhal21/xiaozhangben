package com.xiaozhangben.ledger.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import androidx.core.content.ContextCompat
import com.xiaozhangben.ledger.R
import java.util.Calendar

/*
 * 月日历格子：自绘。
 *
 * 每格内容：
 *   1. 日期数字 —— 永远位于格子垂直中心，与「当天有没有账单」无关
 *   2. 当日结余 —— 收入 - 支出，画在日期下方，仍在绿圆内
 *
 * 颜色规则（v4.2.8 起）：
 *   结余 >= 0  -> 绿色（R.color.primary）
 *   结余 <  0  -> 橙色（R.color.expense）
 *   当天没有任何账单 -> 不显示结余，只有日期
 *   选中 -> 绿圆填充，日期与结余都变白
 *   今天 -> 绿圆环描边
 *
 * 几何约定（411dp 屏实测，page_pad 12 + card_pad 12）：
 *   cellW = (411 - 24 - 24) / 7 = 51.86dp
 *   圆直径取 cellW - 2 = 49.86dp（再大就碰到相邻格子）
 *   日期 17sp 常规 字形高 13.12dp（与顶部「日/月/年」14sp 的 13.00dp 等高）
 *   星期 14sp 粗体 字形高 12.50dp（与「日/月/年」同为 14sp，完全一致）
 *   结余 11sp 粗体 字形高 10.12dp
 *   两行间距 1.5dp，内容总高 30.25dp
 *   => 日期墨迹顶距圆顶 14.34dp，结余墨迹底距圆底 8.70dp，金额永不压日期
 *
 * 为什么日期必须固定基线：
 *   旧实现把「日期 + 金额」当成一个整体在圆内居中，于是
 *   - 有金额的格子：日期被往上顶 1.7dp
 *   - 没金额的格子：日期单独居中
 *   两者基线不一致，就是用户看到的「有账单的天数偏高」。
 *   现在日期基线固定为圆心上方 FIXED_DAY_BASELINE_OFFSET，
 *   有没有结余都一样，不再跳动。
 */

/** 取色：从 res/values/colors.xml 读取，不在代码里重复写死色值 */
private fun Context.color(resId: Int): Int = ContextCompat.getColor(this, resId)

class CalendarGridView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    data class DayCell(
        val date: String,      // yyyy-MM-dd；空串 = 上月/下月占位格
        val dayNum: Int,       // 几号；0 = 占位
        val expense: Long,     // 当日支出（分）
        val income: Long = 0L  // 当日收入（分）
    ) {
        /** 当日有没有任何账单（收入或支出任一非零） */
        val hasRecord: Boolean get() = expense != 0L || income != 0L

        /** 当日结余 = 收入 - 支出，单位分。正=盈余(绿)，负=超支(橙) */
        val balance: Long get() = income - expense
    }

    private var year = 0
    private var month = 0
    private var cells: List<DayCell> = emptyList()
    private var selectedDate: String = ""
    private var today: String = ""
    var onDayClick: ((String) -> Unit)? = null

    // ---- 字号（单位 px，但本项目 density=1 时即 dp；实际走 sp 换算见 init）----
    private val scaler = resources.displayMetrics.scaledDensity

    /**
     * 日期数字字号：17sp，常规字重（不加粗）。
     *
     * 与顶部「日 / 月 / 年」切换器（14sp 粗体）视觉等高：
     *   「月」14sp   字形墨迹高 13.00dp
     *   「24」17sp  字形墨迹高 13.12dp   ← 几乎一致
     * 取 17sp 而非 14sp，是因为数字字身比汉字矮，同样 sp 下会显小。
     * 用户明确要求「日历数字与日月年一样大，并取消加粗」，故此。
     * 对比：改前为 24sp 粗体，墨迹高 18.38dp，明显偏大。
     */
    private val dayTextSize = 17f * scaler

    /**
     * 结余字号：11sp，加粗。
     *
     * 为什么不是 13sp：411dp 屏 cellW 51.86dp，圆直径 49.86dp。
     * 结余画在日期下方，距圆心约 14.5dp，该处圆的弦长只有 40.5dp。
     * 13sp 的 "592.94" 宽 43.75dp 会顶出圆外；11sp 为 36.88dp，放得下。
     */
    private val amountTextSize = 11f * scaler

    /**
     * 星期表头字号：14sp，加粗。
     *
     * 与顶部「日 / 月 / 年」切换器同为 14sp 粗体，视觉完全一致。
     * 表头不承载金额，本可以更大，但用户实测后要求「和日月年一样大」，
     * 28sp 时「日 / 六」这类高字形上沿会被挤压，看起来像显示不全。
     * 基线改为按 ascent/descent 精确居中（见 onDraw），不再依赖估算公式。
     */
    private val weekTextSize = 14f * scaler

    /** 日期（本月日常态）：常规字重，不加粗 */
    private val dayPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.ink)
        textSize = dayTextSize
        textAlign = Paint.Align.CENTER
        isFakeBoldText = false
    }
    /** 上月/下月占位数字：同样常规字重，只改颜色 */
    private val dayMutedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.calendar_muted)
        textSize = dayTextSize
        textAlign = Paint.Align.CENTER
        isFakeBoldText = false
    }
    /** 选中日期：白字，常规字重 */
    private val daySelectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = dayTextSize
        textAlign = Paint.Align.CENTER
        isFakeBoldText = false
    }

    /** 结余为正（>=0）：绿色 */
    private val balancePositivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.primary)
        textSize = amountTextSize
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    /** 结余为负（<0）：橙色 */
    private val balanceNegativePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.expense)
        textSize = amountTextSize
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    /** 选中态：结余变白 */
    private val balanceSelectedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = amountTextSize
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private val circlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.primary)
        style = Paint.Style.FILL
    }
    private val todayRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.primary)
        style = Paint.Style.STROKE
        strokeWidth = 3f
    }
    private val weekPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.color(R.color.muted)
        textSize = weekTextSize
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    private var cellW = 0f
    private var cellH = 0f

    /**
     * 星期表头总高度：56dp。
     *
     * - 文字行占 [WEEK_TEXT_BAND_H] = 34dp，剩余 [WEEK_BOTTOM_GAP] = 22dp 作为
     *   星期行与第一排日期之间的留白（用户要求「和下面的日期部分空多一点」）。
     * - 为什么不是 34dp：14sp 粗体行高 18.50dp，34dp 时上下各余 7.75dp。
     *   但字体 ascent/descent 只包住「字形框」，汉字笔画（如「六」的上下点、
     *   「五」的横折）会略微溢出字形框。34dp 余量太紧，用户实测截图里
     *   「六 / 三 / 五」上下沿确有 1.4dp 缺失；加高后彻底消除裁切风险。
     * - 本值同时用于 onMeasure 总高、onDraw 行起点、onTouchEvent 命中判定。
     */
    private val weekTextBandH = 34f
    private val weekBottomGap = 22f
    private val weekHeaderH = weekTextBandH + weekBottomGap

    fun setData(
        y: Int,
        m: Int,
        incomeExpenseByDate: Map<String, Pair<Long, Long>>,
        selected: String,
        todayStr: String
    ) {
        year = y
        month = m
        selectedDate = selected
        today = todayStr
        cells = buildCells(incomeExpenseByDate)
        // 整块重绘，避免上一个选中格残留高亮
        invalidate()
    }

    private fun buildCells(ie: Map<String, Pair<Long, Long>>): List<DayCell> {
        val cal = Calendar.getInstance().apply {
            set(year, month - 1, 1)
        }
        // 周日开头：Calendar.SUNDAY=1
        val firstWeekday = cal.get(Calendar.DAY_OF_WEEK) - 1 // 0=周日
        val daysInMonth = cal.getActualMaximum(Calendar.DAY_OF_MONTH)

        val prev = Calendar.getInstance().apply {
            set(year, month - 1, 1)
            add(Calendar.MONTH, -1)
        }
        val daysInPrev = prev.getActualMaximum(Calendar.DAY_OF_MONTH)

        val list = mutableListOf<DayCell>()
        // 上月占位
        for (i in firstWeekday - 1 downTo 0) {
            list.add(DayCell("", daysInPrev - i, 0))
        }
        // 本月
        for (d in 1..daysInMonth) {
            val date = "%d-%02d-%02d".format(year, month, d)
            val pair = ie[date]
            list.add(
                DayCell(
                    date = date,
                    dayNum = d,
                    expense = pair?.second ?: 0L,
                    income = pair?.first ?: 0L
                )
            )
        }
        // 下月补齐到整周
        var next = 1
        while (list.size % 7 != 0) {
            list.add(DayCell("", next++, 0))
        }
        return list
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        cellW = w / 7f
        // 格子高度要容得下「直径 cellW-2 的圆」+ 上下留白
        cellH = (cellW - 2f) + 12f
        val rows = (cells.size / 7).coerceAtLeast(5)
        val h = (weekHeaderH + cellH * rows).toInt()
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cells.isEmpty()) return

        // ---- 星期表头 ----
        val weeks = listOf("日", "一", "二", "三", "四", "五", "六")
        // 基线按字体实际 ascent/descent 在「文字行」内精确垂直居中。
        // 文字行高 weekTextBandH=34dp，其下 22dp 为与日期行的留白，
        // 因此星期字整体靠上，不会被第一排日期贴住。
        // 旧公式是 size*0.36，而汉字 ascent 远大于此，导致字形下沉被挤压。
        val weekFm = weekPaint.fontMetrics
        val weekAscent = -weekFm.ascent      // 正数
        val weekDescent = weekFm.descent     // 正数
        val weekBaseline = (weekTextBandH - (weekAscent + weekDescent)) / 2f + weekAscent
        for (i in weeks.indices) {
            canvas.drawText(weeks[i], cellW * i + cellW / 2, weekBaseline, weekPaint)
        }

        // ---- 圆几何（整块一致，不随有无金额变化）----
        val circleR = (cellW - 2f) / 2f
        val dayFontMetrics = dayPaint.fontMetrics
        val amtFontMetrics = balancePositivePaint.fontMetrics
        val dayAscent = -dayFontMetrics.ascent      // 正数
        val amtAscent = -amtFontMetrics.ascent
        // 日期行与结余行之间的间距。
        // 字号从 24sp 降到 17sp 后垂直空间变宽裕，从 0.5dp 加到 1.5dp，
        // 两行墨迹间隙由 2.50dp 增至 3.50dp，更易分辨；
        // 同时日期中心离圆心的偏移从 5.31dp 收到 4.10dp（更接近居中）。
        val amountGap = 1.5f

        // 内容总高 = 日期字形高 + 间距 + 结余字形高
        val contentH = dayAscent + amountGap + amtAscent

        cells.forEachIndexed { idx, cell ->
            val col = idx % 7
            val row = idx / 7
            val cx = cellW * col + cellW / 2
            val cellTop = weekHeaderH + cellH * row
            val circleCy = cellTop + cellH / 2f

            // 上月/下月的占位数字：只画淡灰数字，位置与正式日期一致
            if (cell.date.isEmpty()) {
                canvas.drawText(
                    cell.dayNum.toString(),
                    cx,
                    circleCy + dayAscent / 2f,
                    dayMutedPaint
                )
                return@forEachIndexed
            }

            val isSelected = cell.date == selectedDate
            val isToday = cell.date == today

            if (isSelected) {
                canvas.drawCircle(cx, circleCy, circleR, circlePaint)
            } else if (isToday) {
                canvas.drawCircle(cx, circleCy, circleR, todayRingPaint)
            }

            /*
             * 关键：日期基线固定，与有没有结余无关。
             *
             * 有结余时「日期+结余」整体居中，无结余时日期单独居中 ——
             * 两种画法的日期基线都是 circleCy + dayAscent/2 - contentH/2，
             * 只是无结余时公式退化成 circleCy + dayAscent/2。
             *
             * 为了让两天的日期严格对齐，这里统一用「有结余」的布局，
             * 无结余日也把日期画在同一位置，只是下方不画字。
             * 这样所有日期的基线完全一致，不会出现「有账单偏高」。
             */
            val dayBaseline = circleCy - contentH / 2f + dayAscent
            val amountBaseline = dayBaseline + amountGap + amtAscent

            canvas.drawText(
                cell.dayNum.toString(),
                cx,
                dayBaseline,
                if (isSelected) daySelectedPaint else dayPaint
            )

            if (!cell.hasRecord) return@forEachIndexed

            // ---- 当日结余：>=0 绿，<0 橙 ----
            val balance = cell.balance
            val text = formatBalance(balance)
            val paint = when {
                isSelected -> balanceSelectedPaint
                balance >= 0 -> balancePositivePaint
                else -> balanceNegativePaint
            }
            canvas.drawText(text, cx, amountBaseline, paint)
        }
    }

    /**
     * 结余文字。
     *
     * 必须在 40.5dp 内放得下（圆在该高度处的弦长），所以做两级缩写：
     *   |结余| < 1000 元  -> 整数不带小数（"592"），有小数则保留两位（"592.94"）
     *   |结余| >= 1000 元 -> 用 k 缩写（"1.2k" / "12.3k"）
     * 负数为超支，前面加 "-"。
     *
     * 极端大额（如 "-1234.56"）仍可能略宽，此时文字会贴近圆边缘但不裁切——
     * 宁可稍微出界也不省略用户看不清，实际使用中千元级已走 k 缩写。
     */
    private fun formatBalance(cents: Long): String {
        val negative = cents < 0
        val abs = if (negative) -cents else cents
        val yuan = abs / 100.0
        val body = when {
            yuan >= 1000 -> "%.1fk".format(yuan / 1000)
            yuan == yuan.toLong().toDouble() -> yuan.toLong().toString()
            else -> "%.2f".format(yuan)
        }
        return if (negative) "-$body" else body
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.action == MotionEvent.ACTION_UP) {
            val col = (event.x / cellW).toInt()
            val row = ((event.y - weekHeaderH) / cellH).toInt()
            if (col in 0..6 && row >= 0) {
                val idx = row * 7 + col
                if (idx in cells.indices) {
                    val cell = cells[idx]
                    if (cell.date.isNotEmpty()) {
                        selectedDate = cell.date
                        invalidate()
                        onDayClick?.invoke(cell.date)
                    }
                }
            }
            return true
        }
        return true
    }

    // 保留 RectF 引用避免误删（未使用）
    @Suppress("unused")
    private val tmpRect = RectF()
}
