package com.xiaozhangben.ledger.ui

import android.app.DatePickerDialog
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.databinding.FragmentBudgetBinding
import com.xiaozhangben.ledger.util.parseYuanToCents
import com.xiaozhangben.ledger.util.plainYuan
import java.util.Calendar

/** 账户管理式预算设置子页面，全局与各账本预算按月份独立保存。 */
class BudgetFragment : Fragment() {

    private var _binding: FragmentBudgetBinding? = null
    private val binding get() = _binding!!

    private var selectedYear = Calendar.getInstance().get(Calendar.YEAR)
    private var selectedMonth = Calendar.getInstance().get(Calendar.MONTH) + 1

    private data class BudgetInput(val bookId: String, val input: EditText)
    private var bookInputs: List<BudgetInput> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        selectedYear = savedInstanceState?.getInt(STATE_YEAR, selectedYear) ?: selectedYear
        selectedMonth = savedInstanceState?.getInt(STATE_MONTH, selectedMonth) ?: selectedMonth
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBudgetBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.btnPrevBudgetMonth.setOnClickListener { shiftMonth(-1) }
        binding.btnNextBudgetMonth.setOnClickListener { shiftMonth(1) }
        binding.tvBudgetMonth.setOnClickListener { showMonthPicker() }
        binding.btnSaveBudgets.setOnClickListener { saveBudgets() }
        binding.btnClearMonthBudgets.setOnClickListener { confirmClearMonth() }
        refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt(STATE_YEAR, selectedYear)
        outState.putInt(STATE_MONTH, selectedMonth)
        super.onSaveInstanceState(outState)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && isAdded) refresh()
    }

    /** 数据或其他页面变化后，由 MainActivity 安全调用。 */
    fun refresh() {
        val b = _binding ?: return
        b.tvBudgetMonth.text = "$selectedYear 年 $selectedMonth 月"
        b.etGlobalBudget.setText(
            Ledger.budgetOf("", selectedYear, selectedMonth)?.let(::plainYuan).orEmpty()
        )
        renderBookInputs()
    }

    private fun renderBookInputs() {
        val container = binding.bookBudgetList
        container.removeAllViews()
        val inputs = mutableListOf<BudgetInput>()

        if (Ledger.books.isEmpty()) {
            container.addView(TextView(requireContext()).apply {
                text = "暂无账本"
                textSize = 14f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.muted))
                setPadding(0, dp(12), 0, dp(4))
            })
            bookInputs = emptyList()
            return
        }

        Ledger.books.forEachIndexed { index, book ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            val name = TextView(requireContext()).apply {
                text = book.name
                textSize = 15f
                maxLines = 2
                setTextColor(ContextCompat.getColor(requireContext(), R.color.ink))
            }
            val input = EditText(requireContext()).apply {
                hint = "未设置"
                textSize = 15f
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                setSingleLine(true)
                inputType = InputType.TYPE_CLASS_NUMBER or
                    InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                background = ContextCompat.getDrawable(requireContext(), R.drawable.bg_input_field)
                setPadding(dp(12), 0, dp(12), 0)
                setTextColor(ContextCompat.getColor(requireContext(), R.color.ink))
                setHintTextColor(ContextCompat.getColor(requireContext(), R.color.muted))
                setText(Ledger.budgetOf(book.id, selectedYear, selectedMonth)?.let(::plainYuan).orEmpty())
                contentDescription = "${book.name}月预算"
            }
            row.addView(
                name,
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = dp(12)
                }
            )
            row.addView(input, LinearLayout.LayoutParams(dp(148), dp(48)))
            container.addView(row)
            inputs += BudgetInput(book.id, input)

            if (index < Ledger.books.lastIndex) {
                container.addView(View(requireContext()).apply {
                    setBackgroundColor(ContextCompat.getColor(requireContext(), R.color.line))
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)))
            }
        }
        bookInputs = inputs
    }

    private fun shiftMonth(delta: Int) {
        var month = selectedMonth + delta
        if (month == 0) {
            selectedYear--
            month = 12
        } else if (month == 13) {
            selectedYear++
            month = 1
        }
        selectedMonth = month
        refresh()
    }

    private fun showMonthPicker() {
        DatePickerDialog(
            requireContext(),
            { _, year, month, _ ->
                selectedYear = year
                selectedMonth = month + 1
                refresh()
            },
            selectedYear,
            selectedMonth - 1,
            1
        ).apply {
            setTitle("选择预算月份")
        }.show()
    }

    private fun saveBudgets() {
        val allInputs = listOf(BudgetInput("", binding.etGlobalBudget)) + bookInputs
        val validated = mutableListOf<Pair<String, Long?>>()
        var firstError: String? = null
        var firstInvalidInput: EditText? = null

        // 先逐框校验，任何错误都只提示并返回，绝不提前写入某一项预算。
        for ((bookId, input) in allInputs) {
            val raw = input.text.toString().trim()
            if (raw.isEmpty()) {
                validated += bookId to null
                continue
            }
            val cents = parseYuanToCents(raw)
            val error = when {
                cents == null -> "金额格式不正确"
                cents <= 0L -> "预算必须大于0"
                else -> null
            }
            if (error != null) {
                if (firstError == null) {
                    firstError = error
                    firstInvalidInput = input
                }
            } else {
                validated += bookId to cents
            }
        }

        val error = firstError
        if (error != null) {
            toast(error)
            firstInvalidInput?.requestFocus()
            return
        }

        // 此时全部输入合法，由一个事务统一保存全局与各账本；失败不会留下部分结果。
        try {
            Ledger.setBudgets(selectedYear, selectedMonth, validated.toMap())
        } catch (_: Exception) {
            toast("保存失败，预算未改动")
            return
        }
        (activity as? MainActivity)?.refreshAll()
        refresh()
        toast("已保存 ${selectedYear} 年 ${selectedMonth} 月预算")
    }

    private fun confirmClearMonth() {
        AlertDialog.Builder(requireContext())
            .setTitle("清除本月全部预算？")
            .setMessage("将清除 ${selectedYear} 年 ${selectedMonth} 月的全局预算和所有账本预算，此操作不会影响账单。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认清除") { _, _ ->
                try {
                    Ledger.clearMonthBudgets(selectedYear, selectedMonth)
                } catch (_: Exception) {
                    toast("清除失败，预算未改动")
                    return@setPositiveButton
                }
                (activity as? MainActivity)?.refreshAll()
                refresh()
                toast("已清除本月全部预算")
            }
            .show()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        bookInputs = emptyList()
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val STATE_YEAR = "budgetYear"
        private const val STATE_MONTH = "budgetMonth"
    }
}
