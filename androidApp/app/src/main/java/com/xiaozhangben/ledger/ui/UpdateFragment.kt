package com.xiaozhangben.ledger.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.databinding.FragmentUpdateBinding
import com.xiaozhangben.ledger.util.AppVersion
import com.xiaozhangben.ledger.util.Http
import com.xiaozhangben.ledger.util.InstalledAppVersion
import com.xiaozhangben.ledger.util.UPDATE_MAX_BYTES
import com.xiaozhangben.ledger.util.UpdateFormatException
import com.xiaozhangben.ledger.util.UpdateCenter
import com.xiaozhangben.ledger.util.UpdateCheckSnapshot
import com.xiaozhangben.ledger.util.UpdateCheckState
import com.xiaozhangben.ledger.util.UpdateInstaller
import com.xiaozhangben.ledger.util.UpdateManifest
import com.xiaozhangben.ledger.util.UpdateManifestCodec
import com.xiaozhangben.ledger.util.UpdateNet
import com.xiaozhangben.ledger.util.UpdateSourceStore
import com.xiaozhangben.ledger.util.updateCacheLabel
import com.xiaozhangben.ledger.util.updateErrorMessage
import com.xiaozhangben.ledger.util.updateResultLabel
import java.io.File
import java.io.IOException

class UpdateFragment : Fragment() {

    private var _binding: FragmentUpdateBinding? = null
    private val binding get() = _binding!!

    private var downloadRunning = false
    private var downloadedPath: String? = null
    private var awaitingInstallPermission = false
    private var generation = 0
    private var lastProgressPercent = -1
    private lateinit var installedVersion: InstalledAppVersion
    private var pendingAutoDownload: UpdateManifest? = null
    private var lastPromptedCheckKey: String? = null
    private val updateListener: (UpdateCheckSnapshot) -> Unit = { snapshot ->
        if (isAdded && !isHidden && _binding != null) renderFromSnapshot(snapshot)
    }

    /** 检查在后台进行，不再阻止用户离开本页；只有下载写入/校验过程需要留在页面。 */
    fun isTransferRunning(): Boolean = downloadRunning

