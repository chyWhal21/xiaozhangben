package com.xiaozhangben.ledger.ui

import android.app.DatePickerDialog
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.Category
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.Template
import com.xiaozhangben.ledger.data.resolveTemplateCategory
import com.xiaozhangben.ledger.data.templateCategoryInvalid
import com.xiaozhangben.ledger.databinding.DialogEditTemplateBinding
import com.xiaozhangben.ledger.databinding.DialogManageTemplatesBinding
import com.xiaozhangben.ledger.databinding.FragmentAddBinding
import com.xiaozhangben.ledger.databinding.ItemCatGridBinding
import com.xiaozhangben.ledger.databinding.ItemManageTemplateBinding
import com.xiaozhangben.ledger.databinding.ItemTemplateChipBinding
import com.xiaozhangben.ledger.util.daysAgoStr
import com.xiaozhangben.ledger.util.fmtYuan
import com.xiaozhangben.ledger.util.parseYuanToCents
import com.xiaozhangben.ledger.util.plainYuan
import com.xiaozhangben.ledger.util.todayStr
import java.util.Calendar

class AddFragment : Fragment() {

    private var _binding: FragmentAddBinding? = null
    private val binding get() = _binding!!

    private var formKind = "expense"
    private var editTxId: String? = null
    private var selectedCategoryId = ""
    private var fromAccId = ""
    private var toAccId = ""
    private var selectedBookId = ""
    private var formDate = todayStr()
    private var fromAccIds: List<String> = emptyList()
    private var toAccIds: List<String> = emptyList()
    private var userPickedFromAcc = false
    private var userPickedToAcc = false
    private var userPickedBook = false

    private lateinit var catAdapter: CatGridAdapter

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentAddBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        catAdapter = CatGridAdapter { id ->
            selectedCategoryId = id
            catAdapter.setSelected(id)
        }
        binding.catGrid.layoutManager = GridLayoutManager(requireContext(), 4)
        binding.catGrid.adapter = catAdapter
        // 分类区高度按屏幕可用高度动态计算，并在键盘弹出/收起时重新计算
        applyCategoryHeight()
        observeKeyboard()

        binding.btnKindExpense.setOnClickListener { setKind("expense") }
        binding.btnKindIncome.setOnClickListener { setKind("income") }
        binding.btnKindTransfer.setOnClickListener { setKind("transfer") }

        binding.dateInput.setOnClickListener { showDatePicker() }
        binding.btnToday.setOnClickListener {
            formDate = todayStr()
            binding.dateInput.setText(formDate)
        }
        binding.btnYesterday.setOnClickListener {
            formDate = daysAgoStr(1)
            binding.dateInput.setText(formDate)
        }
        binding.fromAccBox.setOnClickListener { showAccountPicker(isFrom = true) }
        binding.toAccBox.setOnClickListener { showAccountPicker(isFrom = false) }
        binding.btnSave.setOnClickListener { save() }
        binding.btnManageTpls.setOnClickListener { showManageTemplates() }

        // 注意：这里刻意「不」在金额框获得焦点时自动滚动页面。
        // 输入金额时用户关注的就是金额框本身，页面自行上滑反而让人失去位置感，
        // 所以焦点进出金额框不做任何视图位置变动。
        // 分类仍需可达：靠 catGrid 自身可滚动 + 键盘弹出时压缩分类区高度（applyCategoryHeight）解决。

