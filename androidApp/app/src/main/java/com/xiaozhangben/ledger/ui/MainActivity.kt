package com.xiaozhangben.ledger.ui

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import com.xiaozhangben.ledger.R
import com.xiaozhangben.ledger.data.Ledger
import com.xiaozhangben.ledger.data.RecurringRunResult
import com.xiaozhangben.ledger.databinding.ActivityMainBinding
import com.xiaozhangben.ledger.databinding.DialogAddActionBinding
import com.xiaozhangben.ledger.databinding.DialogOcrConfirmBinding
import com.xiaozhangben.ledger.util.AiConfig
import com.xiaozhangben.ledger.util.AiConfigStore
import com.xiaozhangben.ledger.util.AiImage
import com.xiaozhangben.ledger.util.AiOcrParser
import com.xiaozhangben.ledger.util.AiRecognitionManager
import com.xiaozhangben.ledger.util.AiRecognitionState
import com.xiaozhangben.ledger.util.AiRecognitionTask
import com.xiaozhangben.ledger.util.AiService
import com.xiaozhangben.ledger.util.AiTableFallback
import com.xiaozhangben.ledger.util.AiTablePayload
import com.xiaozhangben.ledger.util.AppVersion
import com.xiaozhangben.ledger.util.Backup
import com.xiaozhangben.ledger.util.BillImporter
import com.xiaozhangben.ledger.util.Changelog
import com.xiaozhangben.ledger.util.ChangelogEntry
import com.xiaozhangben.ledger.util.ImportAccountRef
import com.xiaozhangben.ledger.util.ImportCategoryRef
import com.xiaozhangben.ledger.util.ImportContext
import com.xiaozhangben.ledger.util.ImportFormatException
import com.xiaozhangben.ledger.util.InstalledAppVersion
import com.xiaozhangben.ledger.util.SecretResult
import com.xiaozhangben.ledger.util.SecureStore
import com.xiaozhangben.ledger.util.TableParser
import com.xiaozhangben.ledger.util.UpdateInstaller
import com.xiaozhangben.ledger.util.UpdateCenter
import com.xiaozhangben.ledger.util.UpdateCheckSnapshot
import com.xiaozhangben.ledger.util.UpdateManifest
import com.xiaozhangben.ledger.util.UpdateManifestCodec
import com.xiaozhangben.ledger.util.UpdateNet
import com.xiaozhangben.ledger.util.UpdateSourceStore
import com.xiaozhangben.ledger.util.backupFileName
import com.xiaozhangben.ledger.util.fmtDateTime
import com.xiaozhangben.ledger.util.nowIso
import com.xiaozhangben.ledger.util.todayStr
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

class MainActivity : AppCompatActivity() {

    companion object {
        const val REQ_EXPORT = 1001
        const val REQ_IMPORT = 1002
        const val REQ_IMPORT_BILLS = 1003
        const val REQ_AI_OCR_GALLERY = 1006
        const val REQ_AI_OCR_CAMERA = 1007

        /** 上次已经看过的版本；用于“更新后首次进入”的本次更新内容弹窗。 */
        private const val KEY_LAST_SEEN_VERSION = "last_seen_version_code"

        /** 每次进程冷启动只自动检查一次；Activity 重建不重复联网。 */
        @Volatile
        private var startupUpdateChecked = false

        /** 每次进程冷启动只自动弹一次“发现新版本”，旋转屏幕不重复弹。 */
        @Volatile
        private var startupUpdatePrompted = false
    }

    private data class AiAccess(val config: AiConfig, val key: String)

    private lateinit var binding: ActivityMainBinding
    private lateinit var homeFragment: HomeFragment
    private lateinit var billsFragment: BillsFragment
    private lateinit var addFragment: AddFragment
    private lateinit var statsFragment: StatsFragment
    private lateinit var settingsFragment: SettingsFragment
    private lateinit var accountsFragment: AccountsFragment
    private lateinit var bookManageFragment: BookManageFragment
    private lateinit var backupFragment: BackupFragment
    private lateinit var budgetFragment: BudgetFragment
    private lateinit var helpFragment: InfoPageFragment
    private lateinit var aboutFragment: InfoPageFragment
    private lateinit var changelogFragment: InfoPageFragment
    private lateinit var importFragment: ImportPreviewFragment
    private lateinit var aiSettingsFragment: AiSettingsFragment
    private lateinit var updateFragment: UpdateFragment
    private lateinit var recurringFragment: RecurringRulesFragment

