package com.xiaozhangben.ledger.ui

import android.app.DatePickerDialog
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.Transaction
import com.xiaozhangben.ledger.databinding.FragmentStatsBinding
import com.xiaozhangben.ledger.databinding.ItemTxBinding
import com.xiaozhangben.ledger.util.fmtYuan
import com.xiaozhangben.ledger.util.todayStr
import java.util.Calendar

/*
 * 统计：日 / 月 / 年 三种视图。
 * 日 = 某一天的收支 + 支出分类饼图；月 = 收支 + 分类饼图 + 12 月趋势 + 每日支出；
 * 年 = 全年收支 + 支出分类饼图 + 12 个月盈亏柱状图。
 */
class StatsFragment : Fragment() {

    companion object {
        /** 当日账单超过这个数量时默认折叠，只显示前 COLLAPSED_COUNT 条 */
        private const val COLLAPSE_THRESHOLD = 5
        private const val COLLAPSED_COUNT = 4
    }

    private var _binding: FragmentStatsBinding? = null
    private val binding get() = _binding!!

    private var mode = "month"
    private var monthViewMode = "chart"   // chart | calendar
    private var calSelectedDay = todayStr()
    private var y = Calendar.getInstance().get(Calendar.YEAR)
    private var m = Calendar.getInstance().get(Calendar.MONTH) + 1
    private var day = todayStr()
    private var year = Calendar.getInstance().get(Calendar.YEAR)

    private lateinit var dayDetailAdapter: TxAdapter

    private data class CategoryExpense(
        val categoryId: String,
        val name: String,
        val amount: Long
    )

    // 与饼图扇区一一对应，点击时用 categoryId 精确取数，不能用可能重名的分类名称反查。
    private var pieCategoryIds: List<String> = emptyList()
    private var categoryDialog: AlertDialog? = null

    /** 删除一笔流水的确认弹窗；日视图与日历两个列表共用 */
    private val deleteHandler: (String) -> Unit = { id ->
        AlertDialog.Builder(requireContext())
            .setTitle("删除这笔记录？")
            .setMessage("删除后无法恢复（可在「备份」页从自动备份恢复）。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ ->
                Ledger.deleteTransaction(id)
                // 删除后同步刷新全部页面（首页 / 账单 / 统计 / 账户）
                (activity as? MainActivity)?.refreshAll()
            }
            .show()
    }

    /** 编辑一笔流水 */
    private val editHandler: (String) -> Unit = { id ->
        (activity as? MainActivity)?.startEditTransaction(id)
    }

    // 日视图「当日账单」的折叠状态
    private var dayDetailExpanded = false
    // 月历当日流水的折叠状态
    private var calDayExpanded = false

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentStatsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.btnSegDay.setOnClickListener { setMode("day") }
        binding.btnSegMonth.setOnClickListener { setMode("month") }
        binding.btnSegYear.setOnClickListener { setMode("year") }
        binding.btnPrevMonth.setOnClickListener { navStep(-1) }
        binding.btnNextMonth.setOnClickListener { navStep(1) }
        binding.monthLabel.setOnClickListener { if (mode == "day") showDatePicker() }

        // 月视图：图表 / 日历 切换
        binding.btnViewChart.setOnClickListener { setMonthView("chart") }
        binding.btnViewCalendar.setOnClickListener { setMonthView("calendar") }

        // 日历选中日期的明细列表 + 日视图当日账单，共用同一套 TxAdapter（同一个简明信息栏布局）
        dayDetailAdapter = TxAdapter(
            onEdit = editHandler,
            onDelete = deleteHandler
        )
        // 日历当日流水不再用 RecyclerView（见 renderCalDayList 注释），这里只配置日视图列表
        binding.dayDetailList.layoutManager = LinearLayoutManager(requireContext())
        binding.dayDetailList.adapter = dayDetailAdapter

        // 展开 / 收起：只控制显示条数，不动数据
        binding.dayDetailToggle.btnExpandToggle.setOnClickListener {
            dayDetailExpanded = !dayDetailExpanded
            renderDayTransactions()
        }
        binding.calDayToggle.btnExpandToggle.setOnClickListener {
            calDayExpanded = !calDayExpanded
            renderCalendarDayDetail()
        }

        binding.calendarGrid.onDayClick = { date ->
            calSelectedDay = date
            // 切换日期后恢复默认折叠状态
            calDayExpanded = false
            renderCalendarDayDetail()
        }

