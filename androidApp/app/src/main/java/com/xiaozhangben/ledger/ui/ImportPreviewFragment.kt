package com.xiaozhangben.ledger.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.Transaction
import com.xiaozhangben.ledger.databinding.DialogEditImportCandidateBinding
import com.xiaozhangben.ledger.databinding.FragmentImportPreviewBinding
import com.xiaozhangben.ledger.databinding.ItemImportCandidateBinding
import com.xiaozhangben.ledger.util.AiImportDuplicateScanner
import com.xiaozhangben.ledger.util.AiOcrParser
import com.xiaozhangben.ledger.util.AiPendingRecord
import com.xiaozhangben.ledger.util.BillImporter
import com.xiaozhangben.ledger.util.ImportAccountRef
import com.xiaozhangben.ledger.util.ImportCandidate
import com.xiaozhangben.ledger.util.ImportCategoryRef
import com.xiaozhangben.ledger.util.ImportContext
import com.xiaozhangben.ledger.util.ImportExistingTransaction
import com.xiaozhangben.ledger.util.ImportFailure
import com.xiaozhangben.ledger.util.ImportFailureKind
import com.xiaozhangben.ledger.util.ImportFormatKind
import com.xiaozhangben.ledger.util.ImportResult
import com.xiaozhangben.ledger.util.PendingDirection
import com.xiaozhangben.ledger.util.fmtYuan
import com.xiaozhangben.ledger.util.nowIso
import com.xiaozhangben.ledger.util.parseYuanToCents
import com.xiaozhangben.ledger.util.plainYuan
import com.xiaozhangben.ledger.util.todayStr
import com.xiaozhangben.ledger.util.uuid

enum class BillImportCommitState { IDLE, RUNNING, DONE }

/** 解析与导入状态只在进程内暂存，避免把最多 5 万行数据塞进 Fragment arguments。 */
object BillImportSession {
    var result: ImportResult? = null
        private set
    var revision: Long = 0L
        private set
    @Volatile
    var commitState: BillImportCommitState = BillImportCommitState.IDLE
        private set
    @Volatile
    var lastImportedCount: Int = 0
        private set

    /** 旋转后仍需保留的用户选择；源行号在单次解析内唯一。 */
    var selectedBookId: String = ""
    var selectedAccountId: String = ""
    var selectedSourceRows: MutableSet<Int>? = null

    fun set(value: ImportResult) {
        result = value
        revision++
        commitState = BillImportCommitState.IDLE
        lastImportedCount = 0
        selectedBookId = ""
        selectedAccountId = ""
        selectedSourceRows = null
    }

    @Synchronized
    fun beginImport(): Boolean {
        if (commitState != BillImportCommitState.IDLE || result == null) return false
        commitState = BillImportCommitState.RUNNING
        return true
    }

    @Synchronized
    fun finishImport(revisionAtStart: Long, count: Int): Boolean {
        if (revision != revisionAtStart || result == null) return false
        lastImportedCount = count
        commitState = BillImportCommitState.DONE
        return true
    }

    @Synchronized
    fun failImport(revisionAtStart: Long): Boolean {
        if (revision != revisionAtStart || result == null) return false
        commitState = BillImportCommitState.IDLE
        return true
    }

    fun isRunning(): Boolean = commitState == BillImportCommitState.RUNNING

    fun isDone(): Boolean = commitState == BillImportCommitState.DONE

    fun clear() {
        result = null
        revision++
        commitState = BillImportCommitState.IDLE
        lastImportedCount = 0
        selectedBookId = ""
        selectedAccountId = ""
        selectedSourceRows = null
    }
}

private data class PreviewItem(
    var candidate: ImportCandidate,
    var selected: Boolean = !candidate.suspectedDuplicate
)

/** 三条导入路径共用的确认页。 */
class ImportPreviewFragment : Fragment() {

    private var _binding: FragmentImportPreviewBinding? = null
    private val binding get() = _binding!!