    private var inSubPage = false
    private var subPageTitle = ""
    private var subPageTag = ""
    /** 更新日志是否从“关于”进入；是的话返回时回到关于，而不是设置首页。 */
    private var changelogFromAbout = false
    private val subPageBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            requestCloseSubPage()
        }
    }
    private val addPageBackCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            leaveAddPage()
        }
    }

    private var pendingExportText: String? = null
    private var pendingExportEncrypted = false
    private var pendingCameraUri: Uri? = null
    private var pendingCameraFile: File? = null
    private var announcementShowing = false
    private var firstFrameReady = false
    private var ocrProgressDialog: AlertDialog? = null
    private var ocrConfirmDialog: AlertDialog? = null
    private var ocrProgressTaskId: String? = null
    private var ocrConfirmTaskId: String? = null
    private var ocrFailureTaskId: String? = null
    private val ocrTaskListener: (AiRecognitionTask?) -> Unit = { task ->
        if (!isFinishing && !isDestroyed) renderOcrTask(task)
    }
    private var lastRecurringRunDate: String? = null
    private var pendingRecurringMessage: String? = null
    private var dateReceiverRegistered = false
    private val dateChangeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            runRecurringIfDateChanged()
        }
    }
    private val updateListener: (UpdateCheckSnapshot) -> Unit = { snapshot ->
        if (firstFrameReady && !isFinishing && !isDestroyed) maybePromptStartupUpdate(snapshot)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AiRecognitionManager.cleanupStaleCacheOnProcessStart(applicationContext)
        Ledger.init(applicationContext)
        // 冷启动、Ledger 就绪后执行一次每月自动记账（事务提交后才做自动备份）。
        val startupRecurring = runCatching { Ledger.runRecurringRules() }.getOrNull()
        lastRecurringRunDate = todayStr()
        pendingRecurringMessage = startupRecurring?.let { recurringNotice(it) }
        // 进程启动后立刻在后台线程取清单：不等布局完成，也不再延迟 800ms。
        startStartupUpdateCheckIfNeeded()
        UpdateInstaller.cleanStartupCache(applicationContext)
        if (savedInstanceState != null) {
            pendingCameraUri = savedInstanceState.getString("pendingCameraUri")?.let { Uri.parse(it) }
            pendingCameraFile = savedInstanceState.getString("pendingCameraFile")?.let { File(it) }
        }
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        binding.toolbar.setNavigationOnClickListener {
            when {
                inSubPage -> requestCloseSubPage()
                currentTab == Tab.ADD -> leaveAddPage()
            }
        }
        binding.toolbar.setOnClickListener {
            if (!inSubPage && currentTab != Tab.ADD) showBookSwitcher()
        }
        onBackPressedDispatcher.addCallback(this, subPageBackCallback)
        onBackPressedDispatcher.addCallback(this, addPageBackCallback)

        if (savedInstanceState == null) {
            homeFragment = HomeFragment()
            billsFragment = BillsFragment()
            addFragment = AddFragment()
            statsFragment = StatsFragment()
            settingsFragment = SettingsFragment()
            accountsFragment = AccountsFragment()
            bookManageFragment = BookManageFragment()
            backupFragment = BackupFragment()
            budgetFragment = BudgetFragment()
            helpFragment = InfoPageFragment.help()
            aboutFragment = InfoPageFragment.about()
            changelogFragment = InfoPageFragment.changelog()
            importFragment = ImportPreviewFragment()
            aiSettingsFragment = AiSettingsFragment()
            updateFragment = UpdateFragment()
            recurringFragment = RecurringRulesFragment()
            supportFragmentManager.beginTransaction()
                .add(R.id.fragmentContainer, homeFragment, "home")
                .add(R.id.fragmentContainer, billsFragment, "bills")
                .add(R.id.fragmentContainer, addFragment, "add")
                .add(R.id.fragmentContainer, statsFragment, "stats")
                .add(R.id.fragmentContainer, settingsFragment, "settings")
                .add(R.id.fragmentContainer, accountsFragment, "accounts")
                .add(R.id.fragmentContainer, bookManageFragment, "booksPage")
                .add(R.id.fragmentContainer, backupFragment, "backupPage")
                .add(R.id.fragmentContainer, budgetFragment, "budgetPage")
                .add(R.id.fragmentContainer, helpFragment, "helpPage")
                .add(R.id.fragmentContainer, aboutFragment, "aboutPage")
                .add(R.id.fragmentContainer, changelogFragment, "changelogPage")
                .add(R.id.fragmentContainer, importFragment, "importPage")
                .add(R.id.fragmentContainer, aiSettingsFragment, "aiPage")
                .add(R.id.fragmentContainer, updateFragment, "updatePage")
                .add(R.id.fragmentContainer, recurringFragment, "recurringPage")
                .hide(billsFragment)
                .hide(addFragment)
                .hide(statsFragment)
                .hide(settingsFragment)
                .hide(accountsFragment)
                .hide(bookManageFragment)
                .hide(backupFragment)
                .hide(budgetFragment)
                .hide(helpFragment)
                .hide(aboutFragment)
                .hide(changelogFragment)
                .hide(importFragment)
                .hide(aiSettingsFragment)
                .hide(updateFragment)
                .hide(recurringFragment)
                .commit()
        } else {
            homeFragment = supportFragmentManager.findFragmentByTag("home") as HomeFragment
            billsFragment = supportFragmentManager.findFragmentByTag("bills") as BillsFragment
            addFragment = supportFragmentManager.findFragmentByTag("add") as AddFragment
            statsFragment = supportFragmentManager.findFragmentByTag("stats") as StatsFragment
            settingsFragment = supportFragmentManager.findFragmentByTag("settings") as SettingsFragment
            accountsFragment = supportFragmentManager.findFragmentByTag("accounts") as AccountsFragment
            bookManageFragment = supportFragmentManager.findFragmentByTag("booksPage") as BookManageFragment
            backupFragment = supportFragmentManager.findFragmentByTag("backupPage") as BackupFragment
            budgetFragment = supportFragmentManager.findFragmentByTag("budgetPage") as BudgetFragment
            helpFragment = supportFragmentManager.findFragmentByTag("helpPage") as InfoPageFragment
            aboutFragment = supportFragmentManager.findFragmentByTag("aboutPage") as InfoPageFragment
            changelogFragment = supportFragmentManager.findFragmentByTag("changelogPage") as InfoPageFragment
            importFragment = supportFragmentManager.findFragmentByTag("importPage") as ImportPreviewFragment
            aiSettingsFragment = supportFragmentManager.findFragmentByTag("aiPage") as AiSettingsFragment
            updateFragment = supportFragmentManager.findFragmentByTag("updatePage") as UpdateFragment
            recurringFragment = supportFragmentManager.findFragmentByTag("recurringPage") as RecurringRulesFragment
        }

        binding.tabHome.setOnClickListener { selectTab(Tab.HOME) }
        binding.tabBills.setOnClickListener { selectTab(Tab.BILLS) }
        binding.tabStats.setOnClickListener { selectTab(Tab.STATS) }
        binding.fabAdd.setOnClickListener { onAddFabClick() }
        binding.fabAdd.setOnLongClickListener {
            // 长按始终只弹二选一，不直接执行默认方式。
            showAddActionMenu(firstPick = false)
            true
        }
        binding.tabSettings.setOnClickListener { selectTab(Tab.SETTINGS) }

        val restoredTab = savedInstanceState?.getString("tab")?.let {
            runCatching { Tab.valueOf(it) }.getOrNull()
        } ?: Tab.HOME
        tabBeforeAdd = savedInstanceState?.getString("tabBeforeAdd")?.let {
            runCatching { Tab.valueOf(it) }.getOrNull()
        } ?: Tab.HOME
        inSubPage = savedInstanceState?.getBoolean("inSubPage") ?: false
        subPageTitle = savedInstanceState?.getString("subPageTitle") ?: ""
        subPageTag = savedInstanceState?.getString("subPageTag") ?: ""
        val restoredSubPage = subPageTarget(subPageTag)
        if (inSubPage && restoredSubPage != null) {
            openSubPage(restoredSubPage, subPageTitle.ifEmpty { defaultSubPageTitle(subPageTag) }, subPageTag)
        } else {
            selectTab(restoredTab)
        }
        // 等首帧布局完成后再弹公告，避免在 onCreate 里直接 show 时窗口 token 尚未就绪。
        binding.root.post {
            if (isFinishing || isDestroyed) return@post
            firstFrameReady = true
            // 首帧后再监听识别会话，避免在 onCreate 里直接 show 弹窗（窗口 token 尚未就绪）。
            AiRecognitionManager.addListener(ocrTaskListener)
            // 更新检查已在后台进行；先弹“本次更新内容”，公告关掉后再弹“发现新版本”。
            if (!maybeShowWhatsNew()) maybePromptStartupUpdate(UpdateCenter.snapshot())
            pendingRecurringMessage?.let {
                pendingRecurringMessage = null
                toast(it)
            }
        }
        UpdateCenter.addListener(updateListener)
    }

    override fun onDestroy() {
        UpdateCenter.removeListener(updateListener)
        AiRecognitionManager.removeListener(ocrTaskListener)
        ocrProgressDialog?.dismiss()
        ocrConfirmDialog?.dismiss()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        registerDateChangeReceiver()
        runRecurringIfDateChanged()
    }

    override fun onPause() {
        if (dateReceiverRegistered) {
            unregisterReceiver(dateChangeReceiver)
            dateReceiverRegistered = false
        }
        super.onPause()
    }

    private fun registerDateChangeReceiver() {
        if (dateReceiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DATE_CHANGED)
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
        }
        ContextCompat.registerReceiver(this, dateChangeReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
        dateReceiverRegistered = true
    }

    /** 从后台回到前台（或系统日期/时区变化）时，只有本地日期变了才再执行一次。 */
    private fun runRecurringIfDateChanged() {
        val today = todayStr()
        if (lastRecurringRunDate == today) return
        lastRecurringRunDate = today
        val result = runCatching { Ledger.runRecurringRules(today) }.getOrNull()
        if (result == null) {
            toast("每月自动记账执行失败")
            return
        }
        val notice = recurringNotice(result)
        if (result.generated > 0) refreshAll()
        if (notice != null) toast(notice)
    }

    private fun recurringNotice(result: RecurringRunResult): String? {
        val parts = mutableListOf<String>()
        if (result.generated > 0) parts += "已自动记账 ${result.generated} 笔"
        if (!result.backupOk) parts += "流水已保存，但自动备份失败（不会重复生成）"
        if (result.errors.isNotEmpty()) parts += result.errors.first()
        if (result.hasMore) parts += "仍有更早到期月份，将在下次启动继续补记"
        if (result.needsFix.isNotEmpty()) parts += "${result.needsFix.size} 条规则需修正"
        return parts.takeIf { it.isNotEmpty() }?.joinToString("；")
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("tab", currentTab.name)
        outState.putString("tabBeforeAdd", tabBeforeAdd.name)
        outState.putBoolean("inSubPage", inSubPage)
        outState.putString("subPageTitle", subPageTitle)
        outState.putString("subPageTag", subPageTag)
        outState.putString("pendingCameraUri", pendingCameraUri?.toString())
        outState.putString("pendingCameraFile", pendingCameraFile?.absolutePath)
        super.onSaveInstanceState(outState)
    }

    private enum class Tab { HOME, BILLS, STATS, ADD, SETTINGS }
    private var currentTab: Tab = Tab.HOME

    /** 进入记账页之前所在的主页面；记账页顶栏返回时回到这里。 */
    private var tabBeforeAdd: Tab = Tab.HOME

    private fun selectTab(tab: Tab) {
        if (inSubPage && subPageTag == "updatePage" && updateFragment.isTransferRunning()) {
            toast("更新正在下载，请稍候")
            return
        }
        if (inSubPage && subPageTag == "importPage" && importFragment.isImportRunning()) {
            toast("导入正在写入数据库，请稍候")
            return
        }
        if (inSubPage && subPageTag == "importPage") clearBillImportSession()
        inSubPage = false
        subPageBackCallback.isEnabled = false
        binding.toolbar.navigationIcon = null
        binding.toolbar.navigationContentDescription = null
        currentTab = tab
        if (tab == Tab.ADD) applyAddToolbar() else applyMainToolbar()
        val target = when (tab) {
            Tab.HOME -> homeFragment
            Tab.BILLS -> billsFragment
            Tab.STATS -> statsFragment
            Tab.ADD -> addFragment
            Tab.SETTINGS -> settingsFragment
        }
        showTab(target)
        updateBottomNav(tab)
        binding.fabAdd.visibility = if (tab == Tab.ADD) View.GONE else View.VISIBLE
        addPageBackCallback.isEnabled = tab == Tab.ADD
    }

    fun openSubPage(target: Fragment, title: String, tag: String) {
        inSubPage = true
        subPageTitle = title
        subPageTag = tag
        currentTab = Tab.SETTINGS
        showTab(target)
        updateBottomNav(Tab.SETTINGS)
        // 设置子页面仍保留全局加号；仅导入核对页隐藏，避免遮住底部“取消/确认导入”。
        binding.fabAdd.visibility =
            if (tag == "importPage") View.GONE else View.VISIBLE
        binding.toolbar.title = title
        binding.toolbar.contentDescription = null
        binding.toolbar.isClickable = false
        binding.toolbar.isFocusable = false
        binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
        binding.toolbar.navigationContentDescription = "返回"
        subPageBackCallback.isEnabled = true
        addPageBackCallback.isEnabled = false
    }

    /** 所有主页面共享顶栏账本切换；设置子页面仍显示各自标题与返回。 */
    private fun applyMainToolbar() {
        val name = currentBookName()
        binding.toolbar.title = "$name ▾"
        binding.toolbar.contentDescription = "当前账本：$name，点击切换"
        binding.toolbar.isClickable = true
        binding.toolbar.isFocusable = true
    }

    /** 记账页复用共享顶栏：左侧返回，标题区分新增/编辑；不显示账本切换。 */
    private fun applyAddToolbar() {
        binding.toolbar.title = if (addFragment.isEditing()) "编辑记录" else "记一笔"
        binding.toolbar.contentDescription = null
        binding.toolbar.isClickable = false
        binding.toolbar.isFocusable = false
        binding.toolbar.navigationIcon = ContextCompat.getDrawable(this, R.drawable.ic_arrow_back)
        binding.toolbar.navigationContentDescription = "返回"
    }

    /** 记账页顶栏返回：回到进入记账页之前的页面，保留表单草稿。 */
    private fun leaveAddPage() {
        val target = if (tabBeforeAdd == Tab.ADD) Tab.HOME else tabBeforeAdd
        selectTab(target)
    }

    private fun rememberTabBeforeAdd() {
        if (currentTab != Tab.ADD) tabBeforeAdd = currentTab
    }

    private fun currentBookName(): String = if (Ledger.currentBookId.isEmpty()) {
        "全局（全部账本）"
    } else {
        Ledger.bookById(Ledger.currentBookId)?.name
            ?: Ledger.defaultBook()?.name
            ?: "日常账本"
    }

    private fun showBookSwitcher() {
        val books = Ledger.books
        val labels = mutableListOf<String>()
        labels += "全局（全部账本）" + if (Ledger.currentBookId.isEmpty()) "　✓" else ""
        books.forEach { book ->
            labels += book.name + if (book.id == Ledger.currentBookId) "　✓" else ""
        }
        labels += "管理账本…"
        AlertDialog.Builder(this)
            .setTitle("切换账本")
            .setItems(labels.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        Ledger.currentBookId = ""
                        refreshAll()
                    }
                    labels.lastIndex -> openBooks()
                    else -> {
                        Ledger.currentBookId = books[which - 1].id
                        refreshAll()
                    }
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun subPageTarget(tag: String): Fragment? = when (tag) {
        "accounts" -> accountsFragment
        "books" -> bookManageFragment
        "backup" -> backupFragment
        "budget" -> budgetFragment
        "help" -> helpFragment
        "about" -> aboutFragment
        "changelogPage" -> changelogFragment
        "importPage" -> importFragment
        "aiPage" -> aiSettingsFragment
        "updatePage" -> updateFragment
        "recurringPage" -> recurringFragment
        else -> null
    }

    private fun defaultSubPageTitle(tag: String): String = when (tag) {
        "books" -> "账本管理"
        "backup" -> "数据备份"
        "budget" -> "预算设置"
        "help" -> "帮助"
        "about" -> "关于"
        "changelogPage" -> "更新日志"
        "importPage" -> "导入账单"
        "aiPage" -> "AI 接口设置"
        "updatePage" -> "检查更新"
        "recurringPage" -> "每月自动记账"
        else -> "账户管理"
    }

    fun openAccounts() = openSubPage(accountsFragment, "账户管理", "accounts")
    fun openBooks() = openSubPage(bookManageFragment, "账本管理", "books")
    fun openBackup() = openSubPage(backupFragment, "数据备份", "backup")
    fun openBudget() = openSubPage(budgetFragment, "预算设置", "budget")
    fun openHelpPage() = openSubPage(helpFragment, "帮助", "help")
    fun openAboutPage() = openSubPage(aboutFragment, "关于", "about")
    fun openChangelogPage(fromAbout: Boolean = false) {
        changelogFromAbout = fromAbout
        openSubPage(changelogFragment, "更新日志", "changelogPage")
    }
    fun openAiSettings() = openSubPage(aiSettingsFragment, "AI 接口设置", "aiPage")
    fun openUpdatePage() = openSubPage(updateFragment, "检查更新", "updatePage")
    fun openRecurringRules() = openSubPage(recurringFragment, "每月自动记账", "recurringPage")

    private fun requestCloseSubPage() {
        if (subPageTag == "updatePage" && updateFragment.isTransferRunning()) {
            toast("更新正在下载，请稍候")
            return
        }
        if (subPageTag == "importPage" && importFragment.isImportRunning()) {
            toast("导入正在写入数据库，请稍候")
            return
        }
        closeSubPage()
    }

    private fun closeSubPage() {
        if (!inSubPage) return
        if (subPageTag == "importPage") clearBillImportSession()
        // 从“关于 → 查看更新日志”进来的，返回时回到关于，而不是直接回设置首页。
        if (subPageTag == "changelogPage" && changelogFromAbout) {
            changelogFromAbout = false
            openSubPage(aboutFragment, "关于", "about")
            return
        }
        inSubPage = false
        subPageBackCallback.isEnabled = false
        selectTab(Tab.SETTINGS)
    }

    private fun clearBillImportSession() {
        BillImportSession.clear()
        importFragment.releaseSessionData()
    }

    /** 导入完成或取消后统一回到设置，并释放内存中的解析结果。 */
    fun closeImportPage() {
        if (subPageTag == "importPage" && importFragment.isImportRunning()) return
        if (subPageTag == "importPage" && inSubPage) closeSubPage()
    }

    private fun showTab(target: Fragment) {
        supportFragmentManager.beginTransaction()
            .hide(homeFragment)
            .hide(billsFragment)
            .hide(addFragment)
            .hide(statsFragment)
            .hide(settingsFragment)
            .hide(accountsFragment)
            .hide(bookManageFragment)
            .hide(backupFragment)
            .hide(budgetFragment)
            .hide(helpFragment)
            .hide(aboutFragment)
            .hide(changelogFragment)
            .hide(importFragment)
            .hide(aiSettingsFragment)
            .hide(updateFragment)
            .hide(recurringFragment)
            .show(target)
            .commit()
    }

    private fun updateBottomNav(tab: Tab) {
        val muted = ContextCompat.getColor(this, R.color.muted)
        val primary = ContextCompat.getColor(this, R.color.primary)
        // 图标与文字必须一起变：之前这段只调了 ImageView 的 tint，四个文字标签
        // 从没被改过，而 layout 里「首页」的图标 tint 和文字色都写死成 primary，
        // 于是不管切到哪一页，「首页」永远是绿的。
        binding.iconHome.setColorFilter(if (tab == Tab.HOME) primary else muted)
        binding.iconBills.setColorFilter(if (tab == Tab.BILLS) primary else muted)
        binding.iconStats.setColorFilter(if (tab == Tab.STATS) primary else muted)
        binding.iconSettings.setColorFilter(if (tab == Tab.SETTINGS) primary else muted)
        binding.labelHome.setTextColor(if (tab == Tab.HOME) primary else muted)
        binding.labelBills.setTextColor(if (tab == Tab.BILLS) primary else muted)
        binding.labelStats.setTextColor(if (tab == Tab.STATS) primary else muted)
        binding.labelSettings.setTextColor(if (tab == Tab.SETTINGS) primary else muted)
    }

    fun showHomeTab() {
        selectTab(Tab.HOME)
    }

    fun showBillsTab() {
        selectTab(Tab.BILLS)
    }

    fun startEditTransaction(txId: String) {
        if (Ledger.transactions.none { it.id == txId }) return
        rememberTabBeforeAdd()
        // 先建立编辑态再显示页面：全局视图的“禁止新增”检查必须看到非空 editTxId。
        addFragment.startEdit(txId)
        selectTab(Tab.ADD)
    }

    fun refreshAll() {
        homeFragment.refresh()
        billsFragment.refresh()
        addFragment.refresh()
        statsFragment.refresh()
        settingsFragment.refresh()
        accountsFragment.refresh()
        bookManageFragment.refresh()
        backupFragment.refresh()
        budgetFragment.refresh()
        recurringFragment.refresh()
        if (!inSubPage) {
            if (currentTab == Tab.ADD) applyAddToolbar() else applyMainToolbar()
        }
    }

    /* ---------- 记一笔入口 ---------- */

    /**
     * 短按「＋」：
     *  - 还没选过：第一次弹出二选一，选完自动成为默认；
     *  - 选了“每次询问”：每次都弹；
     *  - 已有默认：直接进入默认方式。
     */
    private fun onAddFabClick() {
        if (!ensureAddActionAllowed()) return
        when (AddEntryPreference.load()) {
            AddEntryPreference.MANUAL -> openManualAdd()
            AddEntryPreference.AI_OCR -> startAiOcr()
            AddEntryPreference.ASK -> showAddActionMenu(firstPick = false)
            else -> showAddActionMenu(firstPick = true)
        }
    }

    private fun openManualAdd() {
        rememberTabBeforeAdd()
        // 先复位编辑态再切页面，顶栏标题才会显示“记一笔”而不是“编辑记录”。
        addFragment.startNew()
        selectTab(Tab.ADD)
    }

    /**
     * 打开“记一笔”二选一弹窗。
     *
     * [firstPick] 为 true：用户还没选过，勾选框默认勾选，选完自动成为默认；
     * 为 false：长按或“每次询问”，勾选框默认不勾，勾了才更新默认，否则只临时使用一次。
     */
    private fun showAddActionMenu(firstPick: Boolean) {
        if (!ensureAddActionAllowed()) return
        val dialog = com.google.android.material.bottomsheet.BottomSheetDialog(this)
        val sheet = DialogAddActionBinding.inflate(layoutInflater)
        dialog.setContentView(sheet.root)
        sheet.rememberAddChoice.isChecked = firstPick
        sheet.actionManual.setOnClickListener {
            commitAddChoice(sheet.rememberAddChoice.isChecked, AddEntryPreference.MANUAL, firstPick)
            dialog.dismiss()
            openManualAdd()
        }
        sheet.actionAiOcr.setOnClickListener {
            commitAddChoice(sheet.rememberAddChoice.isChecked, AddEntryPreference.AI_OCR, firstPick)
            dialog.dismiss()
            startAiOcr()
        }
        sheet.actionCancel.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun commitAddChoice(remember: Boolean, mode: String, firstPick: Boolean) {
        if (remember) {
            AddEntryPreference.save(mode)
        } else if (firstPick) {
            // 首次选择时用户明确取消勾选：进入“每次询问”，避免下一次又被自动记住。
            AddEntryPreference.save(AddEntryPreference.ASK)
        }
    }

    private fun ensureAddActionAllowed(): Boolean {
        if (inSubPage && subPageTag == "updatePage" && updateFragment.isTransferRunning()) {
            toast("更新正在下载，请稍候")
            return false
        }
        if (inSubPage && subPageTag == "importPage" && importFragment.isImportRunning()) {
            toast("导入正在写入数据库，请稍候")
            return false
        }
        return true
    }

    /* ---------- 更新后首启公告 / 冷启动检查更新 ---------- */

    /**
     * 更新后第一次进入时，弹窗显示当前版本的更新内容。
     * 返回 true 表示已经弹过；更新检查会由公告关闭时的回调再调度，不在这里叠加。
     */
    private fun maybeShowWhatsNew(): Boolean {
        val current = AppVersion.read(this)
        val lastSeen = Ledger.getSetting(KEY_LAST_SEEN_VERSION)?.toIntOrNull()
        val isUpdate = if (lastSeen == null) {
            // 首次安装时 lastUpdateTime == firstInstallTime，不弹；覆盖安装才弹。
            wasUpdatedPackage()
        } else {
            current.versionCode > lastSeen
        }
        // 先记录，避免旋转屏幕或重新进入时重复弹；首次安装也记录，下次不再弹。
        if (lastSeen == null || current.versionCode > lastSeen) {
            Ledger.putSetting(KEY_LAST_SEEN_VERSION, current.versionCode.toString())
        }
        if (!isUpdate) return false
        val entry = Changelog.forVersion(current.versionCode) ?: return false
        showWhatsNewDialog(entry)
        return true
    }

    private fun wasUpdatedPackage(): Boolean = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        info.lastUpdateTime > info.firstInstallTime
    } catch (_: Exception) {
        false
    }

    private fun showWhatsNewDialog(entry: ChangelogEntry) {
        val message = buildString {
            append("版本：").append(entry.versionName)
                .append("（versionCode ").append(entry.versionCode).append("）\n\n")
            append(Changelog.textOf(entry))
        }
        var openedChangelog = false
        val dialog = AlertDialog.Builder(this)
            .setTitle("本次更新内容")
            .setMessage(message)
            .setNeutralButton("查看更新日志") { _, _ ->
                openedChangelog = true
                openChangelogPage()
            }
            .setPositiveButton("知道了", null)
            .create()
        announcementShowing = true
        // 检查在后台照常进行；公告关掉后再决定是否弹“发现新版本”，避免两个弹窗叠加。
        dialog.setOnDismissListener {
            announcementShowing = false
            if (!openedChangelog) maybePromptStartupUpdate(UpdateCenter.snapshot())
        }
        dialog.show()
    }

    private fun startStartupUpdateCheckIfNeeded() {
        if (startupUpdateChecked) return
        startupUpdateChecked = true
        try {
            val current = AppVersion.read(this)
            UpdateCenter.startCheck(UpdateSourceStore.load(), current.versionCode)
        } catch (_: Exception) {
            // 冷启动自动检查失败时静默；用户仍可打开“检查更新”查看具体错误。
        }
    }

    /** 只负责弹出已缓存的“发现新版本”；检查本身无论公告是否在弹都已在后台进行。 */
    private fun maybePromptStartupUpdate(snapshot: UpdateCheckSnapshot) {
        // 检查更新页自己负责展示新版本弹窗（并允许排队下载）；这里再弹会叠出第二层“发现新版本”。
        if (inSubPage && subPageTag == "updatePage") return
        if (startupUpdatePrompted || announcementShowing || isFinishing || isDestroyed) return
        val record = snapshot.lastGood ?: return
        if (!record.isNewVersion) return
        val manifest = record.manifest ?: return
        val current = AppVersion.read(this)
        if (!UpdateManifestCodec.isNewer(manifest, current.versionCode)) return
        startupUpdatePrompted = true
        showStartupUpdateDialog(manifest, current)
    }

    private fun showStartupUpdateDialog(
        manifest: UpdateManifest,
        current: InstalledAppVersion
    ) {
        val message = buildString {
            append("新版本：").append(manifest.versionName)
                .append("（versionCode ").append(manifest.versionCode).append("）\n")
            append("当前版本：").append(current.versionName)
                .append("（").append(current.versionCode).append("）\n")
            append("安装包大小：").append(UpdateManifestCodec.formatBytes(manifest.size)).append("\n\n")
            append("更新说明：\n")
            append(manifest.notes.take(4000).ifBlank { "无" })
        }
        AlertDialog.Builder(this)
            .setTitle("发现新版本 ${manifest.versionName}")
            .setMessage(message)
            .setNegativeButton("稍后", null)
            .setPositiveButton("立即更新") { _, _ ->
                openUpdatePage()
                updateFragment.queueAutoDownload(manifest)
            }
            .show()
    }

    fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    /* ---------- 导出 ---------- */

    fun startExport(password: String) {
        val pwd = password
        Thread {
            try {
                val text = Backup.buildExport(pwd)
                runOnUiThread {
                    pendingExportText = text
                    pendingExportEncrypted = pwd.isNotEmpty()
                    val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "application/json"
                        putExtra(Intent.EXTRA_TITLE, backupFileName())
                    }
                    startActivityForResult(intent, REQ_EXPORT)
                }
            } catch (e: Exception) {
                runOnUiThread { toast("导出失败：${e.message}") }
            }
        }.start()
    }

    fun startImport() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        startActivityForResult(intent, REQ_IMPORT)
    }

    /** 微信/支付宝/通用表格三条入口都进入同一套解析与确认页。 */
    /** 单一入口：自动判断微信/支付宝/标准/通用表格；无法识别时再提供 AI 列映射。 */
    fun startBillImport() {
        val mimeTypes = arrayOf(
            "text/*",
            "text/csv",
            "text/comma-separated-values",
            "application/csv",
            "application/octet-stream",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-excel"
        )
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQ_IMPORT_BILLS)
    }

    /* ---------- AI 截图识别 ---------- */

    fun startAiOcr() {
        val activeTask = AiRecognitionManager.snapshot()
        if (activeTask != null && !activeTask.isTerminal) {
            toast("已有识别任务正在进行，请先完成或取消")
            return
        }
        if (resolveAiAccess() == null) return
        val options = arrayOf("从相册选择", "拍照")
        AlertDialog.Builder(this)
            .setTitle("AI 识别账单截图")
            .setItems(options) { _, which ->
                if (which == 0) startOcrGallery() else startOcrCamera()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun startOcrGallery() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "image/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivityForResult(intent, REQ_AI_OCR_GALLERY)
    }

    private fun startOcrCamera() {
        cleanupCameraFile()
        try {
            val dir = File(cacheDir, "ocr").apply { mkdirs() }
            val file = File.createTempFile("bill_", ".jpg", dir)
            val uri = FileProvider.getUriForFile(
                this, "$packageName.fileprovider", file
            )
            pendingCameraFile = file
            pendingCameraUri = uri
            val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
                putExtra(MediaStore.EXTRA_OUTPUT, uri)
                clipData = android.content.ClipData.newRawUri("ocr_camera", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            }
            startActivityForResult(intent, REQ_AI_OCR_CAMERA)
        } catch (e: Exception) {
            cleanupCameraFile()
            toast("无法启动相机：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun resolveAiAccess(): AiAccess? {
        val config = AiConfigStore.load()
        AiConfigStore.validate(config)?.let {
            showAiSetupNeeded(it)
            return null
        }
        return when (val secret = SecureStore.loadSecret()) {
            is SecretResult.Success -> AiAccess(config, secret.value)
            SecretResult.NotConfigured -> {
                showAiSetupNeeded("尚未配置 AI 接口")
                null
            }
            SecretResult.KeyUnavailable -> {
                showAiSetupNeeded("API Key 已失效（重装或系统变更），请重新填写")
                null
            }
            SecretResult.DecryptionFailed -> {
                showAiSetupNeeded("API Key 数据异常，请重新填写")
                null
            }
        }
    }

    private fun showAiSetupNeeded(message: String) {
        AlertDialog.Builder(this)
            .setTitle("需要配置 AI 接口")
            .setMessage(message)
            .setNegativeButton("取消", null)
            .setPositiveButton("去配置") { _, _ -> openAiSettings() }
            .show()
    }

    /** 图片读取/压缩在 AiRecognitionManager 的后台线程进行；相机临时文件在终态前不删除。 */
    private fun startOcrPreparation(uri: Uri, cleanupFile: File? = null) {
        val access = resolveAiAccess()
        if (access == null) {
            cleanupFile?.delete()
            return
        }
        AiRecognitionManager.startPrepare(applicationContext, uri, cleanupFile?.absolutePath)
    }

    /** 会话状态每次变化都在主线程回调到这里；Activity 重建后自动重挂当前任务/结果。 */
    private fun renderOcrTask(task: AiRecognitionTask?) {
        if (task == null) {
            dismissOcrProgress()
            dismissOcrConfirm()
            return
        }
        when (task.state) {
            AiRecognitionState.COMPRESSING -> {
                dismissOcrConfirm()
                showOcrProgress(task.taskId, "正在读取并压缩图片…")
            }
            AiRecognitionState.AWAITING_CONFIRM -> {
                dismissOcrProgress()
                if (ocrConfirmTaskId != task.taskId) showOcrConfirm(task)
            }
            AiRecognitionState.UPLOADING -> {
                dismissOcrConfirm()
                showOcrProgress(task.taskId, "正在上传并识别…\n视觉模型读取最长约 120 秒，可随时取消")
            }
            AiRecognitionState.PARSING -> {
                dismissOcrConfirm()
                showOcrProgress(task.taskId, "正在解析识别结果…")
            }
            AiRecognitionState.SUCCESS -> {
                dismissOcrProgress()
                dismissOcrConfirm()
                // 下一帧再取走结果并切页：确保 Fragment 事务与视图已就绪，且重建期间结果不丢。
                binding.root.post {
                    if (isFinishing || isDestroyed) return@post
                    val now = AiRecognitionManager.snapshot()
                    if (now?.taskId != task.taskId || now.state != AiRecognitionState.SUCCESS) return@post
                    val result = AiRecognitionManager.consumeSuccess(task.taskId) ?: return@post
                    BillImportSession.set(result)
                    openSubPage(importFragment, "核对 AI 识别结果", "importPage")
                    importFragment.loadSession()
                    binding.root.post { importFragment.loadSession() }
                }
            }
            AiRecognitionState.FAILED -> {
                dismissOcrProgress()
                dismissOcrConfirm()
                if (ocrFailureTaskId != task.taskId) {
                    ocrFailureTaskId = task.taskId
                    showOcrFailure(task)
                }
            }
            AiRecognitionState.CANCELLED -> {
                dismissOcrProgress()
                dismissOcrConfirm()
                if (ocrFailureTaskId != task.taskId) {
                    ocrFailureTaskId = task.taskId
                    toast("已取消识别，未上传或已断开请求")
                }
                AiRecognitionManager.acknowledge(task.taskId)
            }
        }
    }

    private fun showOcrProgress(taskId: String, message: String) {
        val existing = ocrProgressDialog
        if (existing?.isShowing == true && ocrProgressTaskId == taskId) {
            existing.setMessage(message)
            return
        }
        existing?.dismiss()
        val dialog = AlertDialog.Builder(this)
            .setTitle("AI 识别")
            .setMessage(message)
            .setCancelable(false)
            .setNegativeButton("取消识别") { _, _ -> AiRecognitionManager.cancel(taskId) }
            .create()
        dialog.setOnDismissListener { if (ocrProgressDialog === dialog) ocrProgressDialog = null }
        ocrProgressDialog = dialog
        ocrProgressTaskId = taskId
        dialog.show()
    }

    private fun dismissOcrProgress() {
        ocrProgressDialog?.dismiss()
        ocrProgressDialog = null
        ocrProgressTaskId = null
    }

    private fun dismissOcrConfirm() {
        ocrConfirmDialog?.dismiss()
        ocrConfirmDialog = null
        ocrConfirmTaskId = null
    }

    /** 上传前确认：保留原有服务商/数据/费用说明，并增加缩略图、分辨率、大小、分段信息。 */
    private fun showOcrConfirm(task: AiRecognitionTask) {
        val prepared = task.prepared ?: return
        val access = resolveAiAccess()
        if (access == null) {
            AiRecognitionManager.cancel(task.taskId)
            return
        }
        val b = DialogOcrConfirmBinding.inflate(layoutInflater)
        b.ocrPreviewImage.setImageBitmap(prepared.thumbnail)
        val sizeText = UpdateManifestCodec.formatBytes(prepared.jpegBytes.toLong())
        b.ocrPreviewMeta.text = "压缩后：${prepared.width} × ${prepared.height} px · JPEG $sizeText" +
            "\n原图：${prepared.originalWidth} × ${prepared.originalHeight} px"
        b.ocrPreviewSegments.text = prepared.segmentation.note
        b.ocrPreviewNotice.text = "本次识别会把账单截图上传至你配置的 AI 服务商（${access.config.providerName}）。\n" +
            "截图包含金额、商户、时间等信息，请确认你信任该服务商。\n" +
            "识别结果可能不准确，请在下一步逐条核对。API 费用由你自行承担。"
        val dialog = AlertDialog.Builder(this)
            .setTitle("上传前确认")
            .setView(b.root)
            .setCancelable(false)
            .setNegativeButton("取消") { _, _ -> AiRecognitionManager.cancel(task.taskId) }
            .setPositiveButton("确认上传并识别", null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (!AiRecognitionManager.confirmAndRecognize(task.taskId, access.config, access.key)) {
                    toast("当前识别任务已失效，请重新选择图片")
                }
                dialog.dismiss()
            }
        }
        dialog.setOnDismissListener {
            if (ocrConfirmDialog === dialog) {
                ocrConfirmDialog = null
                ocrConfirmTaskId = null
            }
        }
        ocrConfirmDialog = dialog
        ocrConfirmTaskId = task.taskId
        dialog.show()
    }

    private fun showOcrFailure(task: AiRecognitionTask) {
        val title = task.errorStage ?: "AI 识别失败"
        val detail = task.errorMessage ?: "未知错误"
        val message = if (task.retryable) {
            "$detail\n\n可手动重试。重试会产生新的 AI 请求和可能的费用，不会自动无限重试。"
        } else detail
        val builder = AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setNegativeButton("关闭") { _, _ -> acknowledgeOcrFailure(task.taskId) }
        if (task.retryable) {
            builder.setPositiveButton("重试") { _, _ ->
                ocrFailureTaskId = null
                val access = resolveAiAccess()
                if (access == null) {
                    AiRecognitionManager.acknowledge(task.taskId)
                } else if (!AiRecognitionManager.retry(task.taskId, access.config, access.key)) {
                    toast("无法重试，请重新选择图片")
                }
            }
        } else {
            builder.setPositiveButton("知道了") { _, _ -> acknowledgeOcrFailure(task.taskId) }
        }
        val dialog = builder.create()
        dialog.setOnCancelListener { acknowledgeOcrFailure(task.taskId) }
        dialog.show()
    }

    private fun acknowledgeOcrFailure(taskId: String) {
        if (ocrFailureTaskId == taskId) ocrFailureTaskId = null
        AiRecognitionManager.acknowledge(taskId)
    }

    private fun cleanupCameraFile() {
        pendingCameraUri = null
        pendingCameraFile?.delete()
        pendingCameraFile = null
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK) {
            if (requestCode == REQ_AI_OCR_CAMERA) {
                cleanupCameraFile()
                if (resultCode == Activity.RESULT_CANCELED) toast("已取消拍照")
            }
            return
        }
        when (requestCode) {
            REQ_EXPORT -> {
                val uri = data?.data ?: return
                val text = pendingExportText ?: return
                val encrypted = pendingExportEncrypted
                writeToUri(uri, text)
                Ledger.addSyncHistory(
                    direction = "export", mode = "export",
                    added = 0, updated = 0, skipped = 0, removed = 0,
                    deviceId = Ledger.deviceId(), exportedAt = nowIso()
                )
                backupFragment.refresh()
                toast(if (encrypted) "备份已导出（已加密）" else "备份已导出")
            }
            REQ_IMPORT -> {
                val uri = data?.data ?: return
                readUri(uri) { text -> handleImportText(text) }
            }
            REQ_IMPORT_BILLS -> {
                val uri = data?.data ?: return
                loadBillImportFile(uri)
            }
            REQ_AI_OCR_GALLERY -> {
                val uri = data?.data
                if (uri == null) {
                    toast("未取得所选图片")
                    return
                }
                startOcrPreparation(uri)
            }
            REQ_AI_OCR_CAMERA -> {
                val uri = pendingCameraUri
                val file = pendingCameraFile
                pendingCameraUri = null
                pendingCameraFile = null
                if (uri == null) {
                    file?.delete()
                    toast("未取得拍照文件")
                    return
                }
                if (file != null) {
                    if (!file.exists()) {
                        toast("未取得拍照文件")
                        return
                    }
                    if (!file.canRead()) {
                        file.delete()
                        toast("无法读取拍照文件，请重新拍照")
                        return
                    }
                    if (file.length() <= 0L) {
                        file.delete()
                        toast("拍照文件为空，请重新拍照")
                        return
                    }
                }
                val readable = runCatching {
                    contentResolver.openInputStream(uri)?.use { true } ?: false
                }.getOrDefault(false)
                if (!readable) {
                    file?.delete()
                    toast("无法读取拍照文件，请重新拍照")
                    return
                }
                startOcrPreparation(uri, file)
            }
        }
    }

    private fun writeToUri(uri: Uri, text: String) {
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
        } catch (e: Exception) {
            toast("写入失败：${e.message}")
        }
    }

    private fun readUri(uri: Uri, onDone: (String) -> Unit) {
        Thread {
            try {
                val text = contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() }
                    ?: ""
                runOnUiThread { onDone(text) }
            } catch (e: Exception) {
                runOnUiThread { toast("读取文件失败：${e.message}") }
            }
        }.start()
    }

    private fun loadBillImportFile(uri: Uri) {
        val (fileName, declaredSize) = queryFileMeta(uri)
        if (declaredSize != null && declaredSize > TableParser.MAX_FILE_BYTES) {
            showImportError("文件超过 20 MB，已取消导入")
            return
        }
        val importContext = buildBillImportContext()
        toast("正在解析账单…")
        Thread {
            var bytes: ByteArray? = null
            try {
                bytes = readBillImportBytes(uri)
                val parsed = BillImporter.parse(
                    bytes = bytes,
                    fileName = fileName,
                    sourceHint = "auto",
                    context = importContext
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    BillImportSession.set(parsed)
                    openSubPage(importFragment, "导入账单", "importPage")
                    importFragment.loadSession()
                }
            } catch (e: ImportFormatException) {
                val payload = bytes?.let {
                    runCatching { AiTableFallback.prepare(it, fileName) }.getOrNull()
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (payload != null) {
                        offerAiTableMapping(payload, fileName, e.message ?: "无法识别表格格式")
                    } else {
                        showImportError(e.message ?: "无法解析该文件")
                    }
                }
            } catch (e: Exception) {
                runOnUiThread {
                    showImportError("读取或解析失败：${e.message ?: e.javaClass.simpleName}")
                }
            }
        }.start()
    }

    private fun offerAiTableMapping(payload: AiTablePayload, fileName: String, error: String) {
        AlertDialog.Builder(this)
            .setTitle("当前表格无法自动识别")
            .setMessage(
                "$error\n\n接下来将使用 AI 分析表格列映射。" +
                    "只会把表头和前 20 行上传到你配置的 AI 服务商，不会上传完整文件；" +
                    "确认后开始上传并等待分析结果，AI 费用由你自行承担。"
            )
            .setNegativeButton("取消", null)
            .setPositiveButton("使用 AI 分析") { _, _ ->
                val access = resolveAiAccess() ?: return@setPositiveButton
                runAiTableMapping(payload, fileName, access)
            }
            .show()
    }

    private fun runAiTableMapping(
        payload: AiTablePayload,
        fileName: String,
        access: AiAccess
    ) {
        val progress = AlertDialog.Builder(this)
            .setMessage("正在让 AI 识别列映射…")
            .setCancelable(false)
            .create()
        progress.show()
        val importContext = buildBillImportContext()
        Thread {
            try {
                val content = AiService.mapTableColumns(
                    access.config, access.key, payload.previewText
                )
                val result = AiTableFallback.buildResult(
                    payload, content, fileName, importContext
                )
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progress.dismiss()
                    BillImportSession.set(result)
                    openSubPage(importFragment, "核对 AI 解析结果", "importPage")
                    importFragment.loadSession()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    progress.dismiss()
                    AlertDialog.Builder(this)
                        .setTitle("AI 表格解析失败")
                        .setMessage(e.message ?: e.javaClass.simpleName)
                        .setPositiveButton("知道了", null)
                        .show()
                }
            }
        }.start()
    }

    private fun buildBillImportContext(): ImportContext {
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

    private fun readBillImportBytes(uri: Uri): ByteArray {
        val input = contentResolver.openInputStream(uri)
            ?: throw ImportFormatException("无法读取所选文件")
        input.use { stream ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0L
            while (true) {
                val n = stream.read(buffer)
                if (n < 0) break
                total += n
                if (total > TableParser.MAX_FILE_BYTES) {
                    throw ImportFormatException("文件超过 20 MB，已取消导入")
                }
                out.write(buffer, 0, n)
            }
            return out.toByteArray()
        }
    }

    private fun queryFileMeta(uri: Uri): Pair<String, Long?> {
        var name = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "导入账单"
        var size: Long? = null
        try {
            contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null, null, null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        name = cursor.getString(nameIndex).ifBlank { name }
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (_: Exception) {
            // 部分文件提供方不返回元数据，读取时仍会按 20 MB 实际上限拦截。
        }
        return name to size
    }

    private fun showImportError(message: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("无法导入")
            .setMessage(message)
            .setPositiveButton("知道了", null)
            .show()
    }

    /* ---------- 导入流程 ---------- */

    private fun handleImportText(text: String) {
        if (text.isBlank()) {
            toast("文件是空的")
            return
        }
        val parsed = try {
            Backup.parseBackupText(text)
        } catch (e: Exception) {
            toast(e.message ?: "导入失败")
            return
        }
        when (parsed) {
            is Backup.Parsed.Plain -> verifyAndPreview(parsed.data, parsed.checksum, parsed.meta)
            is Backup.Parsed.Encrypted -> promptImportPassword(parsed)
        }
    }

    private fun promptImportPassword(parsed: Backup.Parsed.Encrypted) {
        val dialogView = layoutInflater.inflate(R.layout.dialog_unlock, null)
        val input = dialogView.findViewById<EditText>(R.id.unlockPwdInput)
        val dialog = AlertDialog.Builder(this)
            .setView(dialogView)
            .create()
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)

        var showing = false
        dialogView.findViewById<android.widget.ImageView>(R.id.btnTogglePwd).setOnClickListener {
            showing = !showing
            input.inputType = if (showing) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            input.setSelection(input.text.length)
        }
        dialogView.findViewById<android.widget.Button>(R.id.btnUnlockCancel)
            .setOnClickListener { dialog.dismiss() }
        dialogView.findViewById<android.widget.Button>(R.id.btnUnlockOk).setOnClickListener {
            dialog.dismiss()
            unlockInBackground(parsed, input.text.toString())
        }
        dialog.show()
    }

    private fun unlockInBackground(parsed: Backup.Parsed.Encrypted, password: String) {
        Thread {
            try {
                val (data, checksum) = Backup.unlock(parsed, password)
                runOnUiThread { verifyAndPreview(data, checksum, parsed.meta) }
            } catch (e: Exception) {
                runOnUiThread { toast("密码不对，请重试") }
            }
        }.start()
    }

    private fun verifyAndPreview(data: JsonElement, checksum: String, meta: JsonObject) {
        if (checksum.isNotEmpty()) {
            val cs = Backup.checksumOf(Backup.canonicalDataString(data))
            if (cs != checksum) {
                toast("文件校验失败，可能传输中损坏，请重新传输")
                return
            }
        }
        ImportPreviewDialogFragment.newInstance(data, meta)
            .show(supportFragmentManager, "importPreview")
    }

    fun importDone(counts: Backup.PlanCounts, mode: String) {
        val suffix = when {
            mode == "overwrite" -> " · 删除 ${counts.removed}"
            else -> " · 跳过 ${counts.skipped}"
        }
        toast("导入完成：新增 ${counts.added} · 更新 ${counts.updated}$suffix")
        refreshAll()
    }

    fun importFailed(msg: String) {
        toast("导入失败：$msg")
    }

    fun metaDeviceText(meta: JsonObject): String {
        val device = meta["deviceId"]?.jsonPrimitive?.contentOrNull?.take(8) ?: "另一台设备"
        val exportedAt = meta["exportedAt"]?.jsonPrimitive?.contentOrNull ?: ""
        val time = if (exportedAt.isNotEmpty()) fmtDateTime(exportedAt) else "未知"
        return "备份来自设备 $device · 导出时间 $time"
    }
}
