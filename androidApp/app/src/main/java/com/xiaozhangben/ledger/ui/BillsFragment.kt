package com.xiaozhangben.ledger.ui

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.Transaction
import com.xiaozhangben.ledger.data.TransactionBatchEdit
import com.xiaozhangben.ledger.databinding.FilterDialogBinding
import com.xiaozhangben.ledger.databinding.FragmentBillsBinding
import com.xiaozhangben.ledger.databinding.ItemBillsFooterBinding
import com.xiaozhangben.ledger.databinding.ItemBillsHeaderBinding
import com.xiaozhangben.ledger.databinding.ItemDayHeaderBinding
import com.xiaozhangben.ledger.databinding.ItemTxBinding

/*
 * 账单页：全部流水列表（按天分组）+ 搜索 + 筛选 + 批量操作 + 同日拖动排序。
 *
 * 分页始终以 filteredTx() 的完整结果为数据源，loadedItems 只表示已渲染的流水笔数。
 * 多选和全选只改变适配器的选中状态，不重建数据、不重置分页。
 */
class BillsFragment : Fragment() {

    companion object {
        const val PAGE_SIZE = 15
    }

    private var _binding: FragmentBillsBinding? = null
    private val binding get() = _binding!!

    private lateinit var listAdapter: BillsListAdapter
    private var itemTouchHelper: ItemTouchHelper? = null

    data class Filters(
        var kind: String = "all",
        var categoryId: String = "all",
        var accountId: String = "all",
        var dateFrom: String = "",
        var dateTo: String = "",
        var q: String = "",
        var min: String = "",
        var max: String = ""
    )

    private var filters = Filters()

    /** 当前列表数据所属的账本；空串表示全局视图。全局视图同样允许多选。 */
    private var bookId: String? = null

    // ---------- 多选状态 ----------

    private var selectionMode = false
    private val selectedIds = linkedSetOf<String>()

    /**
     * 多选期间只改这两份内存暂存，不写数据库。
     * 点“完成”才统一提交；点“取消”/切页会丢弃并重建列表。
     */
    private val draftTransactions = linkedMapOf<String, Transaction>()
    private val draftDeletedIds = linkedSetOf<String>()
    /** 多选期间拖过的日期；点完成后在同一事务里保存。 */
    private val draftReorderedDates = linkedSetOf<String>()

    // ---------- 拖动状态 ----------

    /** 当前被拖动流水所属日期；只在该日期内接受 onMove。 */
    private var activeDragDate: String? = null
    private var activeDragReady = false
    private var activeDragMoved = false
    private var activeDragOriginalIds: List<String> = emptyList()

    /**
     * 正在为拖动顺序加载的日期。它与 activeDragDate 分开：用户提前松手后，
     * 已启动的顺序分页仍会完成，并提示可以重新拖动。
     */
    private var preparingDragDate: String? = null

    // ---------- 分页状态 ----------

    private var dayGroups: List<DayGroup> = emptyList()
    private var flatItems: List<Pair<Transaction, DayGroup>> = emptyList()
    private var totalItems = 0
    private var loadedItems = 0
    private var lastHeaderDate: String? = null
    private var reachEnd = false
    private var loading = false
    private var lastFailed = false
    /** 使 reload 之前已经排队的 post 失效，防止旧分页任务写入新筛选结果。 */
    private var paginationGeneration = 0L

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBillsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        listAdapter = BillsListAdapter(
            onFilterClick = { showFilterDialog() },
            onViewAllClick = {
                filters = Filters()
                listAdapter.headerBinding?.searchInput?.setText("")
                reload()
                toast("已显示全部流水")
            },
            onQueryChanged = { q ->
                filters.q = q
                reload()
            },
            onEdit = { id -> (activity as? MainActivity)?.startEditTransaction(id) },
            onDelete = { id -> confirmDelete(id) },
            onRetry = {
                lastFailed = false
                loadMore()
            },
            onLongPress = { id -> enterSelection(id) },
            onSelectionToggle = { id -> toggleSelection(id) },
            onStartDrag = { holder ->
                if (canUseDrag()) {
                    itemTouchHelper?.startDrag(holder)
                } else {
                    toast("请先清除搜索和筛选再拖动排序")
                }
            }
        )
        binding.txList.layoutManager = LinearLayoutManager(requireContext())
        binding.txList.adapter = listAdapter
        binding.txList.itemAnimator = null

        binding.btnBatchCategory.setOnClickListener { showBatchCategoryDialog() }
        binding.btnBatchAccount.setOnClickListener { showBatchAccountDialog() }
        binding.btnBatchBook.setOnClickListener { showBatchBookDialog() }
        binding.btnBatchDelete.setOnClickListener { confirmBatchDelete() }
        binding.btnSelectionCancel.setOnClickListener { cancelSelection() }
        binding.btnSelectionAll.setOnClickListener { selectAllFiltered() }
        binding.btnSelectionDone.setOnClickListener { commitSelection() }

