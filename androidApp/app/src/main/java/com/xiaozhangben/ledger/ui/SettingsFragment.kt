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

/** 设置入口；本批只接入已经存在的账本、账户、备份和帮助能力。 */
class SettingsFragment : Fragment() {

    private var _binding: FragmentSettingsBinding? = null
    private val binding get() = _binding!!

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
        binding.rowImport.setOnClickListener { showImportSources() }
        binding.rowAi.setOnClickListener {
            (activity as? MainActivity)?.openAiSettings()
        }
        binding.rowAiOcr.setOnClickListener {
            (activity as? MainActivity)?.startAiOcr()
        }
        binding.rowUpdate.setOnClickListener {
            (activity as? MainActivity)?.openUpdatePage()
        }

        refresh()
    }

    private fun showImportSources() {
        val labels = arrayOf(
            "① 微信账单（CSV）",
            "② 支付宝账单（CSV）",
            "③ 通用表格（xlsx / csv）"
        )
        val hints = arrayOf("wechat", "alipay", "generic")
        AlertDialog.Builder(requireContext())
            .setTitle("导入账单")
            .setItems(labels) { _, which ->
                (activity as? MainActivity)?.startBillImport(hints[which])
            }
            .setNegativeButton("取消", null)
            .show()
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
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
