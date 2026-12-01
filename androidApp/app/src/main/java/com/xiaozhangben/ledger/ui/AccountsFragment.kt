package com.xiaozhangben.ledger.ui

import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.ACCOUNT_TYPES
import com.xiaozhangben.ledger.data.Account
import com.xiaozhangben.ledger.data.Category
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.databinding.FragmentAccountsBinding
import com.xiaozhangben.ledger.databinding.ItemAccountBinding
import com.xiaozhangben.ledger.databinding.ItemCategoryBinding
import com.xiaozhangben.ledger.util.fmtYuan
import com.xiaozhangben.ledger.util.parseYuanToCents
import com.xiaozhangben.ledger.util.plainYuan

class AccountsFragment : Fragment() {

    private var _binding: FragmentAccountsBinding? = null
    private val binding get() = _binding!!
    private var tab = "accounts"

    private lateinit var accAdapter: AccountAdapter
    private lateinit var catAdapter: CategoryAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAccountsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        accAdapter = AccountAdapter(
            onEdit = { id -> showAccForm(id) },
            onDelete = { id -> confirmAccDelete(id) }
        )
        catAdapter = CategoryAdapter(
            onEdit = { id -> showCatForm(id) },
            onDelete = { id -> confirmCatDelete(id) }
        )
        binding.accList.layoutManager = LinearLayoutManager(requireContext())
        binding.accList.adapter = accAdapter
        binding.catList.layoutManager = LinearLayoutManager(requireContext())
        binding.catList.adapter = catAdapter
        setupAccountDrag()
        setupCategoryDrag()

        binding.btnTabAccounts.setOnClickListener { setTab("accounts") }
        binding.btnTabCategories.setOnClickListener { setTab("categories") }
        binding.btnAddAccount.setOnClickListener { showAccForm(null) }
        binding.btnAddCategory.setOnClickListener { showCatForm(null) }