        attachDragHelper()
        observeScroll()
        reload()
    }

    // ---------- 多选 ----------

    private fun enterSelection(id: String) {
        if (!selectionMode) selectionMode = true
        selectedIds.add(id)
        syncSelectionUi()
    }

    private fun toggleSelection(id: String) {
        if (!selectionMode) return
        if (!selectedIds.add(id)) {
            selectedIds.remove(id)
            clearDraftFor(id)
        }
        // 普通点选只刷新这一行；不会全量刷新，也不触碰 loadedItems。
        syncSelectionUi(changedId = id)
    }

    private fun cancelSelection() {
        if (!selectionMode && selectedIds.isEmpty() && draftTransactions.isEmpty() &&
            draftDeletedIds.isEmpty() && draftReorderedDates.isEmpty()
        ) return
        val hadDraft = hasDraftChanges()
        exitSelection()
        if (hadDraft) reload() else syncSelectionUi()
    }

    private fun exitSelection() {
        if (!selectionMode && selectedIds.isEmpty() && draftTransactions.isEmpty() &&
            draftDeletedIds.isEmpty() && draftReorderedDates.isEmpty()
        ) return
        selectionMode = false
        selectedIds.clear()
        draftTransactions.clear()
        draftDeletedIds.clear()
        draftReorderedDates.clear()
        syncSelectionUi()
    }

    private fun selectAllFiltered() {
        if (!selectionMode) return
        selectedIds.clear()
        selectedIds.addAll(filteredTx().map { it.id })
        // 全选针对当前 filteredTx 全量 id，但不调用 reload，也不修改任何分页字段。
        syncSelectionUi()
    }

    private fun syncSelectionUi(changedId: String? = null) {
        if (_binding == null || !::listAdapter.isInitialized) return
        binding.selectionTopBar.visibility = if (selectionMode) View.VISIBLE else View.GONE
        val pending = draftChangeCount()
        binding.tvSelectionCount.text = if (pending > 0) {
            "已选 ${selectedIds.size} · 待保存 $pending"
        } else {
            "已选 ${selectedIds.size}"
        }
        binding.batchBar.visibility = if (selectionMode) View.VISIBLE else View.GONE
        listAdapter.setDraftState(draftTransactions, draftDeletedIds)
        listAdapter.setSelectionState(selectionMode, selectedIds, changedId)
    }

    private fun hasDraftChanges(): Boolean =
        draftTransactions.isNotEmpty() || draftDeletedIds.isNotEmpty() ||
            draftReorderedDates.isNotEmpty()

    private fun draftChangeCount(): Int =
        (draftTransactions.keys + draftDeletedIds).size + draftReorderedDates.size

    private fun clearDraftFor(id: String) {
        draftTransactions.remove(id)
        draftDeletedIds.remove(id)
    }

    private fun editableSelectedIds(): List<String> =
        selectedIds.filterNot { it in draftDeletedIds }

    private fun selectedTransactions(): List<Transaction> {
        val byId = Ledger.transactions.associateBy { it.id }
        return editableSelectedIds().mapNotNull { byId[it] }
    }

    /** 在内存中修改选中流水；数据库只在“完成”时写一次。 */
    private fun stageSelected(
        actionName: String,
        transform: (Transaction) -> Transaction
    ) {
        val ids = editableSelectedIds()
        if (ids.isEmpty()) {
            toast("请先选择账单")
            return
        }
        val byId = Ledger.transactions.associateBy { it.id }
        var changed = 0
        for (id in ids) {
            val current = draftTransactions[id] ?: byId[id] ?: continue
            val next = transform(current)
            if (next != current) {
                draftTransactions[id] = next
                changed++
            }
        }
        if (changed == 0) {
            toast("所选账单没有变化")
            return
        }
        syncSelectionUi()
        toast("已暂存$actionName $changed 笔，点「完成」保存")
    }

    // ---------- 触底分页 ----------

    private fun observeScroll() {
        binding.txList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                maybeLoadMore()
            }
        })
        binding.txList.post { maybeLoadMore() }
    }

    private fun maybeLoadMore() {
        if (loading || reachEnd || lastFailed) return
        val lm = binding.txList.layoutManager as? LinearLayoutManager ?: return
        if (loadedItems == 0) {
            loadMore()
            return
        }
        val lastRowPos = listAdapter.itemCount - 2
        if (lastRowPos <= 0) {
            loadMore()
            return
        }
        if (lm.findLastVisibleItemPosition() >= lastRowPos) loadMore()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden && isAdded) reload()
    }

    fun refresh() {
        reload()
    }

    /** 从头加载第一页。多选本身绝不会走这里。 */
    private fun reload() {
        if (::listAdapter.isInitialized && selectionMode) exitSelection()
        resetActiveDrag()
        preparingDragDate = null
        paginationGeneration++

        bookId = Ledger.currentBookId
        rebuildFilteredData()
        loadedItems = 0
        lastHeaderDate = null
        reachEnd = false
        lastFailed = false
        loading = false
        listAdapter.reset()
        loadMore()
    }

    private fun rebuildFilteredData() {
        dayGroups = buildDayGroups()
        flatItems = dayGroups.flatMap { g -> g.items.map { it to g } }
        totalItems = flatItems.size
    }

    /** 加载下一批；每次完成后由 afterPageLoad 驱动拖动态的顺序加载。 */
    private fun loadMore() {
        if (loading || reachEnd) return
        loading = true
        val generation = paginationGeneration

        binding.txList.post {
            if (generation != paginationGeneration) return@post
            if (!isAdded || _binding == null) {
                loading = false
                return@post
            }
            try {
                if (totalItems == 0) {
                    listAdapter.setRows(emptyList())
                    reachEnd = true
                    loading = false
                    listAdapter.setFooter(FooterState.EMPTY)
                    afterPageLoad()
                    return@post
                }

                val take = minOf(PAGE_SIZE, totalItems - loadedItems)
                val isFirst = loadedItems == 0
                val (rows, newHeaderDate) = sliceRows(
                    loadedItems, take, if (isFirst) null else lastHeaderDate
                )

                loadedItems += take
                lastHeaderDate = newHeaderDate
                if (isFirst) listAdapter.setRows(rows) else listAdapter.appendRows(rows)

                reachEnd = loadedItems >= totalItems
                loading = false
                lastFailed = false
                listAdapter.setFooter(if (reachEnd) FooterState.NO_MORE else FooterState.IDLE)

                // 每个成功页都让 loadedItems 严格增加，或把 reachEnd 置真，因此不会死循环。
                afterPageLoad()
                if (!reachEnd) binding.txList.post { fillIfNotScrollable() }
            } catch (e: Exception) {
                loading = false
                lastFailed = true
                listAdapter.setFooter(FooterState.ERROR, e.message)
                afterPageLoad()
            }
        }
    }

    private fun fillIfNotScrollable() {
        if (loading || reachEnd || lastFailed) return
        val rv = binding.txList
        if (!rv.canScrollVertically(1) && loadedItems < totalItems) loadMore()
    }

    // ---------- 同日拖动 ----------

    private fun canUseDrag(): Boolean = filters == Filters()

    private fun attachDragHelper() {
        val callback = object : ItemTouchHelper.Callback() {
            override fun getMovementFlags(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                if (!canUseDrag() || viewHolder !is BillsListAdapter.ItemHolder) return 0
                return makeMovementFlags(ItemTouchHelper.UP or ItemTouchHelper.DOWN, 0)
            }

            override fun isLongPressDragEnabled(): Boolean = false
            override fun isItemViewSwipeEnabled(): Boolean = false
            override fun onSwiped(viewHolder: RecyclerView.ViewHolder, direction: Int) = Unit

            override fun onSelectedChanged(
                viewHolder: RecyclerView.ViewHolder?,
                actionState: Int
            ) {
                super.onSelectedChanged(viewHolder, actionState)
                if (actionState != ItemTouchHelper.ACTION_STATE_DRAG) return
                val position = viewHolder?.bindingAdapterPosition ?: RecyclerView.NO_POSITION
                val tx = listAdapter.transactionAt(position) ?: return
                beginDrag(tx)
            }

            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean {
                if (!canUseDrag() || !activeDragReady) return false
                val from = viewHolder.bindingAdapterPosition
                val to = target.bindingAdapterPosition
                if (from == RecyclerView.NO_POSITION || to == RecyclerView.NO_POSITION) return false
                val fromTx = listAdapter.transactionAt(from) ?: return false
                val toTx = listAdapter.transactionAt(to) ?: return false
                // 日期头不是可拖目标，跨天也绝不改变 rows。
                if (fromTx.date != activeDragDate || toTx.date != fromTx.date) return false
                val moved = listAdapter.moveItem(from, to)
                if (moved) activeDragMoved = true
                return moved
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                super.clearView(recyclerView, viewHolder)
                val date = activeDragDate
                val originalIds = activeDragOriginalIds
                if (date != null && activeDragReady && activeDragMoved) {
                    val orderedIds = listAdapter.orderedIdsForDate(date)
                    val expectedIds = dayGroups.firstOrNull { it.date == date }
                        ?.items?.map { it.id }.orEmpty()
                    // 只有当天分页记录已全部进入适配器，才提交完整顺序。
                    if (orderedIds.size == expectedIds.size &&
                        orderedIds.toSet() == expectedIds.toSet()
                    ) {
                        if (selectionMode) {
                            // 多选会话中只暂存排序，点“完成”才写库。
                            draftReorderedDates.add(date)
                            syncSelectionUi()
                            toast("排序修改已暂存，点「完成」保存")
                        } else {
                            val saved = try {
                                Ledger.reorderTransactions(orderedIds)
                                true
                            } catch (_: Exception) {
                                listAdapter.restoreDateOrder(date, originalIds)
                                toast("操作失败，数据未改动")
                                false
                            }
                            if (saved) {
                                // 保留当前页数和滚动位置；后续分页从新的 flatItems 接着切。
                                syncPaginationAfterReorder()
                            }
                        }
                    } else {
                        listAdapter.restoreDateOrder(date, originalIds)
                        toast("当天记录尚未加载完整，请重新拖动")
                    }
                }
                resetActiveDrag()
            }
        }
        itemTouchHelper = ItemTouchHelper(callback).also { it.attachToRecyclerView(binding.txList) }
    }

    private fun beginDrag(tx: Transaction) {
        activeDragDate = tx.date
        activeDragMoved = false
        activeDragOriginalIds = dayGroups.firstOrNull { it.date == tx.date }
            ?.items?.map { it.id }.orEmpty()
        activeDragReady = isDayFullyLoaded(tx.date)
        if (!activeDragReady) prepareDayForDrag(tx.date)
    }

    private fun resetActiveDrag() {
        activeDragDate = null
        activeDragReady = false
        activeDragMoved = false
        activeDragOriginalIds = emptyList()
    }

    private fun isDayFullyLoaded(date: String): Boolean {
        if (dayGroups.none { it.date == date }) return false
        val lastIndex = flatItems.indexOfLast { it.first.date == date }
        return lastIndex >= 0 && lastIndex < loadedItems
    }

    private fun prepareDayForDrag(date: String) {
        preparingDragDate = date
        activeDragReady = false
        toast("正在加载当天全部记录，完成后可继续拖动")
        when {
            lastFailed -> toast("请点击底部重试，加载完整后再排序")
            reachEnd -> afterPageLoad()
            !loading -> loadMore()
            // 普通触底加载正在进行时无需另起任务；它结束后会调用 afterPageLoad。
        }
    }

    /** 每次分页结束只推进一次下一页，避免并发 post 或 while 循环。 */
    private fun afterPageLoad() {
        val date = preparingDragDate ?: return
        when {
            isDayFullyLoaded(date) -> {
                preparingDragDate = null
                if (activeDragDate == date) activeDragReady = true
                toast("当天记录已全部加载，可继续或重新拖动")
            }
            lastFailed -> toast("加载失败，请点击底部重试后再排序")
            reachEnd -> {
                preparingDragDate = null
                if (activeDragDate == date) activeDragReady = false
                toast("未能加载当天全部记录，请刷新后重试")
            }
            !loading -> loadMore()
        }
    }

    private fun syncPaginationAfterReorder() {
        val retainedLoaded = loadedItems
        rebuildFilteredData()
        loadedItems = retainedLoaded.coerceAtMost(totalItems)
        lastHeaderDate = flatItems.getOrNull(loadedItems - 1)?.second?.date
        reachEnd = loadedItems >= totalItems
        lastFailed = false
    }

    // ---------- 数据构建 ----------

    private fun filteredTx(): List<Transaction> {
        val f = filters
        val minCents = f.min.toDoubleOrNull()?.let { Math.round(it * 100) } ?: Long.MIN_VALUE
        val maxCents = f.max.toDoubleOrNull()?.let { Math.round(it * 100) } ?: Long.MAX_VALUE
        return Ledger.visibleTransactions
            .filter { t ->
                if (f.kind != "all" && t.kind != f.kind) return@filter false
                if (f.categoryId != "all" && t.categoryId != f.categoryId) return@filter false
                if (f.accountId != "all" &&
                    t.fromAccountId != f.accountId &&
                    t.toAccountId != f.accountId
                ) return@filter false
                if (f.dateFrom.isNotEmpty() && t.date < f.dateFrom) return@filter false
                if (f.dateTo.isNotEmpty() && t.date > f.dateTo) return@filter false
                if (t.amount < minCents || t.amount > maxCents) return@filter false
                if (f.q.isNotEmpty()) {
                    val cat = Ledger.categoryById(t.categoryId)
                    val hay = t.note + (cat?.name ?: "")
                    if (!hay.contains(f.q)) return@filter false
                }
                true
            }
            .sortedWith(
                compareByDescending<Transaction> { it.date }
                    .thenBy { if (it.sort == 0) Int.MAX_VALUE else it.sort }
                    .thenByDescending { it.createdAt }
                    .thenBy { it.id }
            )
    }

    private data class DayGroup(
        val date: String,
        val dayInc: Long,
        val dayExp: Long,
        val items: List<Transaction>
    )

    private fun buildDayGroups(): List<DayGroup> {
        val list = filteredTx()
        if (list.isEmpty()) return emptyList()
        val groups = LinkedHashMap<String, MutableList<Transaction>>()
        for (t in list) groups.getOrPut(t.date) { mutableListOf() }.add(t)
        return groups.map { (date, items) ->
            DayGroup(
                date = date,
                dayInc = items.filter { it.kind == "income" }.sumOf { it.amount },
                dayExp = items.filter { it.kind == "expense" }.sumOf { it.amount },
                items = items
            )
        }
    }

    private fun sliceRows(
        fromIndex: Int,
        limit: Int,
        lastHeaderDate: String?
    ): Pair<List<TxAdapter.Row>, String?> {
        val out = mutableListOf<TxAdapter.Row>()
        var headerDate = lastHeaderDate
        val flat = flatItems
        val end = minOf(fromIndex + limit, flat.size)
        for (i in fromIndex until end) {
            val (item, group) = flat[i]
            if (headerDate != group.date) {
                out.add(TxAdapter.Row.Header(group.date, group.dayInc, group.dayExp))
                headerDate = group.date
            }
            out.add(TxAdapter.Row.Item(item))
        }
        return out to headerDate
    }

    // ---------- 页脚与列表适配器 ----------

    enum class FooterState { IDLE, LOADING, NO_MORE, ERROR, EMPTY }

    private class BillsListAdapter(
        private val onFilterClick: () -> Unit,
        private val onViewAllClick: () -> Unit,
        private val onQueryChanged: (String) -> Unit,
        private val onEdit: (String) -> Unit,
        private val onDelete: (String) -> Unit,
        private val onRetry: () -> Unit,
        private val onLongPress: (String) -> Unit,
        private val onSelectionToggle: (String) -> Unit,
        private val onStartDrag: (RecyclerView.ViewHolder) -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private val rowAdapter = TxAdapter(onEdit = onEdit, onDelete = onDelete)
        private var rows: List<TxAdapter.Row> = emptyList()
        private var footer: FooterState = FooterState.IDLE
        private var errorMsg: String? = null
        private var selectionActive = false
        private var selectionIds: Set<String> = emptySet()
        private var draftUpdates: Map<String, Transaction> = emptyMap()
        private var draftDeletedIds: Set<String> = emptySet()

        var headerBinding: ItemBillsHeaderBinding? = null
            private set

        fun reset() {
            rows = emptyList()
            footer = FooterState.IDLE
            notifyDataSetChanged()
        }

        fun setRows(list: List<TxAdapter.Row>) {
            rows = list.map(::applyDraftRow)
            notifyDataSetChanged()
        }

        fun appendRows(more: List<TxAdapter.Row>) {
            if (more.isEmpty()) return
            val start = 1 + rows.size
            rows = rows + more.map(::applyDraftRow)
            notifyItemRangeInserted(start, more.size)
        }

        private fun applyDraftRow(row: TxAdapter.Row): TxAdapter.Row {
            if (row !is TxAdapter.Row.Item) return row
            val updated = draftUpdates[row.tx.id] ?: return row
            return TxAdapter.Row.Item(updated)
        }

        /** 用内存暂存替换已显示的流水，并标记待删除；不触发数据库操作。 */
        fun setDraftState(
            updates: Map<String, Transaction>,
            deletedIds: Set<String>
        ) {
            draftUpdates = updates.toMap()
            draftDeletedIds = deletedIds.toSet()
            rows = rows.map(::applyDraftRow)
            rows.forEachIndexed { index, row ->
                if (row is TxAdapter.Row.Item) notifyItemChanged(index + 1)
            }
        }

        fun transactionAt(adapterPosition: Int): Transaction? {
            if (adapterPosition == RecyclerView.NO_POSITION) return null
            return (rows.getOrNull(adapterPosition - 1) as? TxAdapter.Row.Item)?.tx
        }

        /** onMove 的唯一列表变更入口：只交换 rows 并 notifyItemMoved。 */
        fun moveItem(fromAdapter: Int, toAdapter: Int): Boolean {
            val from = fromAdapter - 1
            val to = toAdapter - 1
            val fromRow = rows.getOrNull(from) as? TxAdapter.Row.Item ?: return false
            val toRow = rows.getOrNull(to) as? TxAdapter.Row.Item ?: return false
            if (fromRow.tx.date != toRow.tx.date || from == to) return false
            val mutable = rows.toMutableList()
            mutable.add(to, mutable.removeAt(from))
            rows = mutable
            notifyItemMoved(fromAdapter, toAdapter)
            return true
        }

        fun orderedIdsForDate(date: String): List<String> = rows.mapNotNull {
            (it as? TxAdapter.Row.Item)?.tx?.takeIf { tx -> tx.date == date }?.id
        }

        /** 数据层拒绝排序时恢复拖动前顺序，但保留分页计数。 */
        fun restoreDateOrder(date: String, idsInOrder: List<String>) {
            val indexes = rows.withIndex().filter {
                (it.value as? TxAdapter.Row.Item)?.tx?.date == date
            }.map { it.index }
            val byId = rows.mapNotNull {
                (it as? TxAdapter.Row.Item)?.tx?.takeIf { tx -> tx.date == date }
            }.associateBy { it.id }
            if (indexes.size != idsInOrder.size || !byId.keys.containsAll(idsInOrder)) return
            val restored = rows.toMutableList()
            indexes.forEachIndexed { i, rowIndex ->
                restored[rowIndex] = TxAdapter.Row.Item(byId.getValue(idsInOrder[i]))
            }
            rows = restored
            indexes.forEach { rowIndex -> notifyItemChanged(rowIndex + 1) }
        }

        fun setSelectionState(active: Boolean, ids: Set<String>, changedId: String? = null) {
            val modeChanged = selectionActive != active
            selectionActive = active
            selectionIds = ids.toSet()

            if (!modeChanged && changedId != null) {
                val index = rows.indexOfFirst {
                    (it as? TxAdapter.Row.Item)?.tx?.id == changedId
                }
                if (index >= 0) notifyItemChanged(index + 1)
            } else {
                // 进入/退出多选和全选也只逐行局部刷新，不调用 notifyDataSetChanged。
                rows.forEachIndexed { index, row ->
                    if (row is TxAdapter.Row.Item) notifyItemChanged(index + 1)
                }
            }
        }

        fun setFooter(state: FooterState, msg: String? = null) {
            val old = footer
            footer = state
            errorMsg = msg
            val idx = itemCount - 1
            if (idx >= 1 && old != state) notifyItemChanged(idx)
            headerBinding?.let { updateEmpty(it) }
        }

        private fun updateEmpty(b: ItemBillsHeaderBinding) {
            b.tvEmpty.visibility = if (footer == FooterState.EMPTY) View.VISIBLE else View.GONE
        }

        override fun getItemCount(): Int = 1 + rows.size + 1

        override fun getItemViewType(position: Int): Int {
            if (position == 0) return TYPE_HEADER
            if (position == itemCount - 1) return TYPE_FOOTER
            return when (rows.getOrNull(position - 1)) {
                is TxAdapter.Row.Header -> TYPE_DAY_HEADER
                is TxAdapter.Row.Item -> TYPE_ITEM
                else -> TYPE_ITEM
            }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            val inflater = LayoutInflater.from(parent.context)
            return when (viewType) {
                TYPE_HEADER -> {
                    val b = ItemBillsHeaderBinding.inflate(inflater, parent, false)
                    headerBinding = b
                    bindHeader(b)
                    HeaderHolder(b)
                }
                TYPE_FOOTER -> FooterHolder(
                    ItemBillsFooterBinding.inflate(inflater, parent, false)
                )
                TYPE_DAY_HEADER -> DayHeaderHolder(
                    ItemDayHeaderBinding.inflate(inflater, parent, false)
                )
                else -> ItemHolder(ItemTxBinding.inflate(inflater, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            val row = rows.getOrNull(position - 1)
            when (holder) {
                is HeaderHolder -> Unit
                is FooterHolder -> bindFooter(holder.binding)
                is DayHeaderHolder -> rowAdapter.bindHeaderView(
                    holder.binding, row as? TxAdapter.Row.Header
                )
                is ItemHolder -> {
                    val item = row as? TxAdapter.Row.Item ?: return
                    clearItemHolder(holder.binding)
                    rowAdapter.bindItemView(
                        holder.binding,
                        item.tx,
                        pendingDeleted = draftDeletedIds.contains(item.tx.id)
                    )
                    bindItemInteraction(holder, holder.binding, item.tx)
                }
            }
        }

        private fun clearItemHolder(b: ItemTxBinding) {
            b.txIcon.text = ""
            b.txIcon.background = null
            b.txIcon.setOnLongClickListener(null)
            b.txTitle.text = ""
            b.txSub.text = ""
            b.txSub.visibility = View.GONE
            b.txAmount.text = ""
            b.txCheck.text = ""
            b.txCheck.visibility = View.GONE
            b.txCheck.background = null
            b.btnTxEdit.visibility = View.VISIBLE
            b.btnTxDelete.visibility = View.VISIBLE
            b.root.background = ContextCompat.getDrawable(b.root.context, R.drawable.bg_card)
            b.root.alpha = 1f
        }

        private fun bindItemInteraction(
            holder: ItemHolder,
            b: ItemTxBinding,
            tx: Transaction
        ) {
            val selected = selectionActive && selectionIds.contains(tx.id)
            b.txCheck.visibility = if (selectionActive) View.VISIBLE else View.GONE
            b.btnTxEdit.visibility = if (selectionActive) View.GONE else View.VISIBLE
            b.btnTxDelete.visibility = if (selectionActive) View.GONE else View.VISIBLE
            b.txCheck.text = if (selected) "✓" else ""
            b.txCheck.setTextColor(
                ContextCompat.getColor(
                    b.root.context, if (selected) R.color.white else R.color.muted
                )
            )
            b.txCheck.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(
                    ContextCompat.getColor(
                        b.root.context, if (selected) R.color.primary else R.color.chip_bg
                    )
                )
                if (!selected) {
                    val density = b.root.resources.displayMetrics.density
                    setStroke((density + 0.5f).toInt(), ContextCompat.getColor(b.root.context, R.color.muted_light))
                }
            }
            if (selected) {
                val density = b.root.resources.displayMetrics.density
                b.root.background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = 16f * density
                    setColor(ContextCompat.getColor(b.root.context, R.color.primary_bg))
                    setStroke(
                        (density + 0.5f).toInt(),
                        ContextCompat.getColor(b.root.context, R.color.primary)
                    )
                }
            }

            b.root.setOnClickListener {
                if (selectionActive) onSelectionToggle(tx.id) else onEdit(tx.id)
            }
            b.root.setOnLongClickListener {
                if (!selectionActive) onLongPress(tx.id)
                // 长按整行：新建态先进入多选，随后可直接开始同日拖动；
                // 已处于多选时则直接拖动，点击仍只负责勾选。
                onStartDrag(holder)
                true
            }
            // 分类图标始终是独立排序把手，不和非多选的整行长按冲突。
            b.txIcon.setOnLongClickListener {
                onStartDrag(holder)
                true
            }
            if (selectionActive) {
                b.btnTxEdit.setOnClickListener(null)
                b.btnTxDelete.setOnClickListener(null)
            }
        }

        private fun bindHeader(b: ItemBillsHeaderBinding) {
            b.btnFilter.setOnClickListener { onFilterClick() }
            b.btnViewAll.setOnClickListener { onViewAllClick() }
            b.searchInput.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, c: Int, d: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    onQueryChanged(s?.toString()?.trim() ?: "")
                }
            })
            updateEmpty(b)
        }

        private fun bindFooter(b: ItemBillsFooterBinding) {
            b.loadingRoot.visibility = if (footer == FooterState.LOADING) View.VISIBLE else View.GONE
            b.endText.visibility = if (footer == FooterState.NO_MORE) View.VISIBLE else View.GONE
            b.errorRoot.visibility = if (footer == FooterState.ERROR) View.VISIBLE else View.GONE
            b.errorText.text = if (errorMsg.isNullOrBlank()) "加载失败" else "加载失败：$errorMsg"
            b.btnRetry.setOnClickListener { onRetry() }
        }

        class HeaderHolder(val binding: ItemBillsHeaderBinding) : RecyclerView.ViewHolder(binding.root)
        class FooterHolder(val binding: ItemBillsFooterBinding) : RecyclerView.ViewHolder(binding.root)
        class ItemHolder(val binding: ItemTxBinding) : RecyclerView.ViewHolder(binding.root)
        class DayHeaderHolder(val binding: ItemDayHeaderBinding) : RecyclerView.ViewHolder(binding.root)

        companion object {
            const val TYPE_HEADER = 10
            const val TYPE_FOOTER = 11
            const val TYPE_DAY_HEADER = 12
            const val TYPE_ITEM = 13
        }
    }

    // ---------- 删除与批量操作 ----------

    private fun confirmDelete(id: String) {
        AlertDialog.Builder(requireContext())
            .setTitle("删除这笔记录？")
            .setMessage("删除后无法恢复（可在「备份」页从自动备份恢复）。")
            .setNegativeButton("取消", null)
            .setPositiveButton("确认删除") { _, _ ->
                try {
                    Ledger.deleteTransaction(id)
                } catch (_: Exception) {
                    toast("操作失败，数据未改动")
                    return@setPositiveButton
                }
                reload()
            }
            .show()
    }

    private fun selectedKindsOrEmpty(): Set<String>? {
        if (selectedIds.isEmpty()) {
            toast("请先选择账单")
            return null
        }
        val selected = selectedTransactions()
        if (selected.isEmpty()) {
            toast("所选账单都标记为待删除，请先取消删除")
            return null
        }
        if (selected.size != editableSelectedIds().size) {
            toast("所选账单已变化，请刷新后重试")
            return null
        }
        return selected.map { it.kind }.toSet()
    }

    private fun showBatchCategoryDialog() {
        val kinds = selectedKindsOrEmpty() ?: return
        if ("transfer" in kinds) {
            toast("转账没有分类，请只选择支出或收入")
            return
        }
        if (kinds.size != 1 || kinds.single() !in setOf("expense", "income")) {
            toast("所选账单包含收入和支出，请分开操作")
            return
        }
        val kind = kinds.single()
        val categories = Ledger.sortedCategories(kind)
        if (categories.isEmpty()) {
            toast("没有可用分类")
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle(if (kind == "expense") "选择支出分类" else "选择收入分类")
            .setItems(categories.map { "${it.icon} ${it.name}" }.toTypedArray()) { _, which ->
                val categoryId = categories[which].id
                stageSelected("修改分类") { it.copy(categoryId = categoryId) }
            }
            .show()
    }

    private fun showBatchAccountDialog() {
        val kinds = selectedKindsOrEmpty() ?: return
        if (kinds.size != 1) {
            toast("支出、收入、转账请分开修改账户")
            return
        }
        val accounts = Ledger.accounts
        if (accounts.isEmpty()) {
            toast("没有可用账户")
            return
        }
        when (kinds.single()) {
            "expense" -> chooseSingleAccount(
                "选择支出账户（转出）", accounts
            ) { accountId ->
                stageSelected("修改账户") {
                    it.copy(fromAccountId = accountId, toAccountId = "")
                }
            }
            "income" -> chooseSingleAccount(
                "选择收入账户（转入）", accounts
            ) { accountId ->
                stageSelected("修改账户") {
                    it.copy(fromAccountId = accountId, toAccountId = accountId)
                }
            }
            "transfer" -> {
                if (accounts.size < 2) {
                    toast("转账需要两个不同账户")
                    return
                }
                chooseSingleAccount("选择转出账户", accounts) { fromId ->
                    val targets = accounts.filter { it.id != fromId }
                    chooseSingleAccount("选择转入账户", targets) { toId ->
                        if (fromId == toId) {
                            toast("转出和转入账户必须不同")
                        } else {
                            stageSelected("修改账户") {
                                it.copy(fromAccountId = fromId, toAccountId = toId)
                            }
                        }
                    }
                }
            }
            else -> toast("支出、收入、转账请分开修改账户")
        }
    }

    private fun chooseSingleAccount(
        title: String,
        accounts: List<com.xiaozhangben.ledger.data.Account>,
        onChosen: (String) -> Unit
    ) {
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setItems(accounts.map { it.name }.toTypedArray()) { _, which ->
                onChosen(accounts[which].id)
            }
            .show()
    }

    private fun showBatchBookDialog() {
        val ids = editableSelectedIds()
        if (ids.isEmpty()) {
            toast("请先选择账单")
            return
        }
        // Ledger.books 全是真实账本；全局视图只是筛选状态，不是可迁移目标。
        val books = Ledger.books
        if (books.isEmpty()) {
            toast("没有可迁移的目标账本")
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle("迁移到账本")
            .setItems(books.map { it.name }.toTypedArray()) { _, which ->
                val targetId = books[which].id
                stageSelected("修改账本") { it.copy(ledgerId = targetId) }
            }
            .show()
    }

    private fun confirmBatchDelete() {
        val ids = editableSelectedIds()
        if (ids.isEmpty()) {
            toast("请先选择账单")
            return
        }
        AlertDialog.Builder(requireContext())
            .setTitle("标记删除已选的 ${ids.size} 笔记录？")
            .setMessage("现在只暂存删除；点「完成」后才会真正写入数据库并删除，点「取消」可全部恢复。")
            .setNegativeButton("取消", null)
            .setPositiveButton("暂存删除") { _, _ ->
                ids.forEach {
                    draftDeletedIds.add(it)
                    draftTransactions.remove(it)
                }
                syncSelectionUi()
                toast("已暂存删除 ${ids.size} 笔，点「完成」保存")
            }
            .show()
    }

    /** 只有点“完成”才把内存暂存一次性写入；失败时保留暂存供修改或取消。 */
    private fun commitSelection() {
        if (!selectionMode) return
        if (!hasDraftChanges()) {
            exitSelection()
            return
        }
        val originals = Ledger.transactions.associateBy { it.id }
        val patches = linkedMapOf<String, TransactionBatchEdit>()
        for ((id, working) in draftTransactions) {
            if (id in draftDeletedIds) continue
            val old = originals[id] ?: continue
            if (working.categoryId != old.categoryId ||
                working.fromAccountId != old.fromAccountId ||
                working.toAccountId != old.toAccountId ||
                working.ledgerId != old.ledgerId
            ) {
                patches[id] = TransactionBatchEdit(
                    categoryId = working.categoryId,
                    fromAccountId = working.fromAccountId,
                    toAccountId = working.toAccountId,
                    ledgerId = working.ledgerId
                )
            }
        }
        val deleted = draftDeletedIds.toSet()
        val orderByDate = linkedMapOf<String, List<String>>()
        for (date in draftReorderedDates) {
            val ids = listAdapter.orderedIdsForDate(date)
            if (ids.isNotEmpty()) orderByDate[date] = ids
        }
        val total = patches.size + deleted.size + orderByDate.size
        if (total == 0) {
            exitSelection()
            return
        }
        try {
            val changed = Ledger.applyTransactionEdits(patches, deleted, orderByDate)
            if (changed != total) throw IllegalStateException("部分修改未写入")
        } catch (_: Exception) {
            toast("保存失败，修改尚未生效，可重试或取消")
            return
        }
        exitSelection()
        reload()
        val message = buildString {
            if (patches.isNotEmpty()) append("已保存 ${patches.size} 笔修改")
            if (deleted.isNotEmpty()) {
                if (isNotEmpty()) append("，")
                append("已删除 ${deleted.size} 笔")
            }
            if (orderByDate.isNotEmpty()) {
                if (isNotEmpty()) append("，")
                append("已保存 ${orderByDate.size} 天排序")
            }
        }
        toast(message.ifEmpty { "已保存" })
    }

    // ---------- 筛选 ----------

    private fun showFilterDialog() {
        val b = FilterDialogBinding.inflate(layoutInflater)

        val kinds = listOf(
            "all" to "全部类型",
            "expense" to "支出",
            "income" to "收入",
            "transfer" to "转账"
        )
        b.fKind.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, kinds.map { it.second }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.fKind.setSelection(kinds.indexOfFirst { it.first == filters.kind }.coerceAtLeast(0))

        val cats = listOf("all" to "全部分类") +
            Ledger.sortedCategories("expense").map { it.id to it.name } +
            Ledger.sortedCategories("income").map { it.id to it.name }
        b.fCat.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, cats.map { it.second }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.fCat.setSelection(cats.indexOfFirst { it.first == filters.categoryId }.coerceAtLeast(0))

        val accs = listOf("all" to "全部账户") + Ledger.accounts.map { it.id to it.name }
        b.fAcc.adapter = ArrayAdapter(
            requireContext(), android.R.layout.simple_spinner_item, accs.map { it.second }
        ).apply { setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item) }
        b.fAcc.setSelection(accs.indexOfFirst { it.first == filters.accountId }.coerceAtLeast(0))

        b.fFrom.setText(filters.dateFrom)
        b.fTo.setText(filters.dateTo)
        b.fMin.setText(filters.min)
        b.fMax.setText(filters.max)

        val dialog = AlertDialog.Builder(requireContext()).setView(b.root).create()
        b.btnFilterApply.setOnClickListener {
            filters.kind = kinds[b.fKind.selectedItemPosition].first
            filters.categoryId = cats[b.fCat.selectedItemPosition].first
            filters.accountId = accs[b.fAcc.selectedItemPosition].first
            filters.dateFrom = b.fFrom.text.toString().trim()
            filters.dateTo = b.fTo.text.toString().trim()
            filters.min = b.fMin.text.toString().trim()
            filters.max = b.fMax.text.toString().trim()
            dialog.dismiss()
            reload()
        }
        b.btnFilterReset.setOnClickListener {
            filters = Filters()
            listAdapter.headerBinding?.searchInput?.setText("")
            dialog.dismiss()
            reload()
        }
        dialog.show()
    }

    private fun toast(message: String) {
        if (isAdded) Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        itemTouchHelper = null
        preparingDragDate = null
        resetActiveDrag()
        selectionMode = false
        selectedIds.clear()
        super.onDestroyView()
        _binding = null
    }
}
