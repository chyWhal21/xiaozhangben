package com.xiaozhangben.ledger.ui

import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.databinding.FragmentInfoPageBinding
import com.xiaozhangben.ledger.util.Changelog

/** 设置中的帮助 / 关于 / 更新日志统一信息子页面。 */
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
        val page = arguments?.getString(ARG_PAGE)
        binding.infoText.text = when (page) {
            PAGE_ABOUT -> buildAboutText()
            PAGE_CHANGELOG -> Changelog.allText()
            else -> HELP_TEXT
        }
        // 只有“关于”页显示“查看更新日志”按钮；帮助页和日志页本身不显示。
        binding.btnOpenChangelog.visibility =
            if (page == PAGE_ABOUT) View.VISIBLE else View.GONE
        binding.btnOpenChangelog.setOnClickListener {
            (activity as? MainActivity)?.openChangelogPage(fromAbout = true)
        }
    }

    private fun buildAboutText(): String {
        val context = requireContext()
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val code = if (Build.VERSION.SDK_INT >= 28) {
            info.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            info.versionCode.toLong()
        }
        return """小账本
版本：${info.versionName}（versionCode $code）

数据存储：本机 SQLite 数据库
签名证书 SHA-256：
84a51f27dce2c554336ae45337e343f3685db11f42f81fef8d0c7ba0964d400d

开源组件：AndroidX / Kotlin / Material（Apache-2.0）
项目许可：MIT；组件许可见 THIRD_PARTY_NOTICES.md

更新日志：点击下方按钮查看历次版本更新内容。"""
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val ARG_PAGE = "page"
        private const val PAGE_ABOUT = "about"
        private const val PAGE_CHANGELOG = "changelog"

        fun help(): InfoPageFragment = InfoPageFragment()
        fun about(): InfoPageFragment = InfoPageFragment().apply {
            arguments = Bundle().apply { putString(ARG_PAGE, PAGE_ABOUT) }
        }
        fun changelog(): InfoPageFragment = InfoPageFragment().apply {
            arguments = Bundle().apply { putString(ARG_PAGE, PAGE_CHANGELOG) }
        }

        private val HELP_TEXT = """
            1. 记一笔：点底部中间的「＋」，从底部菜单选择「手动填写」或「AI 识别截图」。手动填写支持支出、收入、转账；记账页的账本卡可直接选择目标账本。全局视图下也可以记账，表单默认选择日常账本，只把这一笔写入所选账本，不会改变其它页面仍在使用的全局视图。

            2. 快捷填入：常见开销一键填入，也可以自定义模板。

            3. 账户：现金、微信、支付宝、银行卡等，每笔收支自动增减对应账户余额。账户和分类都可以长按整行拖动排序，排第一的账户是记账默认账户。

            4. 统计：支持日、月、年收支、分类占比、趋势、日历和分类明细。月视图预算跟随浏览月份；日/年视图不显示预算。

            5. 账本：可把账分成日常、旅游等多本，各自独立统计；账户余额是全局合计。所有主页面顶栏显示当前账本，点击即可切换或查看全局。

            6. 批量与排序：账单页长按整行进入多选，可只勾选部分或全选。改分类、改账户、改账本和删除都先暂存，点顶部「完成」才一次写入；点「取消」全部回退。同日拖动排序仍即时保存，也可长按分类图标单独拖动。

            7. 预算：可设置全局月预算，也可为每个账本单独设置月预算；首页会显示已用比例，超支会变橙色。

            8. 隐私与联网：
               · 账本数据只存在本机数据库，不会自动上传到任何服务器。
               · 应用冷启动会自动检查一次更新信息，只读取公开版本清单，不发送账本数据。
               · AI 识别截图 / AI 解析表格只在你主动点击时联网，会把当次选择的图片或表格内容发送到你自己配置的 AI 服务商，费用由你承担；发送前都会弹窗确认。
               · 检查更新与下载安装包也需要你主动操作（冷启动自动检查除外）。
               · 绝不会在后台自动上传账本。
               · 卸载应用或清除数据会删除账本，请定期导出备份。

            9. 账本：可以把账分成多本（如日常、旅游），各自独立统计；
               账户余额是全局的，不按账本拆分。
               首页顶部可切换账本，选「全局」可查看全部。

            10. 预算：可设全局月预算，也可给每个账本单独设月预算；
                首页会显示已用比例，超支会变橙色。

            11. 导入：在设置选择 CSV/Excel 文件后自动识别微信、支付宝或标准表格模板，符合模板会直接进入核对/导入；无法识别时弹窗询问是否使用 AI 分析，确认后只上传表头和前 20 行，并等待 AI 返回列映射。导入前会自动备份。

            12. AI 识别截图：选择「AI 识别截图」后可相册选图或拍照。核对页可在账本下方统一选择账户并批量应用，换账本或换账户都会按目标账本重新查重；识别结果逐条可编辑，默认不勾选。

            13. 应用更新：默认更新源指向本项目 GitHub，可自行修改。冷启动自动检查一次；发现新版本会弹窗，用户确认后才下载。安装前校验 HTTPS、SHA-256 和 APK 签名证书；首次安装可能需要临时允许安装未知应用。
        """.trimIndent()
    }
}