        // 只保留编辑态初始化；全局视图也允许新增，目标账本由页面内的账本选择决定。
        ensureSelections()
        render()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        // 新建草稿与编辑态都只在用户重新点击「＋」时由 startNew() 决定是否复位。
        // 切走页面不得清空半填的新建内容，也不得在这里隐式修改编辑态。
        if (!hidden && isAdded) refresh()
    }

    /**
     * 监听键盘弹出/收起，据此重算分类区高度。
     *
     * 这里只更新"高度"这一个量，不重建视图、不重置任何表单状态，
     * 所以金额、已选分类、备注都不会因为键盘出现而丢。
     * Manifest 里是 adjustResize，本监听只是让分类区在可视高度变化时再收一点，
     * 保证键盘不会把分类区压到没法滚。
     */
    private fun observeKeyboard() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, insets ->
            val imeVisible = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (imeVisible != lastImeVisible) {
                lastImeVisible = imeVisible
                binding.root.post { if (isAdded) applyCategoryHeight() }
            }
            insets
        }
    }

    private var lastImeVisible = false

    /**
     * 分类区高度自适应。
     *
     * 背景：分类网格原来是 wrap_content + 禁止嵌套滚动，高度随分类数量一直长，
     * 外面那个 ScrollView 装不下时只会"被裁掉"，用户既看不到第 9 个以后，
     * 也没法滚动到它们。键盘一弹出，可视高度更小，就只剩前 8 个。
     *
     * 现在：给网格一个"行数 * 行高"的高度（3~5 行，按屏幕高度定），
     * 网格自己可以上下滚动。分类少时高度自动收紧到刚好够用，不留大片空白。
     */
    private fun applyCategoryHeight() {
        if (!isAdded) return
        val metrics = resources.displayMetrics
        val screenH = metrics.heightPixels

        // 每一行的高度：item_cat_grid 实测 = 图标 52 + 间距 4 + 文字约 17 + 上下内边距 16 + 外边距 4 ≈ 93dp
        // 取整到 92dp，保证整行完整显示、不会半行被切掉
        val rowDp = 92
        val rowPx = (rowDp * metrics.density).toInt()

        // 按屏幕高度决定最多显示几行：小屏 3 行、常规 4 行、大屏 5 行；
        // 键盘弹出时再压缩一行，保证"页面其它部分 + 分类区"还能放进可视区域
        val screenDp = screenH / metrics.density
        var maxRows = when {
            screenDp < 600 -> 3
            screenDp < 760 -> 4
            else -> 5
        }
        if (lastImeVisible) maxRows = (maxRows - 1).coerceAtLeast(2)

        // 按实际分类数量算需要几行（每行 4 个），最少 1 行。
        // 分类少的时候高度自动收紧，不会留一大块空白；分类多的时候最多到 maxRows，
        // 超出的部分靠网格自身滚动访问（第 9 个及之后的分类都在里面）。
        val count = catAdapter.itemCount
        val needRows = (count + 3) / 4
        val rows = needRows.coerceAtLeast(1).coerceAtMost(maxRows)
        val h = rows * rowPx

        val lp = binding.catGrid.layoutParams
        if (lp.height != h) {
            lp.height = h
            binding.catGrid.layoutParams = lp
        }
    }

    fun refresh() {
        // 视图已销毁或尚未完成初始化时不刷新，避免 hide/show 回调碰到空 binding。
        if (_binding == null || !::catAdapter.isInitialized) return
        // hide/show 复用时 onViewCreated 不会再次执行；全局视图也同样允许新增。
        ensureSelections()
        render()
    }

    private fun ensureSelections() {
        val accs = Ledger.accounts
        val defId = accs.firstOrNull()?.id ?: ""
        val ids = accs.map { it.id }

        if (editTxId == null) {
            // 新建态：未手选时跟随当前默认账户（排序第一）；手选后保留用户选择。
            if (!userPickedFromAcc || fromAccId !in ids) fromAccId = defId
            if (!userPickedToAcc || toAccId !in ids) toAccId = defId
        } else {
            // 编辑态：沿用流水原账户，只有账户被删除时才回退到默认账户。
            if (fromAccId !in ids) fromAccId = defId
            if (toAccId !in ids) toAccId = defId
        }
        val cats = Ledger.sortedCategories(formKind)
        if (selectedCategoryId !in cats.map { it.id }) {
            selectedCategoryId = cats.firstOrNull()?.id ?: ""
        }
        selectedBookId = resolveBookId()
    }

    /** 底部「＋」点击时调用：若当前处于编辑态则复位为新建态。 */
    fun startNew() {
        if (editTxId != null) {
            editTxId = null
            resetForm()
            refresh()
        }
        // 本来就是新建态时保留用户正在填写的内容，不清空。
    }

    /** 编辑已有流水时为 true；共享顶栏用它决定显示“编辑记录”还是“记一笔”。 */
    fun isEditing(): Boolean = editTxId != null

    /**
     * 新建默认跟随当前账本；全局视图没有具体账本时用默认账本。
     * 用户手动选过则保留；编辑默认原流水账本，允许改选。
     * 任何情况下遇到已不存在的账本都回退到默认账本。
     */
    private fun resolveBookId(): String {
        val editId = editTxId
        if (editId == null) {
            val picked = selectedBookId.takeIf { userPickedBook && Ledger.bookById(it) != null }
            val current = Ledger.currentBookId.takeIf { Ledger.bookById(it) != null }
            selectedBookId = picked ?: current ?: Ledger.defaultBook()?.id.orEmpty()
            return selectedBookId
        }
        val originalBookId = Ledger.transactions.find { it.id == editId }?.ledgerId.orEmpty()
        val candidate = selectedBookId.ifEmpty { originalBookId }
        selectedBookId = candidate.takeIf { Ledger.bookById(it) != null }
            ?: Ledger.defaultBook()?.id.orEmpty()
        return selectedBookId
    }

    fun startEdit(txId: String) {
        val t = Ledger.transactions.find { it.id == txId } ?: return
        editTxId = txId
        userPickedFromAcc = false
        userPickedToAcc = false
        formKind = t.kind
        selectedCategoryId = t.categoryId
        fromAccId = t.fromAccountId
        toAccId = t.toAccountId
        // 必须在 render/页面显示前设置，编辑账本不能受全局视图 currentBookId 影响。
        selectedBookId = t.ledgerId
        userPickedBook = false
        formDate = t.date
        binding.amountInput.setText(plainYuan(t.amount))
        binding.dateInput.setText(formDate)
        binding.noteInput.setText(t.note)
        ensureSelections()
        render()
    }

    private fun setKind(kind: String) {
        if (formKind == kind) return
        formKind = kind
        ensureSelections()
        render()
    }

    private fun render() {
        // 类型分段按钮
        setSegStyle(binding.btnKindExpense, formKind == "expense")
        setSegStyle(binding.btnKindIncome, formKind == "income")
        setSegStyle(binding.btnKindTransfer, formKind == "transfer")

        // 分类
        if (formKind == "transfer") {
            binding.labelCategory.visibility = View.GONE
            binding.catGrid.visibility = View.GONE
        } else {
            binding.labelCategory.visibility = View.VISIBLE
            binding.catGrid.visibility = View.VISIBLE
            catAdapter.submit(Ledger.sortedCategories(formKind), selectedCategoryId)
            applyCategoryHeight()
        }

        // 账户
        val accs = Ledger.accounts
        fromAccIds = accs.map { it.id }
        toAccIds = accs.map { it.id }
        ensureSelections()

        fun accLabel(id: String): String {
            if (id.isEmpty()) return "请选择账户"
            val a = Ledger.accountById(id)
            return "${a?.name ?: "?"}（余额 ${fmtYuan(Ledger.balanceOf(id))}）"
        }

        if (formKind == "transfer") {
            binding.tvFromLabel.text = "转出账户"
            binding.tvToLabel.visibility = View.VISIBLE
            binding.toAccBox.visibility = View.VISIBLE
            if (fromAccIds.size < 2) {
                binding.fromAccText.text = "请选择账户"
                binding.toAccText.text = "请选择账户"
                binding.accHint.visibility = View.VISIBLE
                binding.accHint.text = "至少需要 2 个账户才能转账，请先到「账户」页添加"
            } else {
                binding.accHint.visibility = View.GONE
                binding.fromAccText.text = accLabel(fromAccId)
                binding.toAccText.text = accLabel(toAccId)
            }
        } else {
            binding.tvFromLabel.text = "账户"
            binding.tvToLabel.visibility = View.GONE
            binding.toAccBox.visibility = View.GONE
            binding.fromAccText.text = accLabel(fromAccId)
            binding.accHint.visibility = View.VISIBLE
            binding.accHint.text = if (fromAccId.isNotEmpty()) {
                "当前余额：${fmtYuan(Ledger.balanceOf(fromAccId))}"
            } else {
                "还没有账户，请先到「账户」页添加"
            }
        }

        // 账本伪下拉：默认当前账本，点击后从底部弹出账本列表。
        binding.bookValue.text = Ledger.bookById(selectedBookId)?.name
            ?: if (selectedBookId.isEmpty()) "暂无可用账本" else "未知账本"
        binding.bookRow.setOnClickListener { showBookPicker() }

        // 转账不适用快捷填入，整块隐藏
        val isTransfer = formKind == "transfer"
        binding.tplHeader.visibility = if (isTransfer) View.GONE else View.VISIBLE
        binding.tplScroll.visibility = if (isTransfer) View.GONE else View.VISIBLE

        renderTemplates()
        binding.btnSave.text = if (editTxId != null) "保存修改" else "记一笔"
    }

    private fun setSegStyle(btn: Button, active: Boolean) {
        // 选中态用绿底 + 白字（底色统一为 primary，与首页大卡片同色）；
        // 原来白底 + primary_dark 深绿字在部分机型上对比不足，看起来发灰。
        btn.background = ContextCompat.getDrawable(
            requireContext(),
            if (active) R.drawable.bg_seg_active_green else R.drawable.bg_seg_inactive
        )
        btn.setTextColor(
            ContextCompat.getColor(requireContext(), if (active) R.color.white else R.color.muted)
        )
        btn.setTypeface(btn.typeface, if (active) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
    }

    private fun renderTemplates() {
        binding.tplChips.removeAllViews()
        val tpls = Ledger.getTemplates(formKind)
        tpls.forEach { t ->
            val chip = ItemTemplateChipBinding.inflate(layoutInflater, binding.tplChips, false)
            val displayCategory = resolveTemplateCategory(t, formKind, Ledger.categories)
            chip.tplIcon.text = displayCategory?.icon?.takeIf { it.isNotBlank() } ?: "🏷️"
            chip.tplName.text = t.n
            chip.tplAmount.text = if (t.a > 0) fmtYuan(t.a) else "金额自填"
            chip.root.setOnClickListener {
                binding.amountInput.setText(if (t.a > 0) plainYuan(t.a) else "")
                binding.noteInput.setText(t.n)
                // 点击时实时解析：显式分类有效用显式分类；否则沿用名称映射；
                // 都无效时保留当前分类，不强行覆盖。
                val cat = resolveTemplateCategory(t, formKind, Ledger.categories)
                if (cat != null) {
                    selectedCategoryId = cat.id
                    catAdapter.setSelected(cat.id)
                }
            }
            binding.tplChips.addView(chip.root)
        }
    }

    /* 管理快捷填入：可增删、选分类、上移/下移，点“保存”才落库 */
    private fun showManageTemplates() {
        val current = Ledger.getTemplates(formKind).toMutableList()
        val kindName = if (formKind == "expense") "支出" else "收入"

        val box = DialogManageTemplatesBinding.inflate(layoutInflater)
        val listBox = box.tplManageList
        val nameInput = box.tplNameInput
        val amountInput = box.tplAmountInput

        val kindCats = Ledger.sortedCategories(formKind)
        val options = listOf("不指定分类（按名称映射/保留当前）") + kindCats.map { "${it.icon} ${it.name}" }
        box.tplCategorySpinner.adapter = android.widget.ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, options
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        var addingCategoryId = ""
        box.tplCategorySpinner.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                addingCategoryId = if (position <= 0) "" else kindCats.getOrNull(position - 1)?.id.orEmpty()
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        fun refreshList() {
            listBox.removeAllViews()
            if (current.isEmpty()) {
                listBox.addView(TextView(requireContext()).apply {
                    text = "暂无快捷项，可在下方添加"
                    setTextColor(ContextCompat.getColor(requireContext(), R.color.muted))
                    textSize = 13f
                    setPadding(dp(4), dp(10), dp(4), dp(10))
                })
                return
            }
            current.forEachIndexed { i, t ->
                val row = ItemManageTemplateBinding.inflate(layoutInflater, listBox, false)
                val categoriesNow = Ledger.categories
                val invalid = templateCategoryInvalid(t, formKind, categoriesNow)
                val category = resolveTemplateCategory(t, formKind, categoriesNow)
                row.tplRowIcon.text = if (invalid) "🏷️" else category?.icon?.takeIf { it.isNotBlank() } ?: "🏷️"
                row.tplRowName.text = t.n
                row.tplRowAmount.text = if (t.a > 0) fmtYuan(t.a) else "金额自填"
                row.tplRowCategory.text = when {
                    invalid -> "分类已失效，请重新选择"
                    category != null && t.c.isNotBlank() -> "分类：${category.icon} ${category.name}"
                    category != null -> "分类：${category.icon} ${category.name}（预设映射）"
                    else -> "分类：未指定（点击时保留当前分类）"
                }
                row.tplRowCategory.setTextColor(
                    ContextCompat.getColor(requireContext(), if (invalid) R.color.expense else R.color.muted)
                )
                row.tplRowUp.isEnabled = i > 0
                row.tplRowUp.alpha = if (i > 0) 1f else 0.35f
                row.tplRowDown.isEnabled = i < current.lastIndex
                row.tplRowDown.alpha = if (i < current.lastIndex) 1f else 0.35f
                row.tplRowUp.setOnClickListener {
                    if (i > 0) {
                        val moved = current.removeAt(i)
                        current.add(i - 1, moved)
                        refreshList()
                    }
                }
                row.tplRowDown.setOnClickListener {
                    if (i < current.lastIndex) {
                        val moved = current.removeAt(i)
                        current.add(i + 1, moved)
                        refreshList()
                    }
                }
                row.tplRowEdit.setOnClickListener { showEditTemplateDialog(t) { edited -> current[i] = edited; refreshList() } }
                row.tplRowDelete.setOnClickListener {
                    current.removeAt(i)
                    refreshList()
                }
                listBox.addView(row.root)
            }
        }
        refreshList()

        box.tplAddBtn.setOnClickListener {
            val name = nameInput.text.toString().trim()
            if (name.isEmpty()) {
                toast("请输入名称")
                return@setOnClickListener
            }
            val rawAmount = amountInput.text.toString()
            val cents = if (rawAmount.isBlank()) {
                0L
            } else {
                parseYuanToCents(rawAmount) ?: run {
                    toast("金额格式不正确，最多两位小数")
                    return@setOnClickListener
                }
            }
            current.add(Template(name, cents, addingCategoryId))
            nameInput.setText("")
            amountInput.setText("")
            refreshList()
        }

        AlertDialog.Builder(requireContext())
            .setTitle("管理快捷填入（$kindName）")
            .setView(box.root)
            .setNegativeButton("取消", null)
            .setPositiveButton("保存") { _, _ ->
                Ledger.saveTemplates(formKind, current)
                renderTemplates()
                toast("快捷填入已保存")
            }
            .show()
    }

    private fun showEditTemplateDialog(original: Template, onApply: (Template) -> Unit) {
        val kindCats = Ledger.sortedCategories(formKind)
        val b = DialogEditTemplateBinding.inflate(layoutInflater)
        b.editTemplateName.setText(original.n)
        b.editTemplateAmount.setText(if (original.a > 0) plainYuan(original.a) else "")
        val options = listOf("不指定分类（按名称映射/保留当前）") + kindCats.map { "${it.icon} ${it.name}" }
        b.editTemplateCategory.adapter = android.widget.ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, options
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        val index = kindCats.indexOfFirst { it.id == original.c }
        b.editTemplateCategory.setSelection(if (index >= 0) index + 1 else 0)
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("编辑快捷项")
            .setView(b.root)
            .setNegativeButton("取消", null)
            .setPositiveButton("应用", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = b.editTemplateName.text?.toString()?.trim().orEmpty()
                if (name.isEmpty()) {
                    toast("请输入名称")
                    return@setOnClickListener
                }
                val rawAmount = b.editTemplateAmount.text?.toString().orEmpty()
                val cents = if (rawAmount.isBlank()) 0L else parseYuanToCents(rawAmount) ?: run {
                    toast("金额格式不正确，最多两位小数")
                    return@setOnClickListener
                }
                if (cents < 0) {
                    toast("金额不能为负数")
                    return@setOnClickListener
                }
                val position = b.editTemplateCategory.selectedItemPosition
                val cid = if (position <= 0) "" else kindCats.getOrNull(position - 1)?.id.orEmpty()
                onApply(original.copy(n = name, a = cents, c = cid))
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /* 账户选择：底部弹层（BottomSheet），从屏幕底部滑出，选中项打绿勾 */
    private fun showAccountPicker(isFrom: Boolean) {
        val accs = Ledger.accounts
        if (accs.isEmpty()) {
            toast("还没有账户，请先到「账户」页添加")
            return
        }
        val currentId = if (isFrom) fromAccId else toAccId
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(requireContext())
        val sheet = layoutInflater.inflate(R.layout.dialog_account_picker, null)
        val listBox = sheet.findViewById<LinearLayout>(R.id.pickerList)
        sheet.findViewById<TextView>(R.id.pickerTitle).text =
            if (formKind == "transfer") {
                if (isFrom) "选择转出账户" else "选择转入账户"
            } else "选择账户"

        accs.forEach { acc ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(14))
                setBackgroundResource(
                    com.google.android.material.R.attr.selectableItemBackground.let {
                        val out = android.util.TypedValue()
                        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                        out.resourceId
                    }
                )
            }
            val nameCol = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            nameCol.addView(TextView(requireContext()).apply {
                text = acc.name
                textSize = 15f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.ink))
            })
            nameCol.addView(TextView(requireContext()).apply {
                text = "余额 ${fmtYuan(Ledger.balanceOf(acc.id))}"
                textSize = 12f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.muted))
            })
            row.addView(nameCol)
            if (acc.id == currentId) {
                row.addView(android.widget.ImageView(requireContext()).apply {
                    setImageResource(R.drawable.ic_check_green)
                })
            }
            row.setOnClickListener {
                if (isFrom) {
                    fromAccId = acc.id
                    userPickedFromAcc = true
                } else {
                    toAccId = acc.id
                    userPickedToAcc = true
                }
                dialog.dismiss()
                render()
            }
            listBox.addView(row)
        }
        dialog.setContentView(sheet)
        dialog.show()
    }

    /** 账本伪下拉：与账户选择共用底部弹层布局和交互。 */
    private fun showBookPicker() {
        val books = Ledger.books
        if (books.isEmpty()) {
            toast("暂无可用账本")
            return
        }
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(requireContext())
        val sheet = layoutInflater.inflate(R.layout.dialog_account_picker, null)
        val listBox = sheet.findViewById<LinearLayout>(R.id.pickerList)
        sheet.findViewById<TextView>(R.id.pickerTitle).text = "选择账本"

        books.forEach { book ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(20), dp(14), dp(20), dp(14))
                setBackgroundResource(
                    com.google.android.material.R.attr.selectableItemBackground.let {
                        val out = android.util.TypedValue()
                        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, out, true)
                        out.resourceId
                    }
                )
            }
            row.addView(TextView(requireContext()).apply {
                text = book.name
                textSize = 15f
                setTextColor(ContextCompat.getColor(requireContext(), R.color.ink))
            }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            if (book.id == selectedBookId) {
                row.addView(android.widget.ImageView(requireContext()).apply {
                    setImageResource(R.drawable.ic_check_green)
                })
            }
            row.setOnClickListener {
                selectedBookId = book.id
                userPickedBook = true
                dialog.dismiss()
                render()
            }
            listBox.addView(row)
        }
        dialog.setContentView(sheet)
        dialog.show()
    }

    private fun showDatePicker() {
        val parts = formDate.split("-")
        val y = parts.getOrNull(0)?.toIntOrNull() ?: Calendar.getInstance().get(Calendar.YEAR)
        val m = parts.getOrNull(1)?.toIntOrNull() ?: (Calendar.getInstance().get(Calendar.MONTH) + 1)
        val d = parts.getOrNull(2)?.toIntOrNull() ?: Calendar.getInstance().get(Calendar.DAY_OF_MONTH)
        DatePickerDialog(
            requireContext(),
            { _, yy, mm, dd ->
                formDate = "%d-%02d-%02d".format(yy, mm + 1, dd)
                binding.dateInput.setText(formDate)
            },
            y, m - 1, d
        ).show()
    }

    private fun save() {
        val amount = parseYuanToCents(binding.amountInput.text?.toString().orEmpty())
        if (amount == null || amount <= 0) {
            toast("请输入正确的金额（最多两位小数）")
            return
        }
        val note = binding.noteInput.text?.toString() ?: ""
        val bookId = resolveBookId()
        if (bookId.isEmpty() || Ledger.bookById(bookId) == null) {
            toast("请选择账本")
            return
        }
        selectedBookId = bookId
        if (formKind == "transfer") {
            if (fromAccId.isEmpty() || toAccId.isEmpty()) {
                toast("请选择转出和转入账户")
                return
            }
            if (fromAccId == toAccId) {
                toast("转出和转入账户不能相同")
                return
            }
            Ledger.saveTransaction(formKind, amount, "", fromAccId, toAccId, formDate, note, editTxId, bookId)
        } else {
            if (fromAccId.isEmpty()) {
                toast("请选择账户")
                return
            }
            if (selectedCategoryId.isEmpty()) {
                toast("请选择分类")
                return
            }
            Ledger.saveTransaction(formKind, amount, selectedCategoryId, fromAccId, "", formDate, note, editTxId, bookId)
        }
        toast(if (editTxId != null) "已保存修改" else "记一笔成功 🎉")
        resetForm()
        (activity as? MainActivity)?.showHomeTab()
    }

    private fun resetForm() {
        editTxId = null
        userPickedFromAcc = false
        userPickedToAcc = false
        userPickedBook = false
        formKind = "expense"
        selectedCategoryId = ""
        fromAccId = Ledger.accounts.firstOrNull()?.id ?: ""
        toAccId = Ledger.accounts.firstOrNull()?.id ?: ""
        selectedBookId = ""
        formDate = todayStr()
        binding.amountInput.setText("")
        binding.dateInput.setText(formDate)
        binding.noteInput.setText("")
        ensureSelections()
        render()
    }

    private fun toast(msg: String) {
        Toast.makeText(requireContext(), msg, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        // 摘掉键盘监听，避免视图销毁后仍有回调进来（会碰到已释放的 binding）
        ViewCompat.setOnApplyWindowInsetsListener(binding.root, null)
        super.onDestroyView()
        _binding = null
    }
}