        binding.pieChart.contentDescription = "支出分类占比，点击圆环扇区查看分类流水"
        binding.pieChart.onSliceClick = { index ->
            pieCategoryIds.getOrNull(index)?.let(::showCategoryTransactions)
        }
        refresh()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (hidden) {
            dismissCategoryDialog()
        } else if (isAdded) {
            refresh()
        }
    }

    private fun setMode(newMode: String) {
        if (mode == newMode) return
        mode = newMode
        refresh()
    }

    private fun setMonthView(v: String) {
        if (monthViewMode == v) return
        monthViewMode = v
        refresh()
    }

    private fun navStep(dir: Int) {
        when (mode) {
            "day" -> {
                day = shiftDay(dir)
                dayDetailExpanded = false   // 切到别的日期，恢复默认折叠
            }
            "month" -> {
                m += dir
                if (m == 0) {
                    m = 12
                    y--
                }
                if (m == 13) {
                    m = 1
                    y++
                }
                calDayExpanded = false
            }
            "year" -> year += dir
        }
        refresh()
    }

    private fun shiftDay(dir: Int): String {
        val p = day.split("-")
        val c = Calendar.getInstance().apply {
            set(p[0].toInt(), p[1].toInt() - 1, p[2].toInt())
            add(Calendar.DAY_OF_MONTH, dir)
        }
        return "%d-%02d-%02d".format(
            c.get(Calendar.YEAR),
            c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH)
        )
    }

    private fun showDatePicker() {
        val p = day.split("-")
        DatePickerDialog(
            requireContext(),
            { _, yy, mm, dd ->
                day = "%d-%02d-%02d".format(yy, mm + 1, dd)
                dayDetailExpanded = false
                refresh()
            },
            p[0].toInt(), p[1].toInt() - 1, p[2].toInt()
        ).show()
    }

    fun refresh() {
        if (_binding == null) return
        // 账本、日期或统计数据刷新后，旧弹窗不再代表当前筛选条件，直接关闭避免展示陈旧数据。
        dismissCategoryDialog()
        updateSeg()
        when (mode) {
            "day" -> {
                binding.budgetCard.visibility = View.GONE
                renderDay()
            }
            "month" -> {
                renderSelectedBudget()
                renderMonth()
            }
            "year" -> {
                binding.budgetCard.visibility = View.GONE
                renderYear()
            }
        }
    }

    /** 月视图预算跟随浏览年月；日/年视图不显示预算。 */
    private fun renderSelectedBudget() {
        renderBudgetCard(
            card = binding.budgetCard,
            titleView = binding.tvBudgetTitle,
            scopeView = binding.tvBudgetScope,
            amountView = binding.tvBudgetAmount,
            spentView = binding.tvBudgetSpent,
            percentView = binding.tvBudgetPercent,
            remainingView = binding.tvBudgetRemaining,
            progressTrack = binding.budgetProgressTrack,
            progressFill = binding.budgetProgressFill,
            showSystemMonth = true,
            year = y,
            month = m
        )
    }

    private fun renderDay() {
        binding.monthLabel.text = dayLabel(day)
        bindSummary(Ledger.dayStats(day))
        binding.pieTitle.text = "当日支出分类占比"
        binding.pieChart.setEmptyText("当日暂无支出")
        bindExpensePie("day")
        binding.pieCard.visibility = View.VISIBLE
        binding.dayDetailCard.visibility = View.VISIBLE
        renderDayTransactions()
        binding.monthViewSegBox.visibility = View.GONE
        binding.calendarCard.visibility = View.GONE
        binding.lineCard.visibility = View.GONE
        binding.barCard.visibility = View.GONE
        binding.yearCard.visibility = View.GONE
    }

    /**
     * 日视图「当日账单」：展示选中日期的全部流水（支出 + 收入 + 转账）。
     * 数据来自 Ledger.transactionsOn(day)，与上方统计卡片、饼图同源同口径。
     */
    private fun renderDayTransactions() {
        val all = Ledger.transactionsOn(day)
        binding.dayDetailCount.text = if (all.isEmpty()) "" else "共 ${all.size} 笔"
        renderCollapsible(
            all = all,
            expanded = dayDetailExpanded,
            adapter = dayDetailAdapter,
            listView = binding.dayDetailList,
            toggleButton = binding.dayDetailToggle.btnExpandToggle,
            emptyView = binding.dayDetailEmpty.tvEmptyDay
        )
    }

    /**
     * 通用的「折叠渲染」：只决定显示几条，不修改数据本身。
     * - 笔数 <= COLLAPSE_THRESHOLD：全部显示，隐藏按钮
     * - 否则：折叠时显示前 COLLAPSED_COUNT 条，按钮文案「展开全部」；展开后「收起」
     */
    private fun renderCollapsible(
        all: List<com.xiaozhangben.ledger.data.Transaction>,
        expanded: Boolean,
        adapter: TxAdapter,
        listView: androidx.recyclerview.widget.RecyclerView,
        toggleButton: Button,
        emptyView: View
    ) {
        if (all.isEmpty()) {
            adapter.submit(emptyList())
            listView.visibility = View.GONE
            toggleButton.visibility = View.GONE
            emptyView.visibility = View.VISIBLE
            return
        }
        emptyView.visibility = View.GONE
        listView.visibility = View.VISIBLE

        val needCollapse = all.size > COLLAPSE_THRESHOLD
        val shown = if (needCollapse && !expanded) all.take(COLLAPSED_COUNT) else all
        adapter.submit(shown.map { TxAdapter.Row.Item(it) })

        if (needCollapse) {
            toggleButton.visibility = View.VISIBLE
            toggleButton.text = if (expanded) {
                "收起"
            } else {
                "展开全部（还有 ${all.size - COLLAPSED_COUNT} 笔）"
            }
        } else {
            toggleButton.visibility = View.GONE
        }
    }

    private fun renderMonth() {
        binding.monthLabel.text = "$y 年 $m 月"
        bindSummary(Ledger.monthStats(y, m))
        binding.monthViewSegBox.visibility = View.VISIBLE
        // 日视图的「当日账单」卡片必须隐藏：否则从「日」切到「月/年」后它会一直留在页面上，
        // 既占掉大量竖向空间把日历底部推出屏幕（表现为「展开」点了没反应），
        // 又造成页面残留（只有退出重进才消失）。
        binding.dayDetailCard.visibility = View.GONE
        updateMonthViewSeg()

        if (monthViewMode == "chart") {
            binding.pieCard.visibility = View.VISIBLE
            binding.lineCard.visibility = View.VISIBLE
            binding.barCard.visibility = View.VISIBLE
            binding.calendarCard.visibility = View.GONE
            binding.pieTitle.text = "支出分类占比"
            binding.pieChart.setEmptyText("本月暂无支出")
            bindExpensePie("month")
            binding.lineChart.setData(Ledger.last12Months())
            binding.barChart.setData(Ledger.dailyExpense(y, m))
        } else {
            binding.pieCard.visibility = View.GONE
            binding.lineCard.visibility = View.GONE
            binding.barCard.visibility = View.GONE
            binding.calendarCard.visibility = View.VISIBLE
            renderCalendar()
        }
        binding.yearCard.visibility = View.GONE
    }

    private fun renderYear() {
        binding.monthLabel.text = "$year 年"
        bindSummary(Ledger.yearStats(year))
        binding.profitChart.setData(Ledger.monthlyProfit(year))
        binding.monthViewSegBox.visibility = View.GONE
        binding.calendarCard.visibility = View.GONE
        binding.pieTitle.text = "全年支出分类占比"
        binding.pieChart.setEmptyText("本年暂无支出")
        bindExpensePie("year")
        binding.pieCard.visibility = View.VISIBLE
        binding.lineCard.visibility = View.GONE
        binding.barCard.visibility = View.GONE
        // 同 renderMonth：日视图的「当日账单」卡片不能在年视图残留
        binding.dayDetailCard.visibility = View.GONE
        binding.yearCard.visibility = View.VISIBLE
    }

    /* ---------- 支出分类下钻 ---------- */

    /** 饼图与点击下钻共用同一份按 categoryId 分组的数据，避免分类重名导致串单。 */
    private fun bindExpensePie(rangeMode: String) {
        val data = expensesInRange(rangeMode)
            .groupBy { it.categoryId }
            .map { (categoryId, txs) ->
                CategoryExpense(
                    categoryId = categoryId,
                    name = Ledger.categoryById(categoryId)?.name ?: "未分类",
                    amount = txs.sumOf { it.amount }
                )
            }
            .sortedWith(
                compareByDescending<CategoryExpense> { it.amount }
                    .thenBy { it.categoryId }
            )
        pieCategoryIds = data.map { it.categoryId }
        binding.pieChart.setData(data.map { it.name to it.amount })
    }

    /** 只从当前账本可见流水中取支出，并严格限定在当前日 / 月 / 年范围。 */
    private fun expensesInRange(rangeMode: String): List<Transaction> {
        val monthPrefix = "%d-%02d-".format(y, m)
        val yearPrefix = "$year-"
        return Ledger.visibleTransactions.filter { t ->
            t.kind == "expense" && when (rangeMode) {
                "day" -> t.date == day
                "month" -> t.date.startsWith(monthPrefix)
                "year" -> t.date.startsWith(yearPrefix)
                else -> false
            }
        }
    }

    private fun rangeLabel(rangeMode: String): String = when (rangeMode) {
        "day" -> dayLabel(day)
        "month" -> "$y 年 $m 月"
        "year" -> "$year 年"
        else -> "当前范围"
    }

    private fun showCategoryTransactions(categoryId: String) {
        if (_binding == null || !isAdded) return
        val ctx = context ?: return
        val rangeMode = mode
        val categoryName = Ledger.categoryById(categoryId)?.name ?: "未分类"
        val txs = expensesInRange(rangeMode)
            .filter { it.categoryId == categoryId }
            .sortedWith(
                compareByDescending<Transaction> { it.date }
                    .thenByDescending { it.createdAt }
                    .thenByDescending { it.id }
            )

        dismissCategoryDialog()
        val builder = AlertDialog.Builder(ctx)
            .setTitle("$categoryName · ${rangeLabel(rangeMode)} · ${txs.size} 笔")
            .setNegativeButton("关闭", null)

        if (txs.isEmpty()) {
            builder.setMessage("该分类在当前账本和时间范围内暂无支出流水")
        } else {
            val list = RecyclerView(ctx).apply {
                layoutManager = LinearLayoutManager(ctx)
                adapter = CategoryTransactionAdapter(txs)
                overScrollMode = View.OVER_SCROLL_NEVER
            }
            builder.setView(list)
        }

        val dialog = builder.create()
        categoryDialog = dialog
        dialog.setOnDismissListener {
            if (categoryDialog === dialog) categoryDialog = null
        }
        dialog.show()
    }

    private fun dismissCategoryDialog() {
        val dialog = categoryDialog ?: return
        categoryDialog = null
        dialog.dismiss()
    }

    /* ---------- 月视图·日历 ---------- */

    private fun renderCalendar() {
        // 保证选中日期落在当前显示月份内
        val prefix = "%d-%02d".format(y, m)
        if (!calSelectedDay.startsWith(prefix)) {
            calSelectedDay = "$prefix-01"
        }
        // 日历格子同时拿到收入与支出，再由格子自己算「结余 = 收入 - 支出」显示：
        //   结余 >= 0 绿色、< 0 橙色、当天无账单则不显示结余。
        // 之前的 dailyExpense 只返回支出，导致「只有收入的那天」格子上什么都不显示。
        val ieMap = Ledger.dailyIncomeExpense(y, m)
        binding.calendarGrid.setData(y, m, ieMap, calSelectedDay, todayStr())
        renderCalendarDayDetail()
    }

    private fun renderCalendarDayDetail() {
        val p = calSelectedDay.split("-")
        binding.calDayTitle.text =
            "${p[1].toInt()} 月 ${p[2].toInt()} 日"
        // 与 dayStats / dailyExpense 用同一个 `date == 选中日` 口径
        val txs = Ledger.transactionsOn(calSelectedDay)
        val inc = txs.filter { it.kind == "income" }.sumOf { it.amount }
        val exp = txs.filter { it.kind == "expense" }.sumOf { it.amount }
        binding.calDaySummary.text =
            "收入 ${fmtYuan(inc)}　支出 ${fmtYuan(exp)}　结余 ${fmtYuan(inc - exp)}"
        renderCalDayList(txs)
    }

    /**
     * 日历当日流水逐条渲染到 LinearLayout。
     *
     * 为什么不用 RecyclerView：RecyclerView 在 ScrollView 内部以 wrap_content 测量时，
     * 高度受父容器测量约束限制，会按「可见区域能放几条」来定高度，
     * 于是「展开」后只显示第一条、其余都渲染不出来（v4.2.3 及更早的问题）。
     * 当日流水一般只有几条、没有复用必要，直接 addView 最简单也最可靠。
     */
    private fun renderCalDayList(all: List<com.xiaozhangben.ledger.data.Transaction>) {
        val box = binding.calDayList
        val toggle = binding.calDayToggle.btnExpandToggle
        val empty = binding.calDayEmpty.tvEmptyDay
        box.removeAllViews()

        if (all.isEmpty()) {
            toggle.visibility = View.GONE
            empty.visibility = View.VISIBLE
            return
        }
        empty.visibility = View.GONE

        val needCollapse = all.size > COLLAPSE_THRESHOLD
        val shown = if (needCollapse && !calDayExpanded) all.take(COLLAPSED_COUNT) else all

        val adapter = TxAdapter(onEdit = editHandler, onDelete = deleteHandler)

        shown.forEach { t ->
            val itemBinding = ItemTxBinding.inflate(layoutInflater, box, false)
            adapter.bindItemView(itemBinding, t)
            box.addView(itemBinding.root)
        }

        if (needCollapse) {
            toggle.visibility = View.VISIBLE
            toggle.text = if (calDayExpanded) {
                "收起"
            } else {
                "展开全部（还有 ${all.size - COLLAPSED_COUNT} 笔）"
            }
        } else {
            toggle.visibility = View.GONE
        }
    }

    private fun updateMonthViewSeg() {
        segStyle(binding.btnViewChart, monthViewMode == "chart")
        segStyle(binding.btnViewCalendar, monthViewMode == "calendar")
    }

    private fun bindSummary(s: Ledger.MonthStat) {
        binding.tvInc.text = fmtYuan(s.inc)
        binding.tvExp.text = fmtYuan(s.exp)
        binding.tvBal.text = fmtYuan(s.balance)
        binding.tvBal.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (s.balance >= 0) R.color.income else R.color.expense
            )
        )
    }

    private fun dayLabel(ymd: String): String {
        val p = ymd.split("-")
        return "${p[0]} 年 ${p[1].toInt()} 月 ${p[2].toInt()} 日"
    }

    private fun updateSeg() {
        segStyle(binding.btnSegDay, mode == "day")
        segStyle(binding.btnSegMonth, mode == "month")
        segStyle(binding.btnSegYear, mode == "year")
    }

    // 参数类型用 TextView：日/月/年是 Button，「图表/日历」已换成 TextView（避免
    // Material 主题对 Button 施加的 textScaleX/内缩导致文字被压扁、上下不居中）。
    // Button 继承自 TextView，所以两个分段选择器共用这一个方法。
    private fun segStyle(btn: TextView, active: Boolean) {
        // 选中态：绿底 + 白字（底色统一为 primary，与首页大卡片同色），
        // 日/月/年 与 图表/日历 两个分段选择器都走这里。
        btn.background = ContextCompat.getDrawable(
            requireContext(),
            if (active) R.drawable.bg_seg_active_green else R.drawable.bg_seg_inactive
        )
        btn.setTextColor(
            ContextCompat.getColor(
                requireContext(),
                if (active) R.color.white else R.color.muted
            )
        )
        btn.setTypeface(
            btn.typeface,
            if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )
    }

    /** 只读下钻行：日期、分类/备注、金额；复用现有 ItemTx，不提供编辑或删除入口。 */
    private inner class CategoryTransactionAdapter(
        private val items: List<Transaction>
    ) : RecyclerView.Adapter<CategoryTransactionAdapter.ViewHolder>() {

        inner class ViewHolder(val binding: ItemTxBinding) : RecyclerView.ViewHolder(binding.root)

        override fun getItemCount(): Int = items.size

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder =
            ViewHolder(ItemTxBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun onBindViewHolder(holder: ViewHolder, position: Int) {
            val tx = items[position]
            val b = holder.binding
            val category = Ledger.categoryById(tx.categoryId)
            val note = tx.note.trim()

            b.txIcon.text = category?.icon ?: "🧾"
            b.txTitle.text = tx.date
            b.txSub.text = listOf(category?.name ?: "未分类", note)
                .filter { it.isNotEmpty() }
                .joinToString(" · ")
            b.txSub.maxLines = 2
            b.txAmount.text = "-" + fmtYuan(tx.amount)
            b.txAmount.setTextColor(ContextCompat.getColor(b.root.context, R.color.expense))
            b.btnTxEdit.visibility = View.GONE
            b.btnTxDelete.visibility = View.GONE
            b.root.setOnClickListener(null)
        }
    }

    override fun onDestroyView() {
        dismissCategoryDialog()
        _binding?.pieChart?.onSliceClick = null
        super.onDestroyView()
        _binding = null
    }
}
