package com.xiaozhangben.ledger.ui

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.databinding.FragmentInfoPageBinding

/** 设置中的帮助 / 关于统一信息子页面。 */
class InfoPageFragment : Fragment() {

    private var _binding: FragmentInfoPageBinding? = null
    private val binding get() = _binding!!

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentInfoPageBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        binding.infoText.text = if (arguments?.getString(ARG_PAGE) == PAGE_ABOUT) ABOUT_TEXT else HELP_TEXT
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val ARG_PAGE = "page"
        private const val PAGE_ABOUT = "about"

        fun help(): InfoPageFragment = InfoPageFragment()
        fun about(): InfoPageFragment = InfoPageFragment().apply {
            arguments = Bundle().apply { putString(ARG_PAGE, PAGE_ABOUT) }
        }

        private val HELP_TEXT = """
            1. 记一笔：底部中间「＋」按钮，支持支出、收入、转账三种。记账页的账本卡可直接选择目标账本，默认使用当前账本。

            2. 快捷填入：常见开销一键填入，也可以自定义模板。

            3. 账户：现金、微信、支付宝、银行卡等，每笔收支自动增减对应账户余额。账户和分类都可以长按整行拖动排序，排第一的账户是记账默认账户。

            4. 统计：支持日、月、年收支、分类占比、趋势、日历和分类明细。

            5. 账本：可把账分成日常、旅游等多本，各自独立统计；账户余额是全局合计。所有主页面顶栏显示当前账本，点击即可切换或查看全局。

            6. 批量与排序：账单页长按整行会进入多选，并可立即上下拖动同日账单；也可长按分类图标单独拖动。已选控制固定在顶部，滚到列表下方也能取消或全选。

            7. 预算：可设置全局月预算，也可为每个账本单独设置月预算。

            8. 数据备份：设置中的数据备份页支持明文/加密导出、导入、去重、同步历史和自动备份恢复。

            9. 数据导入：设置中的数据导入支持微信账单、支付宝账单、通用 CSV/XLSX；导入前自动备份，可在确认页逐条勾选、编辑，疑似重复默认不勾选。

            10. AI 识别截图：在设置中配置兼容 OpenAI 的服务商后，可从相册选图或拍照识别账单。上传前会再次确认，识别结果必须逐条核对、可编辑，默认不勾选。

            11. AI 解析表格：普通导入无法识别表头时，可在确认预览后只上传表头和前 20 行，让 AI 识别列映射；完整文件不会上传。

            12. 应用更新：设置中的「检查更新」只在你主动点击时联网。发现新版本后需手动确认下载；安装前校验 HTTPS、SHA-256 和 APK 签名证书，任一失败都会删除文件并取消。首次安装需要在系统设置中临时允许本应用安装未知应用。

            13. 隐私与联网：
                · 账本数据只存本机，不会自动上传。
                · 只有你主动点这些功能时才联网：
                  检查更新 / AI 识别截图 / AI 解析表格
                · AI 功能发送前都会弹窗确认，费用由你承担。
                · 卸载或清除数据会删除账本，请定期导出备份。
        """.trimIndent()

        private const val ABOUT_TEXT = """小账本
版本：6.0.0-dev6（versionCode 560）

数据存储：本机 SQLite 数据库

开源组件：AndroidX / Kotlin / Material
开源许可：Apache-2.0"""
    }
}