/* ---------- 分类点选网格 ---------- */

class CatGridAdapter(
    private val onClick: (String) -> Unit
) : RecyclerView.Adapter<CatGridAdapter.VH>() {

    private var cats: List<Category> = emptyList()
    private var selectedId = ""

    fun submit(list: List<Category>, selected: String) {
        cats = list
        selectedId = selected
        notifyDataSetChanged()
    }

    fun setSelected(id: String) {
        selectedId = id
        notifyDataSetChanged()
    }

    override fun getItemCount() = cats.size

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(ItemCatGridBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: VH, position: Int) {
        val cat = cats[position]
        val ctx = holder.itemView.context
        val selected = cat.id == selectedId
        holder.binding.gridIcon.text = cat.icon
        holder.binding.gridName.text = cat.name
        holder.binding.gridIcon.background = ContextCompat.getDrawable(
            ctx,
            if (selected) R.drawable.bg_cat_circle_active else R.drawable.bg_cat_circle
        )
        holder.binding.gridName.setTextColor(
            ContextCompat.getColor(ctx, if (selected) R.color.primary_dark else R.color.ink)
        )
        holder.binding.gridName.setTypeface(
            holder.binding.gridName.typeface,
            if (selected) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL
        )
        holder.itemView.setOnClickListener { onClick(cat.id) }
    }

    class VH(val binding: ItemCatGridBinding) : RecyclerView.ViewHolder(binding.root)
}
