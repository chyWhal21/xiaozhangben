package com.xiaozhangben.ledger.ui

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.ACCOUNT_TYPES
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.Transaction
import com.xiaozhangben.ledger.databinding.FragmentHomeBinding
import com.xiaozhangben.ledger.databinding.ItemDayHeaderBinding
import com.xiaozhangben.ledger.databinding.ItemTxBinding
import com.xiaozhangben.ledger.util.fmtCents
import com.xiaozhangben.ledger.util.fmtDateCN
import com.xiaozhangben.ledger.util.fmtYuan
import com.xiaozhangben.ledger.util.todayStr
import com.xiaozhangben.ledger.util.weekdayCN
import java.util.Calendar

/*
 * 首页：本月结余大卡 + 收支趋势图 + 最近 3 条记录。
 * 完整流水列表在「账单」页。
 */
class HomeFragment : Fragment() {

    private var _binding: FragmentHomeBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: TxAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentHomeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = TxAdapter(
            onEdit = { id -> (activity as? MainActivity)?.startEditTransaction(id) },
            onDelete = { id -> confirmDelete(id) }
        )
        binding.txList.layoutManager = LinearLayoutManager(requireContext())
        binding.txList.adapter = adapter

        binding.trendChart.setData(Ledger.last12Months())

        // 「全部 ›」：跳到账单页
        binding.btnViewAll.setOnClickListener {
            (activity as? MainActivity)?.showBillsTab()
        }
        binding.btnManageAccounts.setOnClickListener {
            (activity as? MainActivity)?.openAccounts()
        }
        refresh()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && isAdded) refresh()
    }

    fun refresh() {
        renderSummary()
        renderBudget()
        renderAccounts()
        binding.trendChart.setData(Ledger.last12Months())
        renderRecent()
    }

    /**
     * 首页预算栏下方的账户余额预览：只占一行高度，每个账户一张小卡片。
     * 余额是全局的（跨账本），点任意卡片可进入账户管理。
     */
    private fun renderAccounts() {
        val accounts = Ledger.accounts
        if (accounts.isEmpty()) {
            binding.accountsPreviewRow.visibility = View.GONE
            return
        }
        binding.accountsPreviewRow.visibility = View.VISIBLE
        binding.tvHomeTotalAssets.text = fmtYuan(Ledger.totalAssets())
        binding.homeAccountList.removeAllViews()
        accounts.forEach { account ->
            val balance = Ledger.balanceOf(account.id)
            val type = ACCOUNT_TYPES.find { it.v == account.type }
            val chip = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                background = ContextCompat.getDrawable(requireContext(), R.drawable.bg_chip)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                isClickable = true
                isFocusable = true
                contentDescription =
                    "账户 ${account.name}，余额 ${fmtYuan(balance)}，点击管理账户"
                setOnClickListener {
                    (activity as? MainActivity)?.openAccounts()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply {
                    setMargins(0, 0, dp(8), 0)
                }
            }
            chip.addView(TextView(requireContext()).apply {
                text = "${type?.e ?: "👛"} ${account.name}"
                textSize = 11f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.muted))
            })
            chip.addView(TextView(requireContext()).apply {
                text = fmtYuan(balance)
                textSize = 14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        requireContext(),
                        if (balance < 0L) R.color.expense else R.color.ink
                    )
                )
                setPadding(0, dp(1), 0, 0)
            })
            binding.homeAccountList.addView(chip)
        }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun renderBudget() {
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
            showSystemMonth = false
        )
    }

    private fun renderSummary() {
        val now = Calendar.getInstance()
        val s = Ledger.monthStats(now.get(Calendar.YEAR), now.get(Calendar.MONTH) + 1)
        binding.tvMonthExpense.text = fmtCents(s.exp)
        binding.tvMonthIncome.text = fmtCents(s.inc)
        binding.tvMonthBalance.text = fmtCents(s.balance)
    }

    private fun renderRecent() {
        val recent = Ledger.visibleTransactions
            .sortedWith(compareByDescending<Transaction> { it.date }.thenByDescending { it.createdAt })
            .take(3)
        if (recent.isEmpty()) {
            adapter.submit(emptyList())
            binding.txList.visibility = View.GONE
            binding.tvEmpty.visibility = View.VISIBLE
            return
        }
        binding.txList.visibility = View.VISIBLE
        binding.tvEmpty.visibility = View.GONE
        val groups = LinkedHashMap<String, MutableList<Transaction>>()
        for (t in recent) {
            groups.getOrPut(t.date) { mutableListOf() }.add(t)
        }
        val rows = mutableListOf<TxAdapter.Row>()
        for ((date, items) in groups) {
            val dayExp = items.filter { it.kind == "expense" }.sumOf { it.amount }
            val dayInc = items.filter { it.kind == "income" }.sumOf { it.amount }
            rows.add(TxAdapter.Row.Header(date, dayInc, dayExp))
            items.forEach { rows.add(TxAdapter.Row.Item(it)) }
        }
        adapter.submit(rows)
    }

    private fun confirmDelete(id: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("删除这笔记录？")
            .setMessage("删除后无法恢复（可在「备份」页从自动备份恢复）。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ ->
                Ledger.deleteTransaction(id)
                refresh()
            }
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

/**
 * 首页与统计页共用的预算卡渲染。
 * [showSystemMonth] 为 true 时显示统计页正在浏览的完整年月；
 * 首页保持“本月预算”并使用传入的默认当前系统年月。
 */
internal fun renderBudgetCard(
    card: View,
    titleView: TextView,
    scopeView: TextView,
    amountView: TextView,
    spentView: TextView,
    percentView: TextView,
    remainingView: TextView,
    progressTrack: View,
    progressFill: View,
    showSystemMonth: Boolean,
    year: Int = Calendar.getInstance().get(Calendar.YEAR),
    month: Int = Calendar.getInstance().get(Calendar.MONTH) + 1
) {
    val currentYear = year
    val currentMonth = month
    val budget = Ledger.currentBudgetView(currentYear, currentMonth)
    if (budget == null) {
        card.visibility = View.GONE
        return
    }

    card.visibility = View.VISIBLE
    titleView.text = if (showSystemMonth) {
        "月预算 · ${currentYear}年${currentMonth}月"
    } else {
        "本月预算"
    }
    amountView.text = "预算 ${fmtYuan(budget.amount)}"
    spentView.text = "已用 ${fmtYuan(budget.spent)}"
    percentView.text = "已用 ${budget.percent}%"
    remainingView.text = if (budget.over) {
        "超支 ${fmtYuan(-budget.remaining)}"
    } else {
        "剩余 ${fmtYuan(budget.remaining)}"
    }

    val showGlobalScope = budget.scope == "global" && Ledger.currentBookId.isNotEmpty()
    scopeView.text = "（全局预算）"
    scopeView.visibility = if (showGlobalScope) View.VISIBLE else View.GONE

    val color = ContextCompat.getColor(
        card.context,
        if (budget.over) R.color.expense else R.color.primary
    )
    percentView.setTextColor(color)
    remainingView.setTextColor(color)
    progressFill.background = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = 4 * card.resources.displayMetrics.density
        setColor(color)
    }

    // 等轨道完成测量后取其实际宽度，100% 最多等于轨道宽度，超支不会越界。
    progressTrack.post {
        val params = progressFill.layoutParams
        val targetWidth = (progressTrack.width.toLong() * budget.barPercent / 100L).toInt()
        if (params.width != targetWidth) {
            params.width = targetWidth
            progressFill.layoutParams = params
        }
    }
}

