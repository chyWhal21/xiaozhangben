package com.xiaozhangben.ledger.ui

import android.content.Context
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.databinding.FragmentBackupBinding
import com.xiaozhangben.ledger.util.Backup
import com.xiaozhangben.ledger.util.fmtDateTime

/** 备份与同步子页面：导出（可加密）、导入、去重、历史和自动备份恢复。 */
class BackupFragment : Fragment() {

    private var _binding: FragmentBackupBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentBackupBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        binding.btnExport.setOnClickListener {
            // 空密码沿用原有明文导出；非空密码由 MainActivity 走加密导出。
            val pwd = binding.expPwd.text?.toString().orEmpty()
            (activity as? MainActivity)?.startExport(pwd)
        }
        binding.btnImport.setOnClickListener {
            (activity as? MainActivity)?.startImport()
        }
        binding.btnDedupe.setOnClickListener { confirmDedupe() }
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

    /** 文件选择返回、页面重新显示或数据变化后刷新；视图销毁后调用不会崩溃。 */
    public fun refresh() {
        val b = _binding ?: return
        val ctx = context ?: return
        renderHistory(b, ctx)
        renderAutoBackups(b, ctx)
    }

    private fun renderHistory(b: FragmentBackupBinding, ctx: Context) {
        b.histList.removeAllViews()
        val rows = Ledger.listSyncHistory().take(15)
        if (rows.isEmpty()) {
            b.histList.addView(hintText(ctx, "还没有同步记录"))
            return
        }
        rows.forEach { h ->
            val billImport = h.mode.startsWith("bill_import_")
            val detail = when {
                h.mode == "merge" -> "新增 ${h.added} · 更新 ${h.updated} · 跳过 ${h.skipped}"
                billImport -> "新增 ${h.added}"
                else -> "新增 ${h.added} · 更新 ${h.updated} · 删除 ${h.removed}"
            }
            val modeText = when {
                h.mode == "merge" -> "合并"
                billImport -> "账单导入"
                else -> "覆盖"
            }
            val direction = if (h.direction == "export") "导出" else "导入($modeText)"
            b.histList.addView(
                hintText(ctx, "$direction　${fmtDateTime(h.at)}　$detail")
            )
        }
    }

    private fun renderAutoBackups(b: FragmentBackupBinding, ctx: Context) {
        b.abList.removeAllViews()
        val rows = Ledger.listAutoBackups().take(5)
        if (rows.isEmpty()) {
            b.abList.addView(
                hintText(ctx, "暂无自动备份（每次记账后会自动生成，最多保留 5 份）")
            )
            return
        }
        rows.forEach { ab ->
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val tv = TextView(ctx).apply {
                text = fmtDateTime(ab.at)
                setTextColor(ContextCompat.getColor(ctx, R.color.ink))
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            }
            val btn = TextView(ctx).apply {
                text = "恢复"
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(ctx, R.color.primary))
                background = pillDrawable(ctx)
                isClickable = true
                isFocusable = true
                minWidth = dp(76)
                setPadding(dp(20), dp(8), dp(20), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setOnClickListener { confirmRestore(ab.id) }
            }
            row.addView(tv)
            row.addView(btn)
            b.abList.addView(row)
        }
    }

    /* 一键去重：修复旧版本导入导致的重复账户/分类。 */
    private fun confirmDedupe() {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("一键去重")
            .setMessage("会把同名同类型的重复账户、重复分类各合并成一条（流水自动挂到保留的那条上），并清理疑似重复的流水。建议先手动导出一次备份。")
            .setNegativeButton("取消", null)
            .setPositiveButton("开始去重") { _, _ ->
                Thread {
                    try {
                        val r = Ledger.dedupe()
                        activity?.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            refreshAfterOperation()
                            if (r.mergedAccounts + r.mergedCategories + r.mergedTxs == 0) {
                                toast("没有发现重复数据")
                            } else {
                                toast("去重完成：合并账户 ${r.mergedAccounts}、分类 ${r.mergedCategories}、流水 ${r.mergedTxs}")
                            }
                        }
                    } catch (e: Exception) {
                        activity?.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            toast("去重失败：${e.message ?: "未知错误"}")
                        }
                    }
                }.start()
            }
            .show()
    }

    private fun confirmRestore(id: String) {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("恢复自动备份？")
            .setMessage("恢复会用备份覆盖当前所有数据，当前数据中备份里没有的记录会被删除。建议先手动导出一次当前数据。")
            .setNegativeButton("取消", null)
            .setPositiveButton("恢复") { _, _ ->
                Thread {
                    try {
                        val ok = Backup.restoreAutoBackup(id)
                        activity?.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            refreshAfterOperation()
                            if (ok) {
                                toast("已恢复自动备份")
                            } else {
                                toast("备份不存在")
                            }
                        }
                    } catch (e: Exception) {
                        activity?.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            toast("恢复失败：${e.message ?: "未知错误"}")
                        }
                    }
                }.start()
            }
            .show()
    }

    private fun refreshAfterOperation() {
        (activity as? MainActivity)?.refreshAll()
        refresh()
    }

    private fun hintText(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(ContextCompat.getColor(ctx, R.color.muted))
        textSize = 13f
        setPadding(0, dp(6), 0, dp(6))
    }

    private fun toast(message: String) {
        val ctx = context ?: return
        Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    /** 白底浅描边胶囊，与页面中的 TextView 扁平按钮保持一致。 */
    private fun pillDrawable(ctx: Context): Drawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(999).toFloat()
        setColor(ContextCompat.getColor(ctx, R.color.white))
        setStroke(dp(1), ContextCompat.getColor(ctx, R.color.line))
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
