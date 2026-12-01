package com.xiaozhangben.ledger.ui

import android.app.Dialog
import android.os.Bundle
import android.view.LayoutInflater
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.DialogFragment
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.databinding.ImportPreviewDialogBinding
import com.xiaozhangben.ledger.util.Backup
import com.xiaozhangben.ledger.util.fmtYuan
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/*
 * 导入预览：合并 / 覆盖 切换 + 改动清单（git 式 diff）。
 */
class ImportPreviewDialogFragment : DialogFragment() {

    private var _binding: ImportPreviewDialogBinding? = null
    private val binding get() = _binding!!

    private var mergePlan: Backup.Plan? = null
    private var overwritePlan: Backup.Plan? = null
    private var sourceData: JsonElement? = null
    private var balanceConflictsResolved = false
    private val useBackupBalanceAccountIds = mutableSetOf<String>()
    private var mode = "merge"

    companion object {
        private const val ARG_DATA = "data"
        private const val ARG_META = "meta"

        fun newInstance(data: JsonElement, meta: JsonObject): ImportPreviewDialogFragment =
            ImportPreviewDialogFragment().apply {
                arguments = Bundle().apply {
                    putString(ARG_DATA, data.toString())
                    putString(ARG_META, meta.toString())
                }
            }
    }

    override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
        _binding = ImportPreviewDialogBinding.inflate(LayoutInflater.from(requireContext()))
        val data = Json.parseToJsonElement(requireArguments().getString(ARG_DATA)!!)
        sourceData = data
        val meta = Json.parseToJsonElement(requireArguments().getString(ARG_META)!!).jsonObject
        mergePlan = Backup.planMerge(data)
        overwritePlan = Backup.planOverwrite(data)
        binding.metaText.text = (activity as? MainActivity)?.metaDeviceText(meta)

        binding.btnModeMerge.setOnClickListener { setMode("merge") }
        binding.btnModeOverwrite.setOnClickListener { setMode("overwrite") }
        binding.btnPreviewCancel.setOnClickListener { dismiss() }
        binding.btnPreviewConfirm.setOnClickListener { confirm() }
        setMode("merge")

        return AlertDialog.Builder(requireContext())
            .setTitle("导入预览")
            .setView(binding.root)
            .create()
    }

    private fun setMode(m: String) {
        mode = m
        val isMerge = m == "merge"
        binding.btnModeMerge.background = ContextCompat.getDrawable(
            requireContext(), if (isMerge) R.drawable.bg_chip_filled_green else R.drawable.bg_chip_outline
        )
        binding.btnModeMerge.setTextColor(
            ContextCompat.getColor(requireContext(), if (isMerge) R.color.white else R.color.ink)
        )
        binding.btnModeOverwrite.background = ContextCompat.getDrawable(
            requireContext(), if (!isMerge) R.drawable.bg_chip_filled_green else R.drawable.bg_chip_outline
        )
        binding.btnModeOverwrite.setTextColor(
            ContextCompat.getColor(requireContext(), if (!isMerge) R.color.white else R.color.ink)
        )

        val p = if (isMerge) mergePlan else overwritePlan
        val c = p!!.counts()
        binding.diffAdded.text = "🆕 将新增 ${c.added} 条"
        binding.diffUpdated.text = "🔄 将更新 ${c.updated} 条"
        binding.diffThird.text = if (isMerge) {
            "⏭ 将跳过 ${c.skipped} 条"
        } else {
            "🗑 将删除 ${c.removed} 条"
        }
        binding.diffWarn.text = when {
            isMerge && mergePlan?.accountBalanceConflicts?.isNotEmpty() == true -> {
                val total = mergePlan?.accountBalanceConflicts?.size ?: 0
                if (balanceConflictsResolved) {
                    val useBackup = mergePlan?.accountBalanceConflicts?.count {
                        it.localAccountId in useBackupBalanceAccountIds
                    } ?: 0
                    "初始金额选择：采用备份 $useBackup 项，保留本机 ${total - useBackup} 项。"
                } else {
                    "⚠️ 检测到 $total 个账户初始金额不同，确认时将逐项选择。"
                }
            }
            isMerge -> "合并模式只补新的和更新的，绝不删除任何本地数据。"
            c.removed > 0 -> "⚠️ 覆盖会永久删除本地 ${c.removed} 条记录，请谨慎操作。"
            else -> "覆盖模式以备份文件为准，适合首次迁移或本地数据不要了的情况。"
        }
        // 合并 / 覆盖 是互斥的二选一，视觉上属于「分段选择器」，
        // 应与其他分段选择器用同一套底色（bg_seg_active_green / bg_seg_inactive），
        // 而不是混用 bg_btn_primary（那是胶囊主按钮的样式）。
        binding.btnPreviewConfirm.background = ContextCompat.getDrawable(
            requireContext(),
            if (isMerge) R.drawable.bg_seg_active_green else R.drawable.bg_btn_danger
        )
    }

    private fun showBalanceConflictPicker(conflicts: List<Backup.AccountBalanceConflict>) {
        val labels = conflicts.map { conflict ->
            "${conflict.accountName}\n本机初始 ${fmtYuan(conflict.localInitial)} · " +
                "备份初始 ${fmtYuan(conflict.incomingInitial)}\n勾选＝采用备份；不勾选＝保留本机"
        }.toTypedArray()
        val checked = BooleanArray(conflicts.size) { index ->
            conflicts[index].localAccountId in useBackupBalanceAccountIds
        }
        AlertDialog.Builder(requireContext())
            .setTitle("账户初始金额不一致")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setNegativeButton("返回", null)
            .setPositiveButton("更新预览") { _, _ ->
                useBackupBalanceAccountIds.clear()
                conflicts.forEachIndexed { index, conflict ->
                    if (checked[index]) useBackupBalanceAccountIds += conflict.localAccountId
                }
                val data = sourceData ?: return@setPositiveButton
                mergePlan = Backup.planMerge(
                    data = data,
                    useBackupBalanceAccountIds = useBackupBalanceAccountIds
                )
                balanceConflictsResolved = true
                setMode("merge")
            }
            .show()
    }

    private fun confirm() {
        if (mode == "merge" && !balanceConflictsResolved) {
            val conflicts = mergePlan?.accountBalanceConflicts.orEmpty()
            if (conflicts.isNotEmpty()) {
                showBalanceConflictPicker(conflicts)
                return
            }
        }
        val plan = if (mode == "merge") mergePlan else overwritePlan
        val m = mode
        val meta = Json.parseToJsonElement(requireArguments().getString(ARG_META)!!).jsonObject
        val counts = plan!!.counts()
        dismiss()
        Thread {
            try {
                Backup.applyPlan(plan, m, meta)
                activity?.runOnUiThread {
                    (activity as? MainActivity)?.importDone(counts, m)
                }
            } catch (e: Exception) {
                activity?.runOnUiThread {
                    (activity as? MainActivity)?.importFailed(e.message ?: "未知错误")
                }
            }
        }.start()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