/* ---------- 流水列表适配器（带日期分组头，首页 / 账单页共用） ---------- */

class TxAdapter(
    private val onEdit: (String) -> Unit,
    private val onDelete: (String) -> Unit
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    sealed class Row {
        data class Header(val date: String, val dayInc: Long, val dayExp: Long) : Row()
        data class Item(val tx: Transaction) : Row()
    }

    private var rows: List<Row> = emptyList()

    fun submit(list: List<Row>) {
        rows = list
        notifyDataSetChanged()
    }

    /**
     * 追加一批行（账单页分页加载用）。
     *
     * 与 [submit] 的区别：走 notifyItemRangeInserted 而不是全量刷新，
     * 避免已渲染的条目闪烁、也保住滚动位置。
     * 只做追加，不做去重 —— 去重由调用方（BillsFragment 的分页状态机）保证。
     */
    fun append(more: List<Row>) {
        if (more.isEmpty()) return
        val start = rows.size
        rows = rows + more
        notifyItemRangeInserted(start, more.size)
    }

    /** 返回当前已提交的行数，供页脚定位使用 */
    fun rowCount(): Int = rows.size

    override fun getItemCount() = rows.size
    override fun getItemViewType(position: Int) = if (rows[position] is Row.Header) 0 else 1

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val inflater = LayoutInflater.from(parent.context)
        return if (viewType == 0) {
            HeaderVH(ItemDayHeaderBinding.inflate(inflater, parent, false))
        } else {
            ItemVH(ItemTxBinding.inflate(inflater, parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val row = rows[position]) {
            is Row.Header -> {
                val h = holder as HeaderVH
                bindHeaderView(h.binding, row)
            }
            is Row.Item -> {
                val v = holder as ItemVH
                bindItem(v, row.tx)
            }
        }
    }

    /**
     * 把日期分组头绑定到任意 [ItemDayHeaderBinding]。
     *
     * 抽成公开方法，让账单页（自带 header/footer 的适配器）能复用同一套渲染，
     * 而不必借用本 adapter 的 ViewHolder —— RecyclerView 不允许跨 adapter 复用 VH。
     */
    fun bindHeaderView(b: ItemDayHeaderBinding, row: Row.Header?) {
        if (row == null) return
        val title = if (row.date == todayStr()) {
            "今天 · ${weekdayCN(row.date)}"
        } else {
            "${fmtDateCN(row.date)} · ${weekdayCN(row.date)}"
        }
        b.dayTitle.text = title
        val parts = mutableListOf<String>()
        if (row.dayInc > 0) parts.add("收${fmtYuan(row.dayInc)}")
        if (row.dayExp > 0) parts.add("支${fmtYuan(row.dayExp)}")
        b.daySubtotal.text = parts.joinToString("　")
    }

    private fun bindItem(v: ItemVH, t: Transaction) {
        bindItemView(v.binding, t)
    }

    /**
     * 把一条流水绑定到任意 [ItemTxBinding] 上。
     *
     * 抽成公开方法，是为了让「日历当日流水」这类一次只渲染少量条目的地方
     * 复用同一套简明信息栏渲染逻辑，而不必依赖 RecyclerView
     * （RecyclerView 在 ScrollView 里用 wrap_content 时高度会被测量约束截断，
     *  导致「展开后只显示一条」）。
     */
    fun bindItemView(b: ItemTxBinding, t: Transaction, pendingDeleted: Boolean = false) {
        val ctx = b.root.context
        val cat = Ledger.categoryById(t.categoryId)
        val from = Ledger.accountById(t.fromAccountId)
        val to = Ledger.accountById(t.toAccountId)
        val note = t.note.trim()

        if (t.kind == "transfer") {
            b.txIcon.text = "🔁"
            b.txTitle.text = "转账"
            // 副标题 = 账户流向 [+ 备注]，备注为空时不显示占位文字
            val parts = mutableListOf("${from?.name ?: "?"} → ${to?.name ?: "?"}")
            if (note.isNotEmpty()) parts.add(note)
            b.txSub.text = parts.joinToString(" · ")
            b.txSub.visibility = View.VISIBLE
            b.txAmount.text = fmtYuan(t.amount)
            b.txAmount.setTextColor(ContextCompat.getColor(ctx, R.color.ink))
            b.txIcon.background = circleBg(ctx, R.color.transfer_bg)
        } else {
            val isExp = t.kind == "expense"
            b.txIcon.text = cat?.icon ?: "🧾"
            b.txTitle.text = cat?.name ?: "未分类"
            // 副标题 = 账户名 [+ 备注]。备注是账单里真实保存的数据。
            val parts = mutableListOf<String>()
            from?.name?.let { parts.add(it) }
            if (note.isNotEmpty()) parts.add(note)
            b.txSub.text = parts.joinToString(" · ")
            // 账户被删/异常时至少还有备注可看；两者都空才隐藏副标题，避免占位空行撑高卡片
            b.txSub.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE
            b.txAmount.text = (if (isExp) "-" else "+") + fmtYuan(t.amount)
            b.txAmount.setTextColor(
                ContextCompat.getColor(ctx, if (isExp) R.color.ink else R.color.income)
            )
            b.txIcon.background =
                circleBg(ctx, if (isExp) R.color.expense_bg else R.color.income_bg)
        }

        b.btnTxEdit.setOnClickListener { onEdit(t.id) }
        b.btnTxDelete.setOnClickListener { onDelete(t.id) }
        b.root.setOnClickListener { onEdit(t.id) }

        b.root.alpha = if (pendingDeleted) 0.55f else 1f
        if (pendingDeleted) {
            val oldSub = b.txSub.text?.toString().orEmpty()
            b.txSub.text = if (oldSub.isBlank()) "待删除" else "$oldSub · 待删除"
            b.txSub.visibility = View.VISIBLE
        }
    }

    private fun circleBg(ctx: android.content.Context, colorRes: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ContextCompat.getColor(ctx, colorRes))
        }

    class HeaderVH(val binding: ItemDayHeaderBinding) : RecyclerView.ViewHolder(binding.root)
    class ItemVH(val binding: ItemTxBinding) : RecyclerView.ViewHolder(binding.root)
}