    /**
     * 冷启动发现新版后，用户点“立即更新”时调用。先把请求挂起，
     * 等更新页真正显示（或视图已存在）后才开始下载。
     */
    fun queueAutoDownload(manifest: UpdateManifest) {
        pendingAutoDownload = manifest
        tryStartPendingAutoDownload()
    }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentUpdateBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        installedVersion = AppVersion.read(requireContext())
        binding.tvUpdateCurrent.text =
            "已安装 ${installedVersion.versionName}（versionCode ${installedVersion.versionCode}）"
        binding.updateUrlInput.setText(UpdateSourceStore.load())
        binding.btnUpdateSaveSource.setOnClickListener {
            saveSource(showToast = true)
        }
        binding.btnUpdateCheck.setOnClickListener {
            if (!downloadRunning && !UpdateCenter.isChecking()) checkForUpdates()
        }
        binding.btnUpdateInstall.setOnClickListener {
            val path = downloadedPath ?: return@setOnClickListener
            val file = File(path)
            if (!file.isFile) {
                downloadedPath = null
                binding.btnUpdateInstall.visibility = View.GONE
                setStatus("已下载文件不存在，请重新检查并下载")
                return@setOnClickListener
            }
            launchInstaller(file)
        }
        val existing = UpdateInstaller.verifiedFile(requireContext())
        if (existing.isFile) {
            downloadedPath = existing.absolutePath
            renderIdle("检测到本进程已下载并通过校验的安装包", hideInstall = false)
        } else {
            renderIdle("正在准备检查更新…", hideInstall = true)
        }
        UpdateCenter.addListener(updateListener)
        if (!isHidden) startCheckAutomatically()
        tryStartPendingAutoDownload()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            tryStartPendingAutoDownload()
            startCheckAutomatically()
        }
    }

    /** 进入检查页自动检查一次；若冷启动检查仍在进行，中心会复用同一任务。 */
    private fun startCheckAutomatically() {
        if (downloadRunning || _binding == null) return
        val url = saveSource(showToast = false) ?: return
        val versionCode = AppVersion.read(requireContext()).versionCode
        UpdateCenter.startCheck(url, versionCode)
        renderFromSnapshot(UpdateCenter.snapshot())
    }

    private fun tryStartPendingAutoDownload() {
        val manifest = pendingAutoDownload ?: return
        val activity = activity ?: return
        activity.runOnUiThread {
            if (isAdded && !isHidden && _binding != null && pendingAutoDownload === manifest) {
                pendingAutoDownload = null
                startDownload(manifest)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!awaitingInstallPermission) return
        val ctx = context ?: return
        if (!UpdateInstaller.canRequestPackageInstalls(ctx)) return
        awaitingInstallPermission = false
        val path = downloadedPath ?: return
        val file = File(path)
        if (file.isFile) launchInstaller(file)
    }

    private fun saveSource(showToast: Boolean): String? {
        val raw = binding.updateUrlInput.text?.toString().orEmpty().trim()
        return try {
            val saved = UpdateSourceStore.save(raw)
            binding.updateUrlInput.setText(saved)
            if (showToast) toast("更新源已保存")
            saved
        } catch (e: UpdateFormatException) {
            showSimpleDialog("更新源地址", e.message ?: "地址格式不正确")
            null
        }
    }

    private fun checkForUpdates() {
        val url = saveSource(showToast = false) ?: return
        lastProgressPercent = -1
        val versionCode = AppVersion.read(requireContext()).versionCode
        UpdateCenter.startCheck(url, versionCode)
        renderFromSnapshot(UpdateCenter.snapshot())
    }

    /** 用统一中心的状态刷新页面；先展示带时间的缓存，再叠加“检查中/本次失败”。 */
    private fun renderFromSnapshot(snapshot: UpdateCheckSnapshot) {
        if (downloadRunning || _binding == null) return
        val now = System.currentTimeMillis()
        val good = snapshot.lastGood
        val cacheText = good?.let { "${updateResultLabel(it)} · ${updateCacheLabel(it, now)}" }.orEmpty()
        if (snapshot.checking) {
            renderBusy("正在检查更新…", indeterminate = true, progress = 0)
            setCacheText(cacheText)
            return
        }
        val attempt = snapshot.lastAttempt
        if (attempt == null) {
            renderIdle("尚未检查更新", hideInstall = true)
            setCacheText("")
            return
        }
        if (attempt.isFailure) {
            renderIdle("本次检查失败：${attempt.error}", hideInstall = true)
            setCacheText(if (cacheText.isNotBlank()) "上次结果：$cacheText" else "")
            return
        }
        renderIdle(updateResultLabel(attempt), hideInstall = true)
        setCacheText(updateCacheLabel(attempt, now))
        if (attempt.state == UpdateCheckState.UPDATE_AVAILABLE) {
            val manifest = attempt.manifest ?: return
            val key = "${attempt.checkedAt}:${manifest.versionCode}"
            if (key != lastPromptedCheckKey) {
                lastPromptedCheckKey = key
                showUpdateDialog(manifest)
            }
        }
    }

    private fun setCacheText(text: String) {
        binding.tvUpdateCache.text = text
        binding.tvUpdateCache.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
    }

    private fun showUpdateDialog(manifest: UpdateManifest) {
        val message = buildString {
            append("新版本：").append(manifest.versionName)
                .append("（versionCode ").append(manifest.versionCode).append("）\n")
            append("当前版本：").append(installedVersion.versionName)
                .append("（").append(installedVersion.versionCode).append("）\n")
            append("安装包大小：").append(UpdateManifestCodec.formatBytes(manifest.size)).append("\n\n")
            append("更新说明：\n")
            append(manifest.notes.take(4000).ifBlank { "无" })
        }
        AlertDialog.Builder(requireContext())
            .setTitle("发现新版本 ${manifest.versionName}")
            .setMessage(message)
            .setNegativeButton("暂不更新", null)
            .setNeutralButton("复制下载链接") { _, _ ->
                copyDownloadLink(manifest.downloadUrl)
            }
            .setPositiveButton("下载") { _, _ -> startDownload(manifest) }
            .show()
    }

    private fun startDownload(manifest: UpdateManifest) {
        if (isTransferRunning()) return
        val ctx = requireContext().applicationContext
        try {
            UpdateManifestCodec.requireHttpsUrl(manifest.downloadUrl, "downloadUrl")
        } catch (e: UpdateFormatException) {
            showSimpleDialog("无法下载", e.message ?: "下载地址必须使用 HTTPS")
            return
        }
        UpdateInstaller.clearFiles(ctx)
        downloadedPath = null
        val gen = ++generation
        val part = UpdateInstaller.partialFile(ctx)
        val finalFile = UpdateInstaller.verifiedFile(ctx)
        downloadRunning = true
        lastProgressPercent = -1
        renderBusy("正在下载安装包… 0%", indeterminate = false, progress = 0)
        Thread {
            try {
                val result = Http.downloadToFile(
                    manifest.downloadUrl,
                    part,
                    UPDATE_MAX_BYTES
                ) { downloaded, total ->
                    if (total != null && total > 0L) {
                        val percent = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                        if (percent != lastProgressPercent) {
                            lastProgressPercent = percent
                            postIfCurrent(gen) {
                                if (!isTransferRunning()) return@postIfCurrent
                                binding.updateProgress.isIndeterminate = false
                                binding.updateProgress.progress = percent
                                setStatus("正在下载安装包… $percent%")
                            }
                        }
                    } else {
                        postIfCurrent(gen) {
                            if (!isTransferRunning()) return@postIfCurrent
                            binding.updateProgress.isIndeterminate = true
                            setStatus(
                                "正在下载安装包… ${UpdateManifestCodec.formatBytes(downloaded)}"
                            )
                        }
                    }
                }
                if (!result.sha256.equals(manifest.sha256, ignoreCase = true)) {
                    throw ApkVerificationException("SHA-256 不一致")
                }
                if (UpdateInstaller.sha256File(part) != manifest.sha256) {
                    throw ApkVerificationException("SHA-256 复核不一致")
                }
                if (!UpdateInstaller.verifyApkSignature(ctx, part.absolutePath)) {
                    throw ApkVerificationException("APK 签名证书不匹配")
                }
                UpdateInstaller.packageMismatch(ctx, part.absolutePath, manifest)?.let {
                    throw ApkVerificationException(it)
                }
                if (!part.renameTo(finalFile)) {
                    throw IOException("无法保存校验后的安装包")
                }
                postIfCurrent(gen) {
                    downloadRunning = false
                    downloadedPath = finalFile.absolutePath
                    renderIdle("安装包已下载并通过 SHA-256、签名校验", hideInstall = false)
                    launchInstaller(finalFile)
                }
            } catch (e: ApkVerificationException) {
                part.delete()
                finalFile.delete()
                val reason = e.message ?: "校验失败"
                postIfCurrent(gen) {
                    downloadRunning = false
                    renderIdle("安装包校验失败，已取消", hideInstall = true)
                    showSimpleDialog(
                        "安装包校验失败，已取消",
                        "$reason。临时文件已删除，未调起安装器。"
                    )
                }
            } catch (e: Exception) {
                part.delete()
                finalFile.delete()
                val message = updateErrorMessage(e)
                postIfCurrent(gen) {
                    downloadRunning = false
                    renderIdle("下载失败", hideInstall = true)
                    showErrorDialog(
                        "下载失败",
                        message,
                        downloadUrl = manifest.downloadUrl,
                        retry = { startDownload(manifest) }
                    )
                }
            }
        }.start()
    }

    private fun launchInstaller(file: File) {
        val ctx = context ?: return
        if (!UpdateInstaller.canRequestPackageInstalls(ctx)) {
            showInstallPermissionGuide()
            return
        }
        try {
            startActivity(UpdateInstaller.installIntent(ctx, file))
            setStatus("已通过三重校验，正在打开系统安装器")
        } catch (e: Exception) {
            showSimpleDialog(
                "无法打开系统安装器",
                "安装包已下载并通过校验。可稍后点击「安装已下载的更新」重试。\n\n${e.message ?: ""}"
            )
        }
    }

    private fun showInstallPermissionGuide() {
        val ctx = context ?: return
        binding.btnUpdateInstall.visibility = View.VISIBLE
        AlertDialog.Builder(requireContext())
            .setTitle("需要允许安装未知应用")
            .setMessage(
                "这是 Android 的一次性安全设置，只在安装你主动确认下载的更新包时使用。\n\n" +
                    "本应用不会因此获得其它权限；下载包已通过 HTTPS、SHA-256 和签名证书校验。\n\n" +
                    "请在系统页面允许「来自此来源的应用」，返回后再点「安装已下载的更新」。"
            )
            .setNegativeButton("稍后", null)
            .setPositiveButton("去设置") { _, _ ->
                awaitingInstallPermission = true
                try {
                    startActivity(UpdateInstaller.unknownAppsSettingsIntent(ctx))
                } catch (e: Exception) {
                    awaitingInstallPermission = false
                    showSimpleDialog(
                        "无法打开系统设置",
                        "请手动进入系统设置 → 应用 → 特殊应用权限 → 安装未知应用，允许小账本。"
                    )
                }
            }
            .show()
    }

    private fun renderBusy(status: String, indeterminate: Boolean, progress: Int) {
        val busy = UpdateCenter.isChecking() || downloadRunning
        binding.btnUpdateCheck.isEnabled = !busy
        binding.btnUpdateCheck.alpha = if (busy) 0.5f else 1f
        binding.btnUpdateSaveSource.isEnabled = !busy
        binding.btnUpdateSaveSource.alpha = if (busy) 0.5f else 1f
        binding.updateUrlInput.isEnabled = !busy
        binding.btnUpdateInstall.visibility = View.GONE
        binding.updateProgress.visibility = View.VISIBLE
        binding.updateProgress.isIndeterminate = indeterminate
        if (!indeterminate) binding.updateProgress.progress = progress
        binding.btnUpdateCheck.text = if (downloadRunning) "正在下载…" else "正在检查…"
        setStatus(status)
    }

    private fun renderIdle(status: String, hideInstall: Boolean) {
        binding.btnUpdateCheck.isEnabled = true
        binding.btnUpdateCheck.alpha = 1f
        binding.btnUpdateCheck.text = "检查更新"
        binding.btnUpdateSaveSource.isEnabled = true
        binding.btnUpdateSaveSource.alpha = 1f
        binding.updateUrlInput.isEnabled = true
        binding.updateProgress.isIndeterminate = false
        binding.updateProgress.visibility = View.GONE
        binding.btnUpdateInstall.visibility =
            if (!hideInstall && downloadedPath != null) View.VISIBLE else View.GONE
        setStatus(status)
    }

    private fun setStatus(status: String) {
        binding.tvUpdateStatus.text = status
    }

    private fun showErrorDialog(
        title: String,
        message: String,
        downloadUrl: String?,
        retry: (() -> Unit)?
    ) {
        val builder = AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("取消", null)
        if (downloadUrl != null) {
            builder.setNeutralButton("复制下载链接") { _, _ ->
                copyDownloadLink(downloadUrl)
            }
        }
        if (retry != null) {
            builder.setPositiveButton("重试") { _, _ -> retry() }
        } else {
            builder.setPositiveButton("知道了", null)
        }
        builder.show()
    }

    private fun showSimpleDialog(title: String, message: String) {
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    private fun copyDownloadLink(url: String) {
        val ctx = context ?: return
        val clipboard = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("更新下载链接", url))
        toast("下载链接已复制")
    }

    private fun postIfCurrent(expectedGeneration: Int, block: () -> Unit) {
        val activity = activity ?: return
        activity.runOnUiThread {
            if (expectedGeneration != generation) return@runOnUiThread
            if (!isAdded || isHidden || _binding == null) return@runOnUiThread
            block()
        }
    }

    private fun toast(message: String) {
        Toast.makeText(requireContext(), message, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroyView() {
        UpdateCenter.removeListener(updateListener)
        generation++
        super.onDestroyView()
        _binding = null
    }

    private class ApkVerificationException(message: String) : Exception(message)
}
