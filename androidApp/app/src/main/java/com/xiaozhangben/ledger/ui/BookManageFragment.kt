package com.xiaozhangben.ledger.ui

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.LedgerBook
import com.xiaozhangben.ledger.databinding.FragmentBookManageBinding
import com.xiaozhangben.ledger.databinding.ItemBookBinding

/** 账本管理子页面：列表、添加、重命名、设默认和受保护的删除。 */
class BookManageFragment : Fragment() {

    private var _binding: FragmentBookManageBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBookManageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnAddBook.setOnClickListener { showBookEditor(null) }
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

    /** 页面重新显示或账本数据变化后调用；视图已销毁时安全忽略。 */
    public fun refresh() {
        val b = _binding ?: return
        val ctx = context ?: return
        val books = Ledger.books
        b.bookList.removeAllViews()
        b.bookEmpty.visibility = if (books.isEmpty()) View.VISIBLE else View.GONE

        books.forEach { book ->
            val row = ItemBookBinding.inflate(
                LayoutInflater.from(ctx),
                b.bookList,
                false
            )
            row.bookName.text = book.name
            row.bookMeta.text = "${Ledger.bookUsage(book.id)} 笔账单"
            row.bookDefaultBadge.visibility = if (book.isDefault) View.VISIBLE else View.GONE

            row.btnBookRename.setOnClickListener { showBookEditor(book) }
            row.btnBookSetDefault.isEnabled = !book.isDefault
            row.btnBookSetDefault.alpha = if (book.isDefault) 0.45f else 1f
            row.btnBookSetDefault.setOnClickListener { setDefault(book.id) }
            row.btnBookDelete.setOnClickListener { requestDelete(book) }
            b.bookList.addView(row.root)
        }
    }

    private fun showBookEditor(book: LedgerBook?) {
        val ctx = context ?: return
        val input = EditText(ctx).apply {
            hint = "账本名称，例如：旅游账本"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            setText(book?.name.orEmpty())
            setSelection(text.length)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            addView(input)
        }

        AlertDialog.Builder(ctx)
            .setTitle(if (book == null) "新建账本" else "重命名账本")
            .setView(content)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                // 空名、重名等错误全部由 Ledger 统一校验并返回。
                val error = if (book == null) {
                    Ledger.addBook(input.text.toString())
                } else {
                    Ledger.renameBook(book.id, input.text.toString())
                }
                if (error != null) {
                    toast(error)
                } else {
                    toast(if (book == null) "账本已创建" else "账本已重命名")
                }
                refreshAfterOperation()
            }
            .show()
        input.requestFocus()
    }

    private fun setDefault(id: String) {
        if (Ledger.setDefaultBook(id)) {
            toast("已设为默认账本")
        } else {
            toast("设置默认账本失败，请重试")
        }
        refreshAfterOperation()
    }

    private fun requestDelete(book: LedgerBook) {
        val ctx = context ?: return
        val current = Ledger.bookById(book.id)
        if (current == null) {
            toast("账本不存在")
            refreshAfterOperation()
            return
        }

        // 不可删除时调用 Ledger 获取权威错误；可删除时绝不提前调用删除。
        val mustReject = Ledger.bookUsage(current.id) > 0 ||
            current.isDefault || Ledger.books.size <= 1
        if (mustReject) {
            toast(Ledger.deleteBook(current.id) ?: "该账本不能删除")
            refreshAfterOperation()
            return
        }

        AlertDialog.Builder(ctx)
            .setTitle("删除账本")
            .setMessage("确定删除「${current.name}」？此操作不可撤销。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ ->
                // 再次由 Ledger 校验，防止确认期间数据状态发生变化。
                val error = Ledger.deleteBook(current.id)
                if (error != null) {
                    toast(error)
                } else {
                    toast("已删除「${current.name}」")
                }
                refreshAfterOperation()
            }
            .show()
    }

    private fun refreshAfterOperation() {
        refresh()
        (parentFragment as? SettingsFragment)?.refresh()
        (activity as? MainActivity)?.refreshAll()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
