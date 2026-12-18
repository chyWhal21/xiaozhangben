package com.xiaozhangben.ledger.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaozhangben.ledger.databinding.DialogRecurringRuleBinding
import com.xiaozhangben.ledger.databinding.FragmentRecurringRulesBinding
import com.xiaozhangben.ledger.databinding.ItemRecurringRuleBinding
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.RecurringRule
import com.xiaozhangben.ledger.util.RecurringRules
import com.xiaozhangben.ledger.util.fmtYuan
import com.xiaozhangben.ledger.util.parseYuanToCents
import com.xiaozhangben.ledger.util.plainYuan
import com.xiaozhangben.ledger.util.todayStr
import com.xiaozhangben.ledger.util.uuid

/** 每月自动记账规则管理页（规则存 settings.recurringRules，不新增数据库表）。 */
class RecurringRulesFragment : Fragment() {

    private var _binding: FragmentRecurringRulesBinding? = null
    private val binding get() = _binding!!
    private var adapter: RecurringRuleAdapter? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentRecurringRulesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = RecurringRuleAdapter(
            onToggle = { rule, enabled ->
                val today = todayStr()
                val updated = RecurringRules.withEnabled(rule, enabled, today)
                replaceAndPersist(rule.id, updated) { if (enabled) "规则已启用" else "规则已停用" }
            },
            onEdit = { rule -> showEditor(rule) },
            onDelete = { rule -> confirmDelete(rule) }
        )
        binding.recurringList.layoutManager = LinearLayoutManager(requireContext())
        binding.recurringList.adapter = adapter
        binding.btnAddRecurring.setOnClickListener { showEditor(null) }
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) refresh()
    }

    fun refresh() {
        val b = _binding ?: return
        val rules = Ledger.getRecurringRules()
        adapter?.submit(rules)
        b.tvRecurringEmpty.visibility = if (rules.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun replaceAndPersist(ruleId: String, updated: RecurringRule, toastMessage: (() -> String)?) {
        val next = Ledger.getRecurringRules().map { if (it.id == ruleId) updated else it }
        persist(next, toastMessage)
    }

    private fun persist(rules: List<RecurringRule>, toastMessage: (() -> String)?) {
        Ledger.saveRecurringRules(rules)?.let {
            toast(it)
            refresh()
            return
        }
        val messages = mutableListOf<String>()
        toastMessage?.let { messages += it() }
        val result = runCatching { Ledger.runRecurringRules() }.getOrNull()
        if (result == null) {
            messages += "规则已保存，但自动记账执行失败，请稍后重试"
        } else {
            if (result.generated > 0) messages += "已自动记账 ${result.generated} 笔"
            if (!result.backupOk) messages += "流水已保存，但自动备份失败；不会重复生成"
            if (result.errors.isNotEmpty()) messages += result.errors.first()
            if (result.hasMore) messages += "仍有更早到期的月份，将于下次启动继续补记"
        }
        (activity as? MainActivity)?.refreshAll()
        refresh()
        if (messages.isNotEmpty()) toast(messages.joinToString("；"))
    }

    private fun confirmDelete(rule: RecurringRule) {
        AlertDialog.Builder(requireContext())
            .setTitle("删除每月规则")
            .setMessage("只删除规则本身，已生成的流水会保留。")
            .setNegativeButton("取消", null)
            .setPositiveButton("删除") { _, _ ->
                persist(Ledger.getRecurringRules().filterNot { it.id == rule.id }) { "规则已删除" }
            }
            .show()
    }

    private fun showEditor(existing: RecurringRule?) {
        val ctx = context ?: return
        val accounts = Ledger.accounts
        val books = Ledger.books
        if (accounts.isEmpty() || books.isEmpty()) {
            toast("请先创建账户和账本")
            return
        }
        val b = DialogRecurringRuleBinding.inflate(layoutInflater)
        val kindIds = arrayOf("expense", "income")
        var kind = existing?.kind?.takeIf { it == "expense" || it == "income" } ?: "expense"
        var categoryList = Ledger.sortedCategories(kind)

        b.ruleKindSpinner.adapter = ArrayAdapter(
            ctx, android.R.layout.simple_spinner_item, arrayOf("支出", "收入")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.ruleKindSpinner.setSelection(if (kind == "income") 1 else 0)

        fun refreshCategories(preferredId: String?) {
            categoryList = Ledger.sortedCategories(kind)
            b.ruleCategorySpinner.adapter = ArrayAdapter(
                ctx, android.R.layout.simple_spinner_item, categoryList.map { "${it.icon} ${it.name}" }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            b.ruleCategorySpinner.setSelection(
                categoryList.indexOfFirst { it.id == preferredId }.coerceAtLeast(0)
            )
        }
        refreshCategories(existing?.categoryId)
        b.ruleKindSpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val next = kindIds.getOrNull(position) ?: "expense"
                if (next == kind) return
                kind = next
                refreshCategories(null)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        b.ruleAccountSpinner.adapter = ArrayAdapter(
            ctx, android.R.layout.simple_spinner_item, accounts.map { it.name }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.ruleAccountSpinner.setSelection(
            accounts.indexOfFirst { it.id == existing?.accountId }.coerceAtLeast(0)
        )
        b.ruleLedgerSpinner.adapter = ArrayAdapter(
            ctx, android.R.layout.simple_spinner_item, books.map { it.name }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        val preferredBook = existing?.ledgerId?.takeIf { id -> books.any { it.id == id } }
            ?: Ledger.currentBookId.takeIf { id -> books.any { it.id == id } }
            ?: Ledger.defaultBook()?.id
        b.ruleLedgerSpinner.setSelection(books.indexOfFirst { it.id == preferredBook }.coerceAtLeast(0))

        b.ruleAmountInput.setText(existing?.let { plainYuan(it.amount) } ?: "")
        b.ruleNoteInput.setText(existing?.note ?: "")
        b.ruleDayInput.setText((existing?.day ?: 1).toString())
        if (existing?.let { RecurringRules.referenceIssue(it, Ledger.recurringRefs()) } != null) {
            b.ruleNoteInput.hint = "原分类/账户/账本已失效，请重新选择后再保存"
        }

        val dialog = AlertDialog.Builder(ctx)
            .setTitle(if (existing == null) "新增每月规则" else "编辑每月规则")
            .setView(b.root)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val cents = parseYuanToCents(b.ruleAmountInput.text?.toString().orEmpty())
                if (cents == null || cents <= 0L) {
                    toast("请输入正确的金额（大于 0，最多两位小数）")
                    return@setOnClickListener
                }
                val day = b.ruleDayInput.text?.toString()?.trim()?.toIntOrNull()
                if (day == null || day !in 1..31) {
                    toast("每月日期必须是 1-31")
                    return@setOnClickListener
                }
                val category = categoryList.getOrNull(b.ruleCategorySpinner.selectedItemPosition)
                val account = accounts.getOrNull(b.ruleAccountSpinner.selectedItemPosition)
                val book = books.getOrNull(b.ruleLedgerSpinner.selectedItemPosition)
                if (category == null || account == null || book == null) {
                    toast("请选择有效的分类、账户和账本")
                    return@setOnClickListener
                }
                val note = b.ruleNoteInput.text?.toString()?.trim().orEmpty()
                val today = todayStr()
                val updated = if (existing == null) {
                    RecurringRules.newRule(
                        uuid(), kind, cents, category.id, account.id, book.id, note, day, today
                    )
                } else {
                    RecurringRules.applyEdit(
                        existing, kind, cents, category.id, account.id, book.id, note, day, today
                    )
                }
                val next = Ledger.getRecurringRules().toMutableList()
                val index = next.indexOfFirst { it.id == updated.id }
                if (index >= 0) next[index] = updated else next += updated
                dialog.dismiss()
                persist(next) { if (existing == null) "规则已新增" else "规则已保存" }
            }
        }
        dialog.show()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_LONG).show()
    }

    override fun onDestroyView() {
        adapter = null
        super.onDestroyView()
        _binding = null
    }
}

private class RecurringRuleAdapter(
    private val onToggle: (RecurringRule, Boolean) -> Unit,
    private val onEdit: (RecurringRule) -> Unit,
    private val onDelete: (RecurringRule) -> Unit
) : RecyclerView.Adapter<RecurringRuleAdapter.VH>() {

    private var items: List<RecurringRule> = emptyList()

    fun submit(rules: List<RecurringRule>) {
        items = rules
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemRecurringRuleBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    inner class VH(private val b: ItemRecurringRuleBinding) : RecyclerView.ViewHolder(b.root) {
        fun bind(rule: RecurringRule) {
            val refs = Ledger.recurringRefs()
            val category = Ledger.categoryById(rule.categoryId)
            val account = Ledger.accountById(rule.accountId)
            val book = Ledger.bookById(rule.ledgerId)
            val today = todayStr()
            val issue = RecurringRules.validateFields(rule) ?: RecurringRules.referenceIssue(rule, refs)
            b.ruleTitle.text = rule.note.ifBlank { category?.name ?: "每月自动记账" }
            b.ruleAmount.text = "${fmtYuan(rule.amount)} · 每月 ${rule.day} 号" +
                if (rule.day > 28) "（没有该日的月份记在月末）" else ""
            b.ruleEnabled.setOnCheckedChangeListener(null)
            b.ruleEnabled.isChecked = rule.enabled
            b.ruleEnabled.setOnCheckedChangeListener { _, checked -> onToggle(rule, checked) }
            b.ruleMeta.text = "分类：${category?.let { "${it.icon} ${it.name}" } ?: "（已删除）"}" +
                " · 账户：${account?.name ?: "（已删除）"}" +
                " · 账本：${book?.name ?: "（已删除）"}"
            val nextDue = RecurringRules.nextDueDate(rule, today, refs)
            b.ruleSchedule.text = when {
                issue != null -> "下次到期：需修正后才能生成"
                !rule.enabled -> "已停用（不生成、不补记）"
                nextDue != null -> "下次到期：$nextDue"
                else -> "下次到期：无法计算"
            }
            b.ruleIssue.visibility = if (issue != null) View.VISIBLE else View.GONE
            b.ruleIssue.text = issue.orEmpty()
            b.ruleEdit.setOnClickListener { onEdit(rule) }
            b.ruleDelete.setOnClickListener { onDelete(rule) }
        }
    }
}