        setTab("accounts")
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && isAdded) refresh()
    }

    fun refresh() {
        binding.totalAssets.text = fmtYuan(Ledger.totalAssets())
        val global = Ledger.currentBookId.isEmpty()
        binding.tvBalanceHint.visibility = if (global) View.GONE else View.VISIBLE
        if (!global) {
            val name = Ledger.bookById(Ledger.currentBookId)?.name ?: ""
            binding.tvBalanceHint.text = "当前为「$name」视图，账户余额为全局合计（含其他账本）"
        }
        accAdapter.submit(Ledger.accounts)
        catAdapter.submit(Ledger.categories)
    }

    private fun setupAccountDrag() {
        val dragDirs = ItemTouchHelper.UP or ItemTouchHelper.DOWN
        val callback = object : ItemTouchHelper.SimpleCallback(dragDirs, 0) {
            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                // ItemTouchHelper 只挂在账户列表上；切换到分类页时再禁止产生拖动标志。
                if (tab != "accounts" || viewHolder !is AccountAdapter.VH) return 0
                return makeMovementFlags(dragDirs, 0)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (tab != "accounts" ||
                    viewHolder !is AccountAdapter.VH || target !is AccountAdapter.VH
                ) return false
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                return accAdapter.moveItem(from, to)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                if (tab != "accounts") return
                try {
                    Ledger.reorderAccounts(accAdapter.idsInOrder())
                } catch (_: Exception) {
                    // 数据库事务失败时按 Ledger 的真实顺序重绘，撤销适配器中的临时调整。
                    refresh()
                    toast("排序保存失败，已恢复原顺序")
                    return
                }
                val mainActivity = activity as? MainActivity
                if (mainActivity != null) mainActivity.refreshAll() else refresh()
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(binding.accList)
    }

    private fun setupCategoryDrag() {
        val dragDirs = ItemTouchHelper.UP or ItemTouchHelper.DOWN
        val callback = object : ItemTouchHelper.SimpleCallback(dragDirs, 0) {
            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                if (tab != "categories" || viewHolder !is CategoryAdapter.VH) return 0
                return makeMovementFlags(dragDirs, 0)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (tab != "categories" ||
                    viewHolder !is CategoryAdapter.VH || target !is CategoryAdapter.VH
                ) return false
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                return catAdapter.moveItem(from, to)
            }

            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun clearView(recyclerView: RecyclerView, viewHolder: RecyclerView.ViewHolder) {
                super.clearView(recyclerView, viewHolder)
                if (tab != "categories") return
                try {
                    Ledger.reorderCategories(catAdapter.idsInOrder())
                } catch (_: Exception) {
                    refresh()
                    toast("排序保存失败，已恢复原顺序")
                    return
                }
                val mainActivity = activity as? MainActivity
                if (mainActivity != null) mainActivity.refreshAll() else refresh()
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(binding.catList)
    }

    private fun setTab(t: String) {
        tab = t
        val accTab = t == "accounts"
        // 选中页签：绿底 + 白字（bg_seg_active_green，底色统一为 primary）
        binding.btnTabAccounts.background = ContextCompat.getDrawable(
            requireContext(), if (accTab) R.drawable.bg_seg_active_green else R.drawable.bg_seg_inactive
        )
        binding.btnTabAccounts.setTextColor(
            ContextCompat.getColor(requireContext(), if (accTab) R.color.white else R.color.muted)
        )
        binding.btnTabAccounts.setTypeface(
            binding.btnTabAccounts.typeface,
            if (accTab) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )
        binding.btnTabCategories.background = ContextCompat.getDrawable(
            requireContext(), if (!accTab) R.drawable.bg_seg_active_green else R.drawable.bg_seg_inactive
        )
        binding.btnTabCategories.setTextColor(
            ContextCompat.getColor(requireContext(), if (!accTab) R.color.white else R.color.muted)
        )
        binding.btnTabCategories.setTypeface(
            binding.btnTabCategories.typeface,
            if (!accTab) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )
        binding.accountsPanel.visibility = if (accTab) View.VISIBLE else View.GONE
        binding.categoriesPanel.visibility = if (accTab) View.GONE else View.VISIBLE
        refresh()
    }

    /* ---------- 账户 ---------- */

    private fun showAccForm(accId: String?) {
        val acc = accId?.let { Ledger.accountById(it) }
        val pad = dp(18)
        val ll = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        val nameInput = EditText(requireContext()).apply {
            hint = "名称，例如：招商银行卡"
            setText(acc?.name ?: "")
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val typeNames = ACCOUNT_TYPES.map { "${it.e} ${it.n}" }
        val typeSpinner = Spinner(requireContext())
        typeSpinner.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, typeNames
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        typeSpinner.setSelection(
            ACCOUNT_TYPES.indexOfFirst { it.v == (acc?.type ?: "cash") }.coerceAtLeast(0)
        )
        val initInput = EditText(requireContext()).apply {
            hint = "初始余额（元），0 也可"
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
            setText(acc?.let { plainYuan(it.initBalance) } ?: "")
        }
        ll.addView(nameInput)
        ll.addView(typeSpinner, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ))
        ll.addView(initInput)

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle(if (acc != null) "编辑账户" else "添加账户")
            .setMessage("初始余额指该账户一开始就有的钱（如卡里原本存的）。")
            .setView(ll)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存", null)
            .show()
        // 替换默认点击事件，避免名称或金额校验失败时对话框仍自动关闭。
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val name = nameInput.text.toString().trim()
            if (name.isEmpty()) {
                toast("请输入账户名称")
                return@setOnClickListener
            }
            val rawInit = initInput.text.toString()
            val init = if (acc == null && rawInit.trim().isEmpty()) {
                0L
            } else {
                parseYuanToCents(rawInit) ?: run {
                    toast("金额格式不正确，请输入合法金额（最多两位小数）")
                    return@setOnClickListener
                }
            }
            val type = ACCOUNT_TYPES[typeSpinner.selectedItemPosition].v
            if (acc != null) {
                Ledger.updateAccount(acc, name, type, init)
            } else {
                Ledger.addAccount(name, type, init)
            }
            toast("已保存")
            refresh()
            dialog.dismiss()
        }
    }

    private fun confirmAccDelete(id: String) {
        val used = Ledger.transactions.any { it.fromAccountId == id || it.toAccountId == id }
        if (used) {
            toast("该账户已有流水，不能删除")
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle("删除这个账户？")
            .setMessage("账户没有流水，可以安全删除。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ ->
                Ledger.deleteAccount(id)
                toast("已删除")
                refresh()
            }
            .show()
    }

    /* ---------- 分类 ---------- */

    /**
     * 添加 / 编辑分类共用一个表单。
     * @param catId null = 新增；非 null = 编辑（系统分类和自定义分类都走这里）
     */
    private fun showCatForm(catId: String? = null) {
        val editing = catId?.let { Ledger.categoryById(it) }

        if (catId != null && editing == null) {
            toast("分类不存在，可能已被删除")
            refresh()
            return
        }

        val pad = dp(18)
        val ll = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, dp(8), pad, 0)
        }
        val nameInput = EditText(requireContext()).apply {
            hint = "名称，例如：宠物"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(editing?.name ?: "")
            setSelection(text.length)
        }
        val kindSpinner = Spinner(requireContext())
        kindSpinner.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item,
            listOf("支出", "收入")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        // 回显原有收支类型
        kindSpinner.setSelection(if (editing?.kind == "income") 1 else 0)

        val iconInput = EditText(requireContext()).apply {
            hint = "图标（emoji，选填）"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(editing?.icon ?: "")
            setSelection(text.length)
        }
        ll.addView(nameInput)
        ll.addView(kindSpinner)
        ll.addView(iconInput)

        // 编辑系统分类时给个说明，避免用户以为改坏了预设
        if (editing != null && editing.preset) {
            ll.addView(android.widget.TextView(requireContext()).apply {
                text = "这是系统预设分类，修改后只影响名称/图标/类型，历史账单不受影响。"
                textSize = 12f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.muted))
                setPadding(0, dp(8), 0, 0)
            })
        }

        AlertDialog.Builder(requireContext())
            .setTitle(if (editing == null) "添加分类" else "编辑分类")
            .setView(ll)
            .setNegativeButton("取消", null)   // 取消不保存任何修改
            .setPositiveButton("保存") { _, _ ->
                val name = nameInput.text.toString().trim()
                val kind = if (kindSpinner.selectedItemPosition == 0) "expense" else "income"
                val icon = iconInput.text.toString().trim()

                val err = if (editing == null) {
                    Ledger.addCategory(name, kind, icon)
                } else {
                    Ledger.updateCategory(editing.id, name, icon, kind)
                }

                if (err != null) {
                    // 失败要说清楚，不能静默
                    toast(err)
                } else {
                    toast(if (editing == null) "分类已添加" else "分类已保存")
                    (activity as? MainActivity)?.refreshAll()   // 所有页面立即更新
                }
            }
            .show()
    }

    /**
     * 删除分类（系统分类与自定义分类统一处理）。
     * 规则：
     * - 同类至少保留一个（否则记账页无分类可选）
     * - 有流水时默认不允许直接删；提供"转移到另一个分类"后再删，流水一条不丢
     * - 删除本身在事务里执行，失败整体回滚
     */
    private fun confirmCatDelete(id: String) {
        val cat = Ledger.categoryById(id) ?: run {
            toast("分类不存在，可能已被删除")
            refresh()
            return
        }

        // 1) 先跑数据层校验
        val blockErr = Ledger.checkDeleteCategory(id)
        if (blockErr != null) {
            AlertDialog.Builder(requireContext())
                .setTitle("不能删除")
                .setMessage(blockErr)
                .setPositiveButton("知道了", null)
                .show()
            return
        }

        val used = Ledger.categoryUsage(id)
        if (used == 0) {
            // 2a) 没有流水：普通二次确认
            AlertDialog.Builder(requireContext())
                .setTitle("删除分类「${cat.name}」？")
                .setMessage("该分类下没有账单，删除后不可恢复。" +
                    if (cat.preset) "\n\n这是系统预设分类，删除后不会自动恢复（可通过重新安装或导入备份找回）。" else "")
                .setNegativeButton("取消", null)
                .setPositiveButton("确认删除") { _, _ ->
                    val err = Ledger.deleteCategory(id)
                    if (err != null) toast(err) else {
                        toast("已删除")
                        (activity as? MainActivity)?.refreshAll()
                    }
                }
                .show()
            return
        }

        // 2b) 有流水：必须选一个转移目标，流水保住了才允许删分类
        val targets = Ledger.reassignTargets(id)
        if (targets.isEmpty()) {
            AlertDialog.Builder(requireContext())
                .setTitle("不能删除")
                .setMessage("「${cat.name}」下有 $used 笔账单，且没有其他同类型分类可以转移。\n\n请先添加一个同类型分类再删除。")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        val labels = targets.map { "${it.icon} ${it.name}" }.toTypedArray()
        var picked = 0
        AlertDialog.Builder(requireContext())
            .setTitle("「${cat.name}」下有 $used 笔账单")
            .setSingleChoiceItems(labels, 0) { _, which -> picked = which }
            .setMessage("删除分类前，请选择这些账单要转移到哪个分类。账单的金额、日期、备注、账户都不会改变。")
            .setNegativeButton("取消", null)
            .setPositiveButton("转移并删除") { _, _ ->
                val target = targets.getOrNull(picked) ?: return@setPositiveButton
                val err = Ledger.deleteCategory(id, target.id)
                if (err != null) {
                    toast(err)
                } else {
                    toast("已删除「${cat.name}」，$used 笔账单已转移到「${target.name}」")
                    (activity as? MainActivity)?.refreshAll()
                }
            }
            .show()
    }

    private fun toast(msg: String) {
        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}

/* ---------- 账户列表 ---------- */

class AccountAdapter(
    private val onEdit: (String) -> Unit,
    private val onDelete: (String) -> Unit
) : RecyclerView.Adapter<AccountAdapter.VH>() {

    private var list: List<Account> = emptyList()

    fun submit(items: List<Account>) {
        list = items
        notifyDataSetChanged()
    }

    fun moveItem(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in list.indices || toPosition !in list.indices ||
            fromPosition == toPosition
        ) return false
        val reordered = list.toMutableList()
        val moved = reordered.removeAt(fromPosition)
        reordered.add(toPosition, moved)
        list = reordered
        notifyItemMoved(fromPosition, toPosition)
        return true
    }

    fun idsInOrder(): List<String> = list.map { it.id }

    override fun getItemCount() = list.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemAccountBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val acc = list[position]
        val type = ACCOUNT_TYPES.find { it.v == acc.type }
        holder.binding.accIcon.text = type?.e ?: "👛"
        holder.binding.accName.text = acc.name
        holder.binding.accMeta.text = "${type?.n ?: "其他"} · 初始 ${fmtYuan(acc.initBalance)}"
        holder.binding.accBalance.text = fmtYuan(Ledger.balanceOf(acc.id))
        holder.binding.btnAccEdit.setOnClickListener { onEdit(acc.id) }
        holder.binding.btnAccDel.setOnClickListener { onDelete(acc.id) }

        // 第一行标「默认账户」；排序由长按整行拖动完成。
        holder.binding.accDefaultBadge.visibility =
            if (position == 0) View.VISIBLE else View.GONE
    }

    class VH(val binding: ItemAccountBinding) : RecyclerView.ViewHolder(binding.root)
}