    private val items = mutableListOf<PreviewItem>()
    private val failures = mutableListOf<ImportFailure>()
    private val pending = mutableListOf<PendingDirection>()
    private val pendingAi = mutableListOf<AiPendingRecord>()
    private var result: ImportResult? = null
    private var contextForImport: ImportContext? = null
    private lateinit var adapter: ImportCandidateAdapter
    private var selectedBookId = ""
    private var selectedAccountId = ""
    private var importing = false
    private var importDone = false
    private var loadedRevision = -1L
    private var expiredHandled = false
    private val statusHandler = Handler(Looper.getMainLooper())
    private val statusPoll = object : Runnable {
        override fun run() {
            if (!isAdded || !importing) return
            when {
                BillImportSession.isDone() -> {
                    importing = false
                    importDone = true
                    refreshUi()
                    toast("导入已完成：${BillImportSession.lastImportedCount} 笔")
                }
                !BillImportSession.isRunning() -> {
                    importing = false
                    importDone = false
                    refreshUi()
                    toast("导入未完成，数据未改动")
                }
                else -> statusHandler.postDelayed(this, 500)
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentImportPreviewBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        adapter = ImportCandidateAdapter(
            items,
            onSelectionChanged = { candidate, checked ->
                val chosen = BillImportSession.selectedSourceRows ?: mutableSetOf()
                if (checked) chosen += candidate.sourceRow else chosen -= candidate.sourceRow
                BillImportSession.selectedSourceRows = chosen
                refreshUi()
            },
            onEdit = { item -> editCandidate(item) }
        )
        binding.importCandidateList.layoutManager = LinearLayoutManager(requireContext())
        binding.importCandidateList.adapter = adapter
        binding.importBookRow.setOnClickListener { showBookPicker() }
        binding.importAccountRow.setOnClickListener { showAccountPicker() }
        binding.btnImportCancel.setOnClickListener {
            if (!importing) (activity as? MainActivity)?.closeImportPage()
        }
        binding.btnImportConfirm.setOnClickListener { confirmImport() }
        binding.btnShowImportProblems.setOnClickListener { showProblems() }
        binding.btnResolvePending.setOnClickListener {
            if (pendingAi.isNotEmpty()) showAiPendingList() else showPendingPicker()
        }
        binding.btnImportSelectAll.setOnClickListener {
            if (importing || importDone) return@setOnClickListener
            items.forEach { it.selected = true }
            BillImportSession.selectedSourceRows =
                items.mapTo(mutableSetOf()) { it.candidate.sourceRow }
            refreshUi()
        }
        binding.btnImportClearAll.setOnClickListener {
            if (importing || importDone) return@setOnClickListener
            items.forEach { it.selected = false }
            BillImportSession.selectedSourceRows = mutableSetOf()
            refreshUi()
        }
        loadCurrentSession(force = true)
        if (importing) statusHandler.postDelayed(statusPoll, 500)
        binding.root.post {
            if (isAdded && !isHidden && BillImportSession.result == null) handleExpiredSession()
        }
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && isAdded) {
            if (!loadCurrentSession() && !isHidden) handleExpiredSession()
        }
    }

    /** 页面常驻 hide/show；每次显示都按会话版本重新装载，避免第二次导入显示旧列表。 */
    fun loadSession() {
        if (_binding == null) return
        if (!loadCurrentSession() && !isHidden) handleExpiredSession()
    }

    /** 页面退出时释放最多 5 万行的解析结果，避免常驻 Fragment 长期占用内存。 */
    fun releaseSessionData() {
        statusHandler.removeCallbacks(statusPoll)
        loadedRevision = -1L
        result = null
        contextForImport = null
        items.clear()
        failures.clear()
        pending.clear()
        pendingAi.clear()
        importing = false
        importDone = false
        expiredHandled = false
    }

    fun isImportRunning(): Boolean = BillImportSession.isRunning() || importing

    private fun loadCurrentSession(force: Boolean = false): Boolean {
        val loaded = BillImportSession.result ?: return false
        if (!force && loadedRevision == BillImportSession.revision) return true
        loadedRevision = BillImportSession.revision
        result = loaded
        items.clear()
        failures.clear()
        pending.clear()
        pendingAi.clear()
        val savedSelection = BillImportSession.selectedSourceRows
        items += loaded.candidates.map {
            PreviewItem(it, savedSelection?.contains(it.sourceRow) ?: false)
        }
        failures += loaded.failures
        pending += loaded.pendingDirections
        pendingAi += loaded.pendingAi
        contextForImport = buildContext()
        val savedBook = BillImportSession.selectedBookId
        selectedBookId = savedBook.takeIf { Ledger.bookById(it) != null }
            ?: Ledger.defaultBook()?.id
            ?: Ledger.books.firstOrNull()?.id.orEmpty()
        BillImportSession.selectedBookId = selectedBookId
        if (loaded.format == ImportFormatKind.AI_OCR) {
            val ctx = contextForImport!!
            val savedAccount = BillImportSession.selectedAccountId
            selectedAccountId = savedAccount.takeIf { id ->
                ctx.accounts.any { it.id == id }
            } ?: items.firstOrNull()?.candidate?.accountId?.takeIf { id ->
                ctx.accounts.any { it.id == id }
            } ?: ctx.defaultAccountId.takeIf { id ->
                ctx.accounts.any { it.id == id }
            } ?: ctx.accounts.firstOrNull()?.id.orEmpty()
            BillImportSession.selectedAccountId = selectedAccountId
            applyAccountToAllRows(selectedAccountId)
        } else {
            selectedAccountId = ""
            BillImportSession.selectedAccountId = ""
        }
        if (isAiImport()) {
            // 先按“同账户 + 金额/多笔合计”重新查重，再决定默认勾选。
            reevaluateAiDuplicates()
            val chosen = savedSelection ?: items
                .filterNot { it.candidate.suspectedDuplicate }
                .mapTo(mutableSetOf()) { it.candidate.sourceRow }
                .also { BillImportSession.selectedSourceRows = it }
            items.forEach { it.selected = it.candidate.sourceRow in chosen }
        } else {
            val chosen = savedSelection ?: loaded.candidates
                .filterNot { it.suspectedDuplicate }
                .mapTo(mutableSetOf()) { it.sourceRow }
                .also { BillImportSession.selectedSourceRows = it }
            items.forEach { it.selected = it.candidate.sourceRow in chosen }
        }
        importing = BillImportSession.isRunning()
        importDone = BillImportSession.isDone()
        expiredHandled = false
        refreshUi()
        return true
    }

    private fun handleExpiredSession() {
        if (expiredHandled) return
        expiredHandled = true
        Toast.makeText(requireContext(), "导入内容已失效，请重新选择文件", Toast.LENGTH_SHORT).show()
        binding.root.post { (activity as? MainActivity)?.closeImportPage() }
    }

    private fun buildContext(): ImportContext {
        val accounts = Ledger.accounts.map { ImportAccountRef(it.id, it.name, it.type) }
        val categories = Ledger.categories.map { ImportCategoryRef(it.id, it.name, it.kind) }
        val keys = Ledger.transactions.mapTo(mutableSetOf()) {
            BillImporter.duplicateKey(
                it.date, it.amount, it.kind, it.fromAccountId, it.toAccountId, it.note
            )
        }
        return ImportContext(
            accounts = accounts,
            categories = categories,
            defaultAccountId = Ledger.accounts.firstOrNull()?.id.orEmpty(),
            existingDuplicateKeys = keys
        )
    }

    private fun isAiOcr(): Boolean = result?.format == ImportFormatKind.AI_OCR

    private fun isAiImport(): Boolean =
        result?.format == ImportFormatKind.AI_OCR || result?.format == ImportFormatKind.AI_TABLE

    /** 一张截图默认只有一个账户：页面级账户覆盖所有识别行。 */
    private fun applyAccountToAllRows(accountId: String) {
        val account = Ledger.accountById(accountId) ?: return
        selectedAccountId = account.id
        BillImportSession.selectedAccountId = account.id
        for (item in items) {
            item.candidate = item.candidate.copy(
                accountId = account.id,
                accountName = account.name
            )
        }
    }

    private fun existingTransactionsForBook(bookId: String): List<ImportExistingTransaction> =
        Ledger.transactions.asSequence()
            .filter {
                it.ledgerId == bookId && (it.kind == "expense" || it.kind == "income")
            }
            .map {
                ImportExistingTransaction(
                    date = it.date,
                    amount = it.amount,
                    kind = it.kind,
                    accountId = it.fromAccountId,
                    note = it.note
                )
            }
            .toList()

    /**
     * 换账本/换账户后按目标账本重新查重。
     * v6.0.2 适中偏严：同日同额、相邻日同额且商户/备注相似、2-4 笔组合同日或相邻日
     * 且必须有辅助依据；彻底取消跨 30 天任意金额组合。
     */
    private fun reevaluateAiDuplicates() {
        if (!isAiImport()) return
        val matches = AiImportDuplicateScanner.scan(
            candidates = items.map { it.candidate },
            existing = existingTransactionsForBook(selectedBookId)
        )
        val saved = BillImportSession.selectedSourceRows
        val chosen = saved ?: mutableSetOf()
        for (item in items) {
            val reason = matches[item.candidate.sourceRow].orEmpty()
            val duplicate = reason.isNotEmpty()
            item.candidate = item.candidate.copy(
                suspectedDuplicate = duplicate,
                duplicateReason = reason
            )
            if (duplicate && item.selected) {
                item.selected = false
                chosen -= item.candidate.sourceRow
            }
        }
        if (saved != null) BillImportSession.selectedSourceRows = chosen
    }

    private fun aiDuplicateCount(): Int = items.count { it.candidate.suspectedDuplicate }

    private fun refreshUi() {
        val r = result ?: return
        val duplicates = items.count { it.candidate.suspectedDuplicate }
        val selected = items.count { it.selected }
        binding.importFormatText.text = "识别格式：${r.format.label} · 来源：${r.fileName}"
        val summary = buildString {
            when {
                importing -> append("正在写入数据库，请稍候…\n")
                importDone -> append("本次导入已完成：${BillImportSession.lastImportedCount} 笔\n")
            }
            val normal = items.count { !it.candidate.suspectedDuplicate }
            val failed = failures.size + pending.size
            append("正常 $normal 笔 · 待确认 ${pendingAi.size} 笔 · 疑似重复 $duplicates 笔 · 识别失败 ${failures.size} 笔")
            append("\n可导入 ${items.size} 笔 · 已选 $selected 笔")
            val unresolved = failures.size + pending.size
            if (unresolved > 0) {
                append("\n未导入 $unresolved 笔")
                if (pending.isNotEmpty()) append("（方向待指定 ${pending.size} 笔）")
            }
        }
        binding.importSummaryText.text = summary
        val ai = isAiOcr()
        val warnings = r.warnings.filterNot {
            ai && (it.contains("默认账户") || it.contains("账户名已按本地账户匹配"))
        }.toMutableList()
        if (ai) warnings += "账户统一使用上方所选账户，可在明细中单独修改"
        if (isAiImport()) {
            warnings += "疑似重复只做提示：同日同额，或相邻日同额且有商户/备注/时间相似依据，或同日/相邻日 2-4 笔合计相同且有辅助依据；默认不勾选，可手动勾选导入"
        }
        binding.importWarningsText.text = warnings.joinToString("\n")
        binding.importWarningsText.visibility =
            if (warnings.isEmpty()) View.GONE else View.VISIBLE

        val busy = importing || importDone
        val book = Ledger.bookById(selectedBookId)
        binding.importBookValue.text = book?.name ?: "暂无可用账本"
        binding.importBookRow.isEnabled = Ledger.books.isNotEmpty() && !busy
        binding.importAccountRow.visibility = if (ai) View.VISIBLE else View.GONE
        binding.importAccountValue.text =
            Ledger.accountById(selectedAccountId)?.name ?: "未选择"
        binding.importAccountRow.isEnabled =
            ai && Ledger.accounts.isNotEmpty() && !busy

        binding.importCandidateList.visibility = if (items.isEmpty()) View.GONE else View.VISIBLE
        binding.importEmptyText.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        val aiPendingCount = pendingAi.size
        binding.btnResolvePending.visibility =
            if (pending.isEmpty() && aiPendingCount == 0) View.GONE else View.VISIBLE
        binding.btnResolvePending.text = if (aiPendingCount > 0) {
            "查看 / 补齐待确认（$aiPendingCount 笔）"
        } else {
            "指定待确认方向（${pending.size} 笔）"
        }
        binding.btnResolvePending.isEnabled = !busy
        binding.btnResolvePending.alpha = if (busy) 0.5f else 1f
        val hasProblems = failures.isNotEmpty() || pending.isNotEmpty() || aiPendingCount > 0 ||
            items.any { it.candidate.suspectedDuplicate && !it.selected }
        binding.btnShowImportProblems.visibility = if (hasProblems) View.VISIBLE else View.GONE
        val problemCount = failures.size + pending.size + aiPendingCount +
            items.count { it.candidate.suspectedDuplicate && !it.selected }
        binding.btnShowImportProblems.text = "查看未导入明细（$problemCount 条）"

        val canImport = !busy && selected > 0 && book != null
        binding.btnImportConfirm.isEnabled = canImport
        binding.btnImportConfirm.alpha = if (canImport) 1f else 0.5f
        binding.btnImportCancel.isEnabled = !importing
        binding.btnImportCancel.alpha = if (importing) 0.5f else 1f
        binding.btnImportSelectAll.isEnabled = !busy && items.isNotEmpty()
        binding.btnImportClearAll.isEnabled = !busy && items.isNotEmpty()
        binding.btnImportSelectAll.alpha = if (busy || items.isEmpty()) 0.5f else 1f
        binding.btnImportClearAll.alpha = if (busy || items.isEmpty()) 0.5f else 1f
        adapter.canInteract = !busy
        adapter.notifySelectionChanged()
    }

    private fun editCandidate(item: PreviewItem) {
        if (importing || importDone) return
        val ctx = contextForImport ?: return
        val current = item.candidate
        val b = DialogEditImportCandidateBinding.inflate(layoutInflater)
        b.editCandidateDate.setText(current.date)
        b.editCandidateAmount.setText(plainYuan(current.amount))
        b.editCandidateNote.setText(current.note)

        val kindIds = arrayOf("expense", "income")
        b.editCandidateKind.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, arrayOf("支出", "收入")
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.editCandidateKind.setSelection(if (current.kind == "income") 1 else 0)

        var kind = current.kind
        var categoryList: List<ImportCategoryRef> = emptyList()
        var accountList: List<ImportAccountRef> = ctx.accounts

        fun refreshCategories(preferredId: String?) {
            categoryList = ctx.categories.filter { it.kind == kind }
            b.editCandidateCategory.adapter = ArrayAdapter(
                requireContext(),
                android.R.layout.simple_spinner_item,
                categoryList.map { it.name }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            val preferred = categoryList.indexOfFirst { it.id == preferredId }.coerceAtLeast(0)
            b.editCandidateCategory.setSelection(preferred)
        }

        refreshCategories(current.categoryId)
        b.editCandidateKind.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long
                ) {
                    val next = kindIds.getOrNull(position) ?: "expense"
                    if (next == kind) return
                    kind = next
                    refreshCategories(null)
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }

        b.editCandidateAccount.adapter = ArrayAdapter(
            requireContext(),
            android.R.layout.simple_spinner_item,
            accountList.map { it.name }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.editCandidateAccount.setSelection(
            accountList.indexOfFirst { it.id == current.accountId }.coerceAtLeast(0)
        )

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("编辑导入记录")
            .setView(b.root)
            .setNegativeButton("取消", null)
            .setPositiveButton("应用", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val date = BillImporter.normalizeDateOrNull(
                    b.editCandidateDate.text?.toString().orEmpty()
                )
                if (date == null) {
                    toast("日期格式不正确，请使用 2026-11-03 这类明确格式")
                    return@setOnClickListener
                }
                if (date > todayStr()) {
                    toast("日期不能晚于今天")
                    return@setOnClickListener
                }
                val cents = parseYuanToCents(b.editCandidateAmount.text?.toString().orEmpty())
                if (cents == null || cents <= 0L) {
                    toast("金额必须大于 0，且最多两位小数")
                    return@setOnClickListener
                }
                val category = categoryList.getOrNull(b.editCandidateCategory.selectedItemPosition)
                val account = accountList.getOrNull(b.editCandidateAccount.selectedItemPosition)
                if (category == null || account == null) {
                    toast("请选择有效的分类和账户")
                    return@setOnClickListener
                }
                val note = b.editCandidateNote.text?.toString()?.trim().orEmpty()
                val duplicate = if (isAiImport()) {
                    false
                } else {
                    BillImporter.duplicateKey(
                        date, cents, kind, account.id, "", note
                    ) in ctx.existingDuplicateKeys
                }
                item.candidate = current.copy(
                    date = date,
                    kind = kind,
                    amount = cents,
                    categoryId = category.id,
                    categoryName = category.name,
                    accountId = account.id,
                    accountName = account.name,
                    note = note,
                    suspectedDuplicate = duplicate,
                    duplicateReason = ""
                )
                item.selected = true
                val chosen = BillImportSession.selectedSourceRows ?: mutableSetOf()
                chosen += item.candidate.sourceRow
                BillImportSession.selectedSourceRows = chosen
                if (isAiImport()) {
                    reevaluateAiDuplicates()
                    // 用户刚手工编辑过这一条，保持勾选，避免被批量查重再次取消。
                    item.selected = true
                    val after = BillImportSession.selectedSourceRows ?: mutableSetOf()
                    after += item.candidate.sourceRow
                    BillImportSession.selectedSourceRows = after
                }
                refreshUi()
                toast("已更新这条记录，请继续核对")
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun showBookPicker() {
        if (importing || importDone) return
        if (Ledger.books.isEmpty()) {
            toast("暂无可用账本")
            return
        }
        val books = Ledger.books
        val checked = books.indexOfFirst { it.id == selectedBookId }.coerceAtLeast(0)
        AlertDialog.Builder(requireContext())
            .setTitle("选择目标账本")
            .setSingleChoiceItems(books.map { it.name }.toTypedArray(), checked) { dialog, which ->
                selectedBookId = books[which].id
                BillImportSession.selectedBookId = selectedBookId
                dialog.dismiss()
                if (isAiImport()) {
                    reevaluateAiDuplicates()
                    toast("已切换账本，重新检测到 ${aiDuplicateCount()} 笔疑似重复")
                }
                refreshUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showAccountPicker() {
        if (importing || importDone || !isAiOcr()) return
        val accounts = Ledger.accounts
        if (accounts.isEmpty()) {
            toast("没有可用账户")
            return
        }
        val checked = accounts.indexOfFirst { it.id == selectedAccountId }.coerceAtLeast(0)
        AlertDialog.Builder(requireContext())
            .setTitle("选择统一账户")
            .setSingleChoiceItems(accounts.map { it.name }.toTypedArray(), checked) { dialog, which ->
                val account = accounts[which]
                applyAccountToAllRows(account.id)
                reevaluateAiDuplicates()
                dialog.dismiss()
                refreshUi()
                toast("已统一切换账户，重新检测到 ${aiDuplicateCount()} 笔疑似重复")
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPendingPicker() {
        if (importing || importDone || pending.isEmpty()) return
        val labels = pending.map {
            "第 ${it.sourceRow} 行 · ${it.date} · ${fmtYuan(it.amount)} · 收/支「${it.rawDirection}」"
        }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle("选择要指定方向的账单")
            .setItems(labels) { _, which ->
                val item = pending.getOrNull(which) ?: return@setItems
                chooseDirection(item)
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 待确认记录列表：每条保留原始原因，点击进入补齐/确认收支方向。 */
    private fun showAiPendingList() {
        if (importing || importDone || pendingAi.isEmpty()) return
        val labels = pendingAi.map { p ->
            val d = p.date.ifBlank { p.rawDate.ifBlank { "日期缺失" } }
            val a = p.amount?.let { plainYuan(it) + " 元" } ?: p.rawAmount.ifBlank { "金额缺失" }
            val k = when (p.kind) { "expense" -> "支出"; "income" -> "收入"; else -> "收支待定" }
            val special = AiOcrParser.specialLabel(p.specialType).let { if (it.isBlank()) "" else " · $it" }
            "第 ${p.sourceRow} 行 · $d · $a · $k$special\n${p.reason}"
        }.toTypedArray()
        AlertDialog.Builder(requireContext())
            .setTitle("待确认记录（${pendingAi.size} 笔）")
            .setItems(labels) { _, which ->
                pendingAi.getOrNull(which)?.let { editAiPending(it) }
            }
            .setNegativeButton("关闭", null)
            .show()
    }

    /** 补齐待确认行的日期/金额/收支/分类/账户；通过校验后转为正常候选并重新查重。 */
    private fun editAiPending(pendingRecord: AiPendingRecord) {
        if (importing || importDone) return
        val ctx = contextForImport ?: return
        val b = DialogEditImportCandidateBinding.inflate(layoutInflater)
        b.editCandidateDate.setText(pendingRecord.date.ifBlank { pendingRecord.rawDate })
        b.editCandidateAmount.setText(pendingRecord.amount?.let { plainYuan(it) } ?: "")
        b.editCandidateNote.setText(pendingRecord.note)

        val kindLabels = arrayOf("请选择收支类型", "支出", "收入")
        val kindIds = arrayOf("", "expense", "income")
        b.editCandidateKind.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, kindLabels
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        var kind = pendingRecord.kind.takeIf { it == "expense" || it == "income" } ?: ""
        b.editCandidateKind.setSelection(when (kind) { "expense" -> 1; "income" -> 2; else -> 0 })

        var categoryList: List<ImportCategoryRef> = emptyList()
        val accountList = ctx.accounts

        fun refreshCategories(preferredId: String?, preferredName: String?) {
            if (kind.isEmpty()) {
                categoryList = emptyList()
                b.editCandidateCategory.adapter = ArrayAdapter(
                    requireContext(), android.R.layout.simple_spinner_item, listOf("请先选择收支类型")
                ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
                return
            }
            categoryList = ctx.categories.filter { it.kind == kind }
            b.editCandidateCategory.adapter = ArrayAdapter(
                requireContext(), android.R.layout.simple_spinner_item, categoryList.map { it.name }
            ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
            var index = categoryList.indexOfFirst { it.id == preferredId }
            if (index < 0 && !preferredName.isNullOrBlank()) {
                index = categoryList.indexOfFirst { it.name.trim() == preferredName.trim() }
            }
            b.editCandidateCategory.setSelection(index.coerceAtLeast(0))
        }
        refreshCategories(pendingRecord.categoryId, pendingRecord.rawCategory)
        b.editCandidateKind.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val next = kindIds.getOrNull(position).orEmpty()
                if (next == kind) return
                kind = next
                refreshCategories(null, pendingRecord.rawCategory)
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        b.editCandidateAccount.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, accountList.map { it.name }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.editCandidateAccount.setSelection(
            accountList.indexOfFirst { it.id == pendingRecord.accountId }.coerceAtLeast(0)
        )

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("补齐待确认记录（第 ${pendingRecord.sourceRow} 行）")
            .setMessage("待确认原因：${pendingRecord.reason}")
            .setView(b.root)
            .setNegativeButton("取消", null)
            .setPositiveButton("确认并转为正常", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val date = BillImporter.normalizeDateOrNull(b.editCandidateDate.text?.toString().orEmpty())
                if (date == null) {
                    toast("日期格式不正确，请使用 2026-11-03 这类明确格式")
                    return@setOnClickListener
                }
                if (date > todayStr()) {
                    toast("日期不能晚于今天")
                    return@setOnClickListener
                }
                val cents = parseYuanToCents(b.editCandidateAmount.text?.toString().orEmpty())
                if (cents == null || cents <= 0L) {
                    toast("金额必须大于 0，且最多两位小数")
                    return@setOnClickListener
                }
                if (kind.isEmpty()) {
                    toast("请选择明确的收支类型")
                    return@setOnClickListener
                }
                val category = categoryList.getOrNull(b.editCandidateCategory.selectedItemPosition)
                val account = accountList.getOrNull(b.editCandidateAccount.selectedItemPosition)
                if (category == null || account == null) {
                    toast("请选择有效的分类和账户")
                    return@setOnClickListener
                }
                val note = b.editCandidateNote.text?.toString()?.trim().orEmpty()
                val candidate = ImportCandidate(
                    sourceRow = pendingRecord.sourceRow,
                    date = date,
                    kind = kind,
                    amount = cents,
                    categoryId = category.id,
                    categoryName = category.name,
                    accountId = account.id,
                    accountName = account.name,
                    note = note,
                    suspectedDuplicate = false,
                    merchant = pendingRecord.merchant,
                    time = pendingRecord.time,
                    specialType = "normal",
                    accountHint = pendingRecord.aiAccountName,
                    sourceSegment = pendingRecord.sourceSegment,
                    uncertainFields = emptyList()
                )
                pendingAi.remove(pendingRecord)
                items += PreviewItem(candidate, selected = false)
                items.sortBy { it.candidate.sourceRow }
                reevaluateAiDuplicates()
                val target = items.firstOrNull { it.candidate.sourceRow == pendingRecord.sourceRow }
                if (target != null && !target.candidate.suspectedDuplicate) {
                    target.selected = true
                    val chosen = BillImportSession.selectedSourceRows ?: mutableSetOf()
                    chosen += pendingRecord.sourceRow
                    BillImportSession.selectedSourceRows = chosen
                }
                refreshUi()
                if (target?.candidate?.suspectedDuplicate == true) {
                    toast("已通过校验并转为正常行；查重命中疑似重复，默认未勾选，可手动勾选")
                } else {
                    toast("已通过校验并转为正常行，可继续核对")
                }
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    private fun chooseDirection(pendingItem: PendingDirection) {
        if (importing || importDone) return
        val labels = arrayOf("记为支出", "记为收入")
        AlertDialog.Builder(requireContext())
            .setTitle("第 ${pendingItem.sourceRow} 行：${fmtYuan(pendingItem.amount)}")
            .setItems(labels) { _, which ->
                val kind = if (which == 0) "expense" else "income"
                val ctx = contextForImport
                if (ctx == null) {
                    toast("导入内容已失效，请重新选择文件")
                    return@setItems
                }
                val resolved = BillImporter.resolvePending(pendingItem, kind, ctx)
                pending.remove(pendingItem)
                val candidate = resolved.candidate
                if (candidate != null) {
                    items += PreviewItem(candidate)
                    if (!candidate.suspectedDuplicate) {
                        val chosen = BillImportSession.selectedSourceRows ?: mutableSetOf()
                        chosen += candidate.sourceRow
                        BillImportSession.selectedSourceRows = chosen
                    }
                    items.sortBy { it.candidate.sourceRow }
                    toast("已指定为${if (kind == "expense") "支出" else "收入"}")
                } else {
                    failures += resolved.failure ?: ImportFailure(
                        pendingItem.sourceRow,
                        ImportFailureKind.DIRECTION,
                        "方向指定后仍无法导入"
                    )
                }
                refreshUi()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun confirmImport() {
        if (importing || importDone) return
        val selected = items.filter { it.selected }.map { it.candidate }
        if (selected.isEmpty()) {
            toast("请至少勾选一笔账单")
            return
        }
        val book = Ledger.bookById(selectedBookId)
        if (book == null) {
            toast("请选择目标账本")
            return
        }
        if (!BillImportSession.beginImport()) {
            importing = BillImportSession.isRunning()
            importDone = BillImportSession.isDone()
            refreshUi()
            toast("该批次已开始导入，请勿重复确认")
            return
        }
        val revisionAtStart = BillImportSession.revision
        importing = true
        importDone = false
        refreshUi()
        val now = nowIso()
        val rows = selected.map { item ->
            Transaction(
                id = uuid(),
                kind = item.kind,
                amount = item.amount,
                categoryId = item.categoryId,
                fromAccountId = item.accountId,
                toAccountId = "",
                date = item.date,
                note = item.note,
                createdAt = now,
                updatedAt = now,
                ledgerId = book.id,
                sort = 0
            )
        }
        val skippedDuplicates = items.count { it.candidate.suspectedDuplicate && !it.selected }
        val skippedManual = items.count { !it.candidate.suspectedDuplicate && !it.selected }
        val failureSnapshot = failures.toList()
        val pendingSnapshot = pending.toList()
        val pendingAiSnapshot = pendingAi.toList()
        val mode = "bill_import_${result?.format?.name?.lowercase() ?: "table"}"
        Thread {
            try {
                val count = Ledger.importTransactions(rows, book.id, mode)
                val current = BillImportSession.finishImport(revisionAtStart, count)
                activity?.runOnUiThread {
                    if (!current || !isAdded || BillImportSession.revision != revisionAtStart) {
                        return@runOnUiThread
                    }
                    statusHandler.removeCallbacks(statusPoll)
                    importing = false
                    importDone = true
                    (activity as? MainActivity)?.refreshAll()
                    if (isHidden) {
                        (activity as? MainActivity)?.toast("导入完成：$count 笔")
                        return@runOnUiThread
                    }
                    refreshUi()
                    showReport(count, skippedDuplicates, skippedManual, failureSnapshot, pendingSnapshot, pendingAiSnapshot)
                }
            } catch (e: Exception) {
                val current = BillImportSession.failImport(revisionAtStart)
                activity?.runOnUiThread {
                    if (!current || !isAdded || BillImportSession.revision != revisionAtStart) {
                        return@runOnUiThread
                    }
                    statusHandler.removeCallbacks(statusPoll)
                    importing = false
                    importDone = false
                    refreshUi()
                    AlertDialog.Builder(requireContext())
                        .setTitle("导入失败")
                        .setMessage("数据未改动：${e.message ?: e.javaClass.simpleName}")
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }.start()
    }

    private fun showReport(
        imported: Int,
        skippedDuplicates: Int,
        skippedManual: Int,
        failuresAtImport: List<ImportFailure>,
        pendingAtImport: List<PendingDirection>,
        pendingAiAtImport: List<AiPendingRecord> = emptyList()
    ) {
        val formatErrors = failuresAtImport.count { it.kind == ImportFailureKind.FORMAT }
        val categoryErrors = failuresAtImport.count { it.kind == ImportFailureKind.CATEGORY }
        val accountErrors = failuresAtImport.count { it.kind == ImportFailureKind.ACCOUNT }
        val text = buildString {
            append("成功导入：$imported 笔\n")
            append("疑似重复（已跳过）：$skippedDuplicates 笔\n")
            append("格式错误（未导入）：$formatErrors 笔\n")
            append("分类未匹配（未导入）：$categoryErrors 笔\n")
            if (accountErrors > 0) append("账户未匹配（未导入）：$accountErrors 笔\n")
            if (pendingAtImport.isNotEmpty()) {
                append("方向未指定（未导入）：${pendingAtImport.size} 笔\n")
            }
            if (pendingAiAtImport.isNotEmpty()) {
                append("待确认（未补齐，未导入）：${pendingAiAtImport.size} 笔\n")
            }
            if (skippedManual > 0) append("手动取消勾选：$skippedManual 笔")
        }.trimEnd()
        AlertDialog.Builder(requireContext())
            .setTitle("导入完成")
            .setMessage(text)
            .setPositiveButton("完成") { _, _ ->
                (activity as? MainActivity)?.closeImportPage()
            }
            .setNeutralButton("查看明细") { _, _ ->
                showProblemDialog(
                    buildProblemLines(
                        failuresAtImport,
                        pendingAtImport,
                        items.filter { it.candidate.suspectedDuplicate && !it.selected }.map { it.candidate },
                        pendingAiAtImport
                    )
                )
            }
            .setCancelable(false)
            .show()
    }

    private fun showProblems() {
        showProblemDialog(
            buildProblemLines(
                failures,
                pending,
                items.filter { it.candidate.suspectedDuplicate && !it.selected }.map { it.candidate },
                pendingAi
            )
        )
    }

    private fun buildProblemLines(
        failedRows: List<ImportFailure>,
        pendingRows: List<PendingDirection>,
        skippedDuplicates: List<ImportCandidate>,
        pendingAiRows: List<AiPendingRecord> = emptyList()
    ): List<String> {
        val lines = mutableListOf<String>()
        failedRows.sortedBy { it.sourceRow }.forEach {
            val raw = if (it.rawFields.isEmpty()) "" else
                " · 原始字段：" + it.rawFields.entries.joinToString("，") { (k, v) -> "$k=$v" }.take(600)
            lines += "第 ${it.sourceRow} 行 · ${it.kind.label}：${it.reason}$raw"
        }
        pendingRows.sortedBy { it.sourceRow }.forEach {
            lines += "第 ${it.sourceRow} 行 · 方向待指定：收/支「${it.rawDirection}」"
        }
        pendingAiRows.sortedBy { it.sourceRow }.forEach {
            val raw = listOfNotNull(
                it.rawDate.takeIf { v -> v.isNotBlank() }?.let { v -> "原始日期=$v" },
                it.rawAmount.takeIf { v -> v.isNotBlank() }?.let { v -> "原始金额=$v" },
                it.rawKind.takeIf { v -> v.isNotBlank() }?.let { v -> "原始收支=$v" },
                it.rawCategory.takeIf { v -> v.isNotBlank() }?.let { v -> "AI分类=$v" },
                it.aiAccountName.takeIf { v -> v.isNotBlank() }?.let { v -> "AI账户参考=$v" }
            ).joinToString("，")
            lines += "第 ${it.sourceRow} 行 · 待确认：${it.reason}" + if (raw.isBlank()) "" else " · $raw"
        }
        skippedDuplicates.sortedBy { it.sourceRow }.forEach {
            val reason = it.duplicateReason
                .takeIf { value -> value.isNotBlank() }
                ?.let { value -> " · $value" }
                .orEmpty()
            lines += "第 ${it.sourceRow} 行 · 疑似重复（已跳过）：" +
                "${it.date} ${fmtYuan(it.amount)}$reason"
        }
        if (lines.isEmpty()) lines += "没有未导入记录"
        return lines
    }

    private fun showProblemDialog(lines: List<String>) {
        val recycler = RecyclerView(requireContext()).apply {
            layoutManager = LinearLayoutManager(requireContext())
            adapter = ProblemLineAdapter(lines)
        }
        val container = FrameLayout(requireContext()).apply {
            setPadding(dp(20), dp(8), dp(20), 0)
            minimumHeight = (resources.displayMetrics.heightPixels * 0.55).toInt()
            addView(
                recycler,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
        }
        AlertDialog.Builder(requireContext())
            .setTitle("未导入明细（${lines.size} 条）")
            .setView(container)
            .setPositiveButton("关闭", null)
            .show()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        statusHandler.removeCallbacks(statusPoll)
        super.onDestroyView()
        _binding = null
    }
}

private class ImportCandidateAdapter(
    private val items: List<PreviewItem>,
    private val onSelectionChanged: (ImportCandidate, Boolean) -> Unit,
    private val onEdit: (PreviewItem) -> Unit
) : RecyclerView.Adapter<ImportCandidateAdapter.VH>() {

    var canInteract: Boolean = true

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemImportCandidateBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.bind(items[position])
    }

    fun notifySelectionChanged() {
        notifyDataSetChanged()
    }

    inner class VH(private val binding: ItemImportCandidateBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(item: PreviewItem) {
            val candidate = item.candidate
            binding.importCandidateCheck.setOnCheckedChangeListener(null)
            binding.importCandidateCheck.isChecked = item.selected
            binding.importCandidateCheck.isEnabled = canInteract
            binding.importCandidateCheck.alpha = if (canInteract) 1f else 0.5f
            binding.importCandidateCheck.setOnCheckedChangeListener { _, checked ->
                if (!canInteract) return@setOnCheckedChangeListener
                item.selected = checked
                onSelectionChanged(candidate, checked)
            }
            binding.candidateRoot.setBackgroundResource(
                if (candidate.suspectedDuplicate) R.drawable.bg_import_duplicate else R.drawable.bg_card
            )
            binding.importCandidateTitle.text =
                "${candidate.date}  ${fmtYuan(candidate.amount)}"
            binding.importCandidateKind.text =
                if (candidate.kind == "income") "收入" else "支出"
            binding.importCandidateKind.setTextColor(
                ContextCompat.getColor(
                    binding.root.context,
                    if (candidate.kind == "income") R.color.primary else R.color.expense
                )
            )
            binding.importCandidateMeta.text = buildString {
                append(candidate.categoryName)
                append(" · ")
                append(candidate.accountName)
                append(" · 第 ")
                append(candidate.sourceRow)
                append(" 行")
                if (candidate.sourceSegment > 0) {
                    append(" · 第 ")
                    append(candidate.sourceSegment)
                    append(" 段")
                }
                if (candidate.accountHint.isNotBlank()) {
                    append(" · AI 账户参考：")
                    append(candidate.accountHint)
                }
                if (candidate.specialType != "normal") {
                    append(" · ")
                    append(AiOcrParser.specialLabel(candidate.specialType))
                }
                if (candidate.duplicateReason.isNotBlank()) {
                    append(" · ")
                    append(candidate.duplicateReason)
                }
            }
            binding.importCandidateNote.text = candidate.note.ifBlank { "（无备注）" }
            binding.importCandidateBadge.visibility =
                if (candidate.suspectedDuplicate) View.VISIBLE else View.GONE
            binding.importCandidateRow.text = "第 ${candidate.sourceRow} 行"
            binding.importCandidateEdit.isEnabled = canInteract
            binding.importCandidateEdit.alpha = if (canInteract) 1f else 0.5f
            binding.importCandidateEdit.setOnClickListener {
                if (canInteract) onEdit(item)
            }
        }
    }
}

private class ProblemLineAdapter(private val lines: List<String>) :
    RecyclerView.Adapter<ProblemLineAdapter.VH>() {

    class VH(val text: TextView) : RecyclerView.ViewHolder(text)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val text = TextView(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, dp(8), 0, dp(8))
            textSize = 13f
            setTextColor(ContextCompat.getColor(ctx, R.color.ink))
        }
        return VH(text)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        holder.text.text = lines[position]
    }

    override fun getItemCount(): Int = lines.size

    private fun dp(value: Int): Int =
        (value * android.content.res.Resources.getSystem().displayMetrics.density).toInt()
}
