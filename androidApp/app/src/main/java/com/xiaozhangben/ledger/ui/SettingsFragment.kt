package com.xiaozhangben.ledger.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.databinding.FragmentSettingsBinding
import com.xiaozhangben.ledger.util.AppVersion
import com.xiaozhangben.ledger.util.UpdateCenter
import com.xiaozhangben.ledger.util.UpdateCheckSnapshot

/** 设置入口；本批只接入已经存在的账本、账户、备份和帮助能力。 */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!
    private val updateListener: (UpdateCheckSnapshot) -> Unit = { snapshot ->
        if (_binding != null) refreshUpdateSummary(snapshot)
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSettingsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.rowBooks.setOnClickListener {
            (activity as? MainActivity)?.openBooks()
        }
        binding.rowAccounts.setOnClickListener {
            (activity as? MainActivity)?.openAccounts()
        }
        binding.rowBackup.setOnClickListener {
            (activity as? MainActivity)?.openBackup()
        }
        binding.rowHelp.setOnClickListener {
            (activity as? MainActivity)?.openHelpPage()
        }
        binding.rowAbout.setOnClickListener {
            (activity as? MainActivity)?.openAboutPage()
        }
        binding.rowBudget.setOnClickListener {
            (activity as? MainActivity)?.openBudget()
        }
        binding.rowAddDefault.setOnClickListener { showAddDefaultPicker() }
        binding.rowRecurring.setOnClickListener {
            (activity as? MainActivity)?.openRecurringRules()
        }
        binding.rowImport.setOnClickListener {
            (activity as? MainActivity)?.startBillImport()
        }
        binding.rowAi.setOnClickListener {
            (activity as? MainActivity)?.openAiSettings()
        }
        binding.rowUpdate.setOnClickListener {
            (activity as? MainActivity)?.openUpdatePage()
        }

        refresh()
        UpdateCenter.addListener(updateListener)
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) refresh()
    }

    /** 可由 MainActivity 或账本管理弹窗调用；视图尚未创建或已经销毁时安全忽略。 */
    public fun refresh() {
        val b = _binding ?: return
        b.booksSummary.text = "${Ledger.books.size} 个账本"
        b.accountsSummary.text = "${Ledger.accounts.size} 个账户"
        b.addDefaultSummary.text =
            AddEntryPreference.label(AddEntryPreference.load()) + " · 长按「＋」可临时选择"
        val rules = Ledger.getRecurringRules()
        val enabled = rules.count { it.enabled }
        b.recurringSummary.text = "${rules.size} 条规则 · 已启用 $enabled 条"
        refreshUpdateSummary(UpdateCenter.snapshot())
    }

    private fun refreshUpdateSummary(snapshot: UpdateCheckSnapshot) {
        val b = _binding ?: return
        val ctx = context ?: return
        val current = AppVersion.read(ctx).versionName
        val good = snapshot.lastGood
        val state = when {
            snapshot.checking -> "正在检查…"
            good != null && good.isNewVersion -> "发现 ${good.manifest?.versionName.orEmpty()}"
            good != null -> "已是最新"
            snapshot.lastAttempt?.isFailure == true -> "检查失败"
            else -> "冷启动自动检查"
        }
        b.updateSummary.text = "当前 $current · $state"
    }

    /** 修改底部「＋」的默认方式；选“每次询问”即清除默认，恢复每次弹窗选择。 */
    private fun showAddDefaultPicker() {
        val current = AddEntryPreference.load()
        val labels = arrayOf(
            "每次询问（每次都重新选择）",
            "手动填写",
            "AI 识别截图"
        )
        val checked = when (current) {
            AddEntryPreference.MANUAL -> 1
            AddEntryPreference.AI_OCR -> 2
            else -> 0
        }
        // 注意：AlertDialog 同时设置 message 和单选列表时只会显示 message，
        // 所以这里不设 message，把“每次询问”的说明直接写进选项文字。
        AlertDialog.Builder(requireContext())
            .setTitle("记账默认方式")
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                when (which) {
                    1 -> AddEntryPreference.save(AddEntryPreference.MANUAL)
                    2 -> AddEntryPreference.save(AddEntryPreference.AI_OCR)
                    else -> AddEntryPreference.save(AddEntryPreference.ASK)
                }
                dialog.dismiss()
                refresh()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        UpdateCenter.removeListener(updateListener)
        super.onDestroyView()
        _binding = null
    }
}