/* ---------- 分类列表 ---------- */

class CategoryAdapter(
    private val onEdit: (String) -> Unit,
    private val onDelete: (String) -> Unit
) : RecyclerView.Adapter<CategoryAdapter.VH>() {

    private var list: List<Category> = emptyList()

    fun submit(items: List<Category>) {
        list = items
        notifyDataSetChanged()
    }

    fun moveItem(fromPosition: Int, toPosition: Int): Boolean {
        if (fromPosition !in list.indices || toPosition !in list.indices ||
            fromPosition == toPosition
        ) return false
        val reordered = list.toMutableList()
        val moved = reordered.removeAt(fromPosition)
        reordered.add(toPosition, moved)
        list = reordered
        notifyItemMoved(fromPosition, toPosition)
        return true
    }

    fun idsInOrder(): List<String> = list.map { it.id }

    override fun getItemCount() = list.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemCategoryBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val cat = list[position]
        holder.binding.catIcon.text = cat.icon
        holder.binding.catName.text = cat.name
        // 系统分类与自定义分类都显示同一套信息，只是多一个"系统"标记
        holder.binding.catBadge.text =
            (if (cat.preset) "系统 · " else "") + (if (cat.kind == "expense") "支出" else "收入")

        // 编辑：系统分类和自定义分类都可用
        holder.binding.btnCatEdit.setOnClickListener { onEdit(cat.id) }
        // 删除：同样对系统分类开放（数据层会做"至少保留一个"和"流水转移"的保护）
        holder.binding.btnCatDel.setOnClickListener { onDelete(cat.id) }
    }

    class VH(val binding: ItemCategoryBinding) : RecyclerView.ViewHolder(binding.root)
}
