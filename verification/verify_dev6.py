"""dev6 SQL 等价与源码接线检查；不替代 Android D6.1-D6.10 真机/真实安装验收。"""
from pathlib import Path
import json
import re
import sqlite3
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "androidApp" / "app"
MAIN = APP / "src" / "main"
JAVA = MAIN / "java" / "com" / "xiaozhangben" / "ledger"
checks = 0


def check(value: bool, name: str) -> None:
    global checks
    if not value:
        raise AssertionError(name)
    checks += 1
    print(f"[通过] {name}")


# XML 实际解析。
xmls = list((MAIN / "res").rglob("*.xml")) + [MAIN / "AndroidManifest.xml"]
for path in xmls:
    ET.parse(path)
check(True, f"{len(xmls)} 个 XML/Manifest 均可解析")

ledger = (JAVA / "data" / "Ledger.kt").read_text(encoding="utf-8")
for api in ("batchSetCategory", "batchSetAccount", "batchDelete", "reorderTransactions",
            "reorderAccounts", "budgetOf", "setBudget", "setBudgets", "clearMonthBudgets", "currentBudgetView"):
    check(f"fun {api}" in ledger, f"Ledger 提供 {api}")
check("barPercent: Int get() = percent.coerceIn(0, 100)" in ledger, "预算进度宽度夹紧 0..100")
check("BigInteger" in ledger, "预算百分比避免 Long 乘法溢出")
check("val expected = visibleTransactions" in ledger and "val merged = allDay.map" in ledger,
      "同日排序强制完整域并合并其他账本隐藏项")
check("substr(key,1,7)" in ledger, "覆盖恢复清除旧预算避免串账")
check('"budget:$bookId:%d-%02d"' in ledger, "预算 key 使用全局空段与账本 ID")

bills = (JAVA / "ui" / "BillsFragment.kt").read_text(encoding="utf-8")
for token in ("selectedIds", "ItemTouchHelper", "notifyItemMoved", "reorderTransactions",
              "commitSelection", "applyTransactionEdits", "Int.MAX_VALUE"):
    check(token in bills, f"账单批量/拖动接线 {token}")
check("canUseDrag" in bills and "filters == Filters()" in bills,
      "搜索或筛选时禁止部分集合拖动")
accounts = (JAVA / "ui" / "AccountsFragment.kt").read_text(encoding="utf-8")
check("ItemTouchHelper" in accounts and "reorderAccounts" in accounts and "notifyItemMoved" in accounts,
      "账户拖动与持久化已接线")

book_page = (JAVA / "ui" / "BookManageFragment.kt").read_text(encoding="utf-8")
backup_page = (JAVA / "ui" / "BackupFragment.kt").read_text(encoding="utf-8")
budget_page = (JAVA / "ui" / "BudgetFragment.kt").read_text(encoding="utf-8")
check("class BookManageFragment : Fragment" in book_page, "账本管理是 Fragment 页面")
check("class BackupFragment : Fragment" in backup_page, "数据备份是 Fragment 页面")
check("class BudgetFragment : Fragment" in budget_page, "预算设置是 Fragment 页面")
check("parseYuanToCents" in budget_page and "toDoubleOrNull" not in budget_page,
      "预算使用字符串整数金额解析")
check("Ledger.setBudgets" in budget_page and "Ledger.clearMonthBudgets" in budget_page,
      "预算保存与清除均使用整体事务 API")
settings = (JAVA / "ui" / "SettingsFragment.kt").read_text(encoding="utf-8")
check("openBooks()" in settings and "openBackup()" in settings and "openBudget()" in settings,
      "设置入口统一打开子页面")
check("BookManageDialogFragment(" not in settings and "showBackupDialog()" not in settings,
      "设置页不再打开账本/备份主弹窗")
check("openHelpPage()" in settings and "openAboutPage()" in settings,
      "帮助和关于也统一为子页面")
check(not (JAVA / "ui" / "BookManageDialogFragment.kt").exists() and
      not (JAVA / "ui" / "BackupDialogFragment.kt").exists(),
      "旧账本/备份主弹窗实现已移除")
home = (JAVA / "ui" / "HomeFragment.kt").read_text(encoding="utf-8")
stats = (JAVA / "ui" / "StatsFragment.kt").read_text(encoding="utf-8")
check("currentBudgetView" in home and "barPercent" in home, "首页预算使用夹紧进度")
check("renderBudgetCard" in stats and "currentBudgetView" in home and "barPercent" in home,
      "统计复用首页预算渲染与夹紧进度")
check("private fun renderSelectedBudget" in stats and
      "renderSelectedBudget()" in stats and
      "year = y" in stats and "month = m" in stats and
      "showSystemMonth = true" in stats,
      "统计页预算跟随当前浏览月份")
check(stats.count("binding.budgetCard.visibility = View.GONE") >= 2 and
      '"day" ->' in stats and '"year" ->' in stats and
      '月预算 · ${currentYear}年${currentMonth}月' in home,
      "统计日/年视图隐藏预算卡，月视图显示浏览年月")
check("renderCurrentBudget" not in stats,
      "统计页不再固定渲染系统当前月预算")

gradle = (APP / "build.gradle.kts").read_text(encoding="utf-8")
check('versionCode = 560' in gradle and 'versionName = "6.0.0-dev6"' in gradle,
      "版本为 6.0.0-dev6 / 560")
main_texts = "\n".join(
    path.read_text(encoding="utf-8")
    for path in list((MAIN / "java").rglob("*.kt")) + list((MAIN / "res").rglob("*.xml"))
)
check("6.0.0-dev5" not in main_texts and "versionCode 550" not in main_texts and
      "6.0.0-dev6" in (JAVA / "ui" / "InfoPageFragment.kt").read_text(encoding="utf-8") and
      "6.0.0-dev6(560)" in (MAIN / "res" / "layout" / "fragment_settings.xml").read_text(encoding="utf-8"),
      "关于与设置页不残留 dev5，显示 dev6(560)")

# SQLite 实际执行：第二条更新失败，第一条也必须回滚。
db = sqlite3.connect(":memory:")
db.executescript("""
CREATE TABLE transactions (
 id TEXT PRIMARY KEY, kind TEXT NOT NULL, amount INTEGER NOT NULL,
 categoryId TEXT NOT NULL, fromAccountId TEXT NOT NULL, toAccountId TEXT NOT NULL,
 date TEXT NOT NULL, ledgerId TEXT NOT NULL, sort INTEGER NOT NULL,
 createdAt TEXT NOT NULL, updatedAt TEXT NOT NULL);
CREATE TABLE settings(key TEXT PRIMARY KEY, value TEXT NOT NULL);
CREATE TRIGGER force_second_failure BEFORE UPDATE ON transactions
 WHEN OLD.id='t2' BEGIN SELECT RAISE(FAIL, 'forced failure'); END;
""")
rows = [
    ("t1", "expense", 250000, "old", "a1", "", "2026-12-01", "book_default", 0, "2026-12-01T03:00:00Z", "old"),
    ("t2", "expense", 70000, "old", "a1", "", "2026-12-01", "book_default", 0, "2026-12-01T02:00:00Z", "old"),
    ("t3", "expense", 10000, "old", "a1", "", "2026-12-01", "book_default", 0, "2026-12-01T01:00:00Z", "old"),
]
db.executemany("INSERT INTO transactions VALUES (?,?,?,?,?,?,?,?,?,?,?)", rows)
db.commit()
try:
    db.execute("BEGIN")
    db.execute("UPDATE transactions SET categoryId='new',updatedAt='new' WHERE id='t1'")
    db.execute("UPDATE transactions SET categoryId='new',updatedAt='new' WHERE id='t2'")
    db.commit()
except sqlite3.DatabaseError:
    db.rollback()
check(db.execute("SELECT categoryId,updatedAt FROM transactions WHERE id='t1'").fetchone() == ("old", "old"),
      "批量第二条失败时第一条同步回滚")

db.execute("DROP TRIGGER force_second_failure")
db.execute("UPDATE transactions SET sort=2 WHERE id='t1'")
db.execute("UPDATE transactions SET sort=1 WHERE id='t2'")
ordered = [r[0] for r in db.execute("""
 SELECT id FROM transactions ORDER BY date DESC,
 CASE WHEN sort=0 THEN 2147483647 ELSE sort END ASC, createdAt DESC
""")]
check(ordered == ["t2", "t1", "t3"], "手动 sort 优先且 sort=0 老数据保持 createdAt 倒序")
db.commit()

# 单账本新顺序替换全局槽位：其他账本隐藏项保留位置，全部 sort 唯一。
all_day = ["A1", "B1", "A2", "B2", "A3"]
selected_order = iter(["A3", "A1", "A2"])
selected_ids = {"A1", "A2", "A3"}
merged = [next(selected_order) if item in selected_ids else item for item in all_day]
check(merged == ["A3", "B1", "A1", "B2", "A2"] and
      merged[1] == "B1" and merged[3] == "B2" and len(set(merged)) == 5,
      "单账本排序保留其他账本隐藏项槽位且全量 ID 不重复")

# 预算存储和双轨解析等价验证。
db.execute("""CREATE TRIGGER fail_budget_write BEFORE INSERT ON settings
 WHEN NEW.key='budget:book_default:2026-12' BEGIN SELECT RAISE(FAIL, 'forced budget failure'); END""")
try:
    db.execute("BEGIN")
    db.execute("INSERT INTO settings VALUES ('budget::2026-12','300000')")
    db.execute("INSERT INTO settings VALUES ('budget:book_default:2026-12','200000')")
    db.commit()
except sqlite3.DatabaseError:
    db.rollback()
check(db.execute("SELECT COUNT(*) FROM settings").fetchone()[0] == 0,
      "预算第二项写入失败时第一项同步回滚")
db.execute("DROP TRIGGER fail_budget_write")

# 正常预算样本。
db.execute("INSERT INTO settings VALUES ('budget::2026-12','300000')")
db.execute("INSERT INTO settings VALUES ('budget:book_default:2026-12','200000')")
db.commit()
global_budget = int(db.execute("SELECT value FROM settings WHERE key='budget::2026-12'").fetchone()[0])
book_budget = int(db.execute("SELECT value FROM settings WHERE key='budget:book_default:2026-12'").fetchone()[0])
spent = 250000
check(global_budget - spent == 50000 and spent * 100 // global_budget == 83,
      "全局预算 3000、已花 2500：剩余 500 / 83%")
spent = 320000
check(spent - global_budget == 20000 and max(0, min(100, spent * 100 // global_budget)) == 100,
      "超支 200 且绘制进度夹紧 100%")
check(book_budget == 200000, "账本预算独立于全局预算")
prefix = "budget:book_default:"
db.execute("DELETE FROM settings WHERE substr(key,1,?)=?", (len(prefix), prefix))
check(db.execute("SELECT COUNT(*) FROM settings WHERE key='budget:book_default:2026-12'").fetchone()[0] == 0 and
      db.execute("SELECT COUNT(*) FROM settings WHERE key='budget::2026-12'").fetchone()[0] == 1,
      "删除账本只清理该账本预算并保留全局预算")

# D0：记账页编辑态与默认账户跟随。
add_page = (JAVA / "ui" / "AddFragment.kt").read_text(encoding="utf-8")
main_activity = (JAVA / "ui" / "MainActivity.kt").read_text(encoding="utf-8")
check("fun startNew()" in add_page and "editTxId = null" in add_page and "resetForm()" in add_page,
      "新增 startNew 可把编辑态复位为新建态")
check("rejectGlobalNew" not in add_page and
      "picked ?: current ?: Ledger.defaultBook()?.id.orEmpty()" in add_page and
      "Ledger.currentBookId =" not in add_page,
      "全局视图可新增，默认账本仅用于表单且不改全局状态")
check("Ledger.saveTransaction(formKind, amount, selectedCategoryId, fromAccId, \"\", formDate, note, editTxId, bookId)"
      in add_page,
      "全局视图新增流水显式写入表单所选账本")
check("if (editTxId != null && _binding != null) resetForm()" not in add_page,
      "onHiddenChanged 不重置编辑态或新建草稿")
check("private var userPickedFromAcc = false" in add_page and
      "private var userPickedToAcc = false" in add_page,
      "记录用户是否手动选择转出/转入账户")
check("userPickedFromAcc = true" in add_page and "userPickedToAcc = true" in add_page,
      "用户点选账户时设置手选标记")
check(add_page.count("userPickedFromAcc = false") >= 2 and
      add_page.count("userPickedToAcc = false") >= 2,
      "resetForm 与 startEdit 均复位手选标记")
check("if (!userPickedFromAcc || fromAccId !in ids) fromAccId = defId" in add_page and
      "if (!userPickedToAcc || toAccId !in ids) toAccId = defId" in add_page,
      "新建态未手选账户时跟随排序第一的默认账户")
check("if (fromAccId !in ids) fromAccId = defId" in add_page and
      "if (toAccId !in ids) toAccId = defId" in add_page,
      "编辑态只在原账户被删除时回退默认账户")
check('binding.btnSave.text = if (editTxId != null) "保存修改" else "记一笔"' in add_page,
      "保存按钮文案仍跟随新建/编辑模式")
check('binding.fabAdd.setOnClickListener {' in main_activity and
      'showAddActionMenu()' in main_activity and
      'private fun showAddActionMenu()' in main_activity and
      'sheet.actionManual.setOnClickListener' in main_activity and
      'sheet.actionAiOcr.setOnClickListener' in main_activity and
      'selectTab(Tab.ADD)' in main_activity and
      'addFragment.startNew()' in main_activity and
      'startAiOcr()' in main_activity,
      "底部加号弹出“手动填写 / AI 识别截图”菜单")
check('if (tag == "importPage") View.GONE else View.VISIBLE' in main_activity and
      'binding.fabAdd.visibility =\n            if (tag == "importPage")' in main_activity,
      "设置子页面保留加号，导入核对页隐藏")
check("onSaveInstanceState" not in add_page,
      "编辑态不写入保存实例，进程重建不会残留编辑事务")
check("userPickedBook" in add_page and
      "picked ?: current ?: Ledger.defaultBook()" in add_page,
      "新建账本未手选时跟随当前账本，手选后保留")
home_kt = (JAVA / "ui" / "HomeFragment.kt").read_text(encoding="utf-8")
check("btnBookSwitcher" not in home_kt and "showBookPicker" not in home_kt,
      "首页独立账本卡和旧切换逻辑已移除")
check("binding.toolbar.setOnClickListener" in main_activity and
      "showBookSwitcher()" in main_activity and
      "binding.toolbar.title = \"${currentBookName()} ▾\"" in main_activity and
      "当前账本：" in main_activity and "if (!inSubPage) showBookSwitcher()" in main_activity and
      "private fun applyMainToolbar()" in main_activity,
      "所有主页面共享顶栏显示当前账本并可点击切换")
book_picker = add_page[add_page.index("private fun showBookPicker"):add_page.index("private fun showDatePicker")]
check("BottomSheetDialog" in book_picker and "R.layout.dialog_account_picker" in book_picker and
      '"选择账本"' in book_picker and "userPickedBook = true" in book_picker,
      "账本下拉复用账户选择的底部弹层")
add_tree = ET.parse(MAIN / "res" / "layout" / "fragment_add.xml")
android_ns = "{http://schemas.android.com/apk/res/android}"
add_ids = {
    elem.attrib.get(android_ns + "id"): elem
    for elem in add_tree.iter()
    if android_ns + "id" in elem.attrib
}
book_row = add_ids.get("@+id/bookRow")
book_value = add_ids.get("@+id/bookValue")
check("@+id/bookLabel" not in add_ids and book_row is not None and book_value is not None and
      book_row.attrib.get(android_ns + "clickable") == "true" and
      book_value.attrib.get(android_ns + "gravity") == "start" and
      "@+id/bookArrow" in add_ids and
      book_row.attrib.get(android_ns + "background") == "@drawable/bg_card",
      "账本卡直接显示账本名、左对齐白卡并带可点下拉箭头")
bills_tree = ET.parse(MAIN / "res" / "layout" / "fragment_bills.xml")
bills_ids = {
    elem.attrib.get(android_ns + "id"): elem
    for elem in bills_tree.iter()
    if android_ns + "id" in elem.attrib
}
check("@+id/selectionTopBar" in bills_ids and
      all(tag in bills_ids for tag in ("@+id/btnSelectionCancel", "@+id/tvSelectionCount",
                                       "@+id/btnSelectionAll")) and
      all(bills_ids[tag].tag == "TextView" for tag in
          ("@+id/btnSelectionCancel", "@+id/tvSelectionCount", "@+id/btnSelectionAll")),
      "取消、已选数量、全选改为列表外固定 TextView 工具条")
check("SELECTION_COUNT_TAG" not in bills and "bindTitleRow" not in bills and
      "binding.selectionTopBar.visibility" in bills and
      "binding.tvSelectionCount.text" in bills,
      "多选控制不再随列表头部滚走，固定工具条已接线")
check("private fun canUseDrag(): Boolean = filters == Filters()" in bills and
      "if (!selectionActive) onLongPress(tx.id)" in bills and
      "onStartDrag(holder)" in bills and
      "b.txIcon.setOnLongClickListener" in bills and
      "if (date != null && activeDragReady && activeDragMoved)" in bills,
      "长按整行可进入多选并拖动，选择模式同样允许同日排序")

# dev4：本地 CSV/XLSX 导入。
table = (JAVA / "util" / "TableParsing.kt").read_text(encoding="utf-8")
for token in ("ZipInputStream", "xl/workbook.xml", "xl/_rels/workbook.xml.rels",
              "xl/sharedStrings.xml", "inlineStr", "disallow-doctype-decl"):
    check(token in table, f"零依赖解析器包含 {token}")
check("sheet1.xml" not in table, "工作表路径由 workbook 与 rels 解析，不硬编码 sheet1.xml")
for limit in ("20L * 1024 * 1024", "50L * 1024 * 1024", "100L * 1024 * 1024",
              "200_000", "50_000", "500_000"):
    check(limit in table, f"导入资源上限包含 {limit}")
check("toDouble" not in table, "表格解析不使用 Double")
bill_import = (JAVA / "util" / "BillImport.kt").read_text(encoding="utf-8")
for token in ("微信支付账单明细", "支付宝交易记录明细查询", "交易时间", "金额(元)",
              "Excel 日期格式", "parseYuanToCents", "duplicateKey", "suspectedDuplicate",
              "sourceHint == \"wechat\"", "sourceHint == \"alipay\""):
    check(token in bill_import, f"账单导入映射包含 {token}")
check("toDouble" not in bill_import, "账单映射金额不使用 Double")
check("cents < 0" in bill_import and
      'if (cents < 0) "income" else "expense"' in bill_import and
      'if (cents < 0) "expense" else "income"' in bill_import,
      "负数金额按反向收支处理而非取绝对值")
check("rawDirection" in bill_import and "PendingDirection" in bill_import,
      "无法判断方向时进入待指定状态")
backup = (JAVA / "util" / "Backup.kt").read_text(encoding="utf-8")
check("fun autoBackup(): Boolean" in backup and "catch (e: Exception)" in backup,
      "自动备份返回成功或失败，调用方可强制检查")
ledger = (JAVA / "data" / "Ledger.kt").read_text(encoding="utf-8")
check("fun importTransactions(" in ledger, "数据层提供批量导入事务入口")
import_body = ledger[ledger.index("fun importTransactions("):]
check("if (!Backup.autoBackup())" in import_body, "导入写库前强制自动备份并检查结果")
check(import_body.index("if (!Backup.autoBackup())") <
      import_body.index("transaction {") < import_body.index("addSyncHistory("),
      "备份先于单事务写入，同步历史在同一事务内")
check("rows.forEach(::putTransaction)" in import_body and
      "require(row.amount > 0L)" in import_body and
      "require(category != null && category.kind == row.kind)" in import_body,
      "导入逐行校验金额与分类并使用整体事务")
settings = (JAVA / "ui" / "SettingsFragment.kt").read_text(encoding="utf-8")
check("binding.rowImport.setOnClickListener { showImportSources() }" in settings and
      "微信账单（CSV）" in settings and "支付宝账单（CSV）" in settings and
      "通用表格（xlsx / csv）" in settings,
      "设置页数据导入弹出来源选择且三条路径齐全")
check("startBillImport" in main_activity and "REQ_IMPORT_BILLS" in main_activity and
      "BillImporter.parse" in main_activity and "readBillImportBytes" in main_activity,
      "MainActivity 接通文件选择、20MB 读取上限和统一解析入口")
check("openSubPage(importFragment, \"导入账单\", \"importPage\")" in main_activity and
      "\"importPage\" -> importFragment" in main_activity,
      "解析结果进入统一导入确认子页面")
import_ui = (JAVA / "ui" / "ImportPreviewFragment.kt").read_text(encoding="utf-8")
for token in ("BillImportSession", "selected: Boolean = !candidate.suspectedDuplicate",
              "Ledger.defaultBook()", "showPendingPicker", "showReport", "疑似重复"):
    check(token in import_ui, f"导入确认页包含 {token}")
check("onHiddenChanged" in import_ui and "loadCurrentSession" in import_ui and
      "loadedRevision" in import_ui and "BillImportSession.revision" in import_ui,
      "导入页每次显示按会话版本重新装载，避免复用旧列表")
check("fun releaseSessionData()" in import_ui and
      "clearBillImportSession()" in main_activity and
      "importFragment.releaseSessionData()" in main_activity,
      "离开导入页释放解析结果，避免常驻 Fragment 保留大列表")
check("contextForImport = null" in import_ui,
      "释放导入会话时同时清空重复键与账户分类上下文")
check("commitState" in import_ui and "beginImport()" in import_ui and
      "finishImport(" in import_ui and "selectedSourceRows" in import_ui,
      "导入会话提供幂等提交状态并保留用户选择")
check("canInteract" in import_ui and "btnResolvePending.isEnabled = !busy" in import_ui and
      "importDone = BillImportSession.isDone()" in import_ui,
      "导入中或已完成后锁定勾选、方向指定和确认按钮")
check("requestCloseSubPage" in main_activity and "isImportRunning()" in main_activity and
      "导入正在写入数据库，请稍候" in main_activity,
      "导入写库期间拦截返回、顶栏和底部导航")
check('dbHasRow("ledgers", bookId)' in ledger and "dbCategoryKind(" in import_body and
      'dbHasRow("accounts", accountId)' in import_body,
      "导入写事务内再次校验账本、分类和账户引用")
check("totalCells > MAX_TABLE_CELLS" in table and
      "records.size >= MAX_TABLE_ROWS" in table,
      "CSV 在构造记录时即时执行行列上限，不先积攒全部记录")
check("timeSuffix" in bill_import and "2[0-3]" in bill_import and
      "hasWechatColumns" in bill_import,
      "日期时间后缀与微信特征列使用严格识别")
check("if (isFinishing || isDestroyed) return" in
      main_activity[main_activity.index("private fun showImportError"):],
      "文件解析失败弹框前检查 Activity 已销毁")
check("BillImportSession.set(parsed)" in main_activity and "importFragment.loadSession()" in main_activity,
      "新解析结果写入会话并主动装载导入页")
backup_page = (JAVA / "ui" / "BackupFragment.kt").read_text(encoding="utf-8")
check('h.mode.startsWith("bill_import_")' in backup_page and
      'billImport -> "账单导入"' in backup_page,
      "同步历史将账单导入与备份覆盖区分显示")
preview_tree = ET.parse(MAIN / "res" / "layout" / "fragment_import_preview.xml")
android_ns = "{http://schemas.android.com/apk/res/android}"
preview_by_id = {
    elem.attrib.get(android_ns + "id"): elem
    for elem in preview_tree.iter()
    if android_ns + "id" in elem.attrib
}
check(preview_by_id.get("@+id/btnImportConfirm") is not None and
      preview_by_id["@+id/btnImportConfirm"].tag == "TextView" and
      preview_by_id.get("@+id/btnImportCancel") is not None and
      preview_by_id["@+id/btnImportCancel"].tag == "TextView",
      "导入按钮使用 TextView")
check(not any(elem.tag == "Button" or elem.tag.endswith("MaterialButton")
              for elem in preview_tree.iter()),
      "导入确认页不使用 Material Button")
item_tree = ET.parse(MAIN / "res" / "layout" / "item_import_candidate.xml")
check(any(elem.tag == "CheckBox" for elem in item_tree.iter()),
      "导入明细提供逐条勾选")
check("bg_import_duplicate" in item_tree.getroot().get(android_ns + "background", "") or
      (MAIN / "res" / "drawable" / "bg_import_duplicate.xml").exists(),
      "疑似重复高亮资源存在")

# dev5 开头 UI 修正。
account_tree = ET.parse(MAIN / "res" / "layout" / "item_account.xml")
account_ids = {
    elem.attrib.get("{http://schemas.android.com/apk/res/android}id")
    for elem in account_tree.iter()
    if "{http://schemas.android.com/apk/res/android}id" in elem.attrib
}
check("@+id/btnAccUp" not in account_ids and "@+id/btnAccDown" not in account_ids,
      "账户卡已删除上下移动按钮")
check("btnAccUp" not in accounts and "btnAccDown" not in accounts and
      "private fun moveAccount(" not in accounts,
      "账户 Fragment 不再接线上下移动")
check("setupCategoryDrag" in accounts and "reorderCategories" in accounts and
      "CategoryAdapter.VH" in accounts and "catAdapter.idsInOrder()" in accounts,
      "分类列表已接 ItemTouchHelper 拖动并持久化")
check("fun reorderCategories" in ledger and "分类排序保存失败" in ledger,
      "数据层提供分类顺序原子保存")
tx_layout = (MAIN / "res" / "layout" / "item_tx.xml").read_text(encoding="utf-8")
check(re.search(r'android:id="@\+id/txCheck"[\s\S]{0,180}?android:layout_width="20dp"[\s\S]{0,80}?android:layout_height="20dp"',
                tx_layout) is not None,
      "账单多选圆圈/勾已缩为 20dp（原 28dp，面积近似减半）")

# dev5 联网与安全。
manifest = (MAIN / "AndroidManifest.xml").read_text(encoding="utf-8")
check('android.permission.INTERNET' in manifest, "Manifest 已加入 INTERNET 权限")
check("REQUEST_INSTALL_PACKAGES" in manifest, "已加入应用内更新安装包权限")
check("androidx.core.content.FileProvider" in manifest and "@xml/file_paths" in manifest,
      "拍照与更新共用 FileProvider")
settings = (JAVA / "ui" / "SettingsFragment.kt").read_text(encoding="utf-8")
settings_layout = (MAIN / "res" / "layout" / "fragment_settings.xml").read_text(encoding="utf-8")
check("@+id/rowAiOcr" not in settings_layout and
      "binding.rowAiOcr" not in settings and
      "@+id/actionManual" in (MAIN / "res" / "layout" / "dialog_add_action.xml").read_text(encoding="utf-8") and
      "@+id/actionAiOcr" in (MAIN / "res" / "layout" / "dialog_add_action.xml").read_text(encoding="utf-8"),
      "AI 识别截图入口已从设置移到加号气泡菜单")
check("openAiSettings()" in settings and "@+id/rowAi" in settings_layout,
      "设置页 AI 接口设置入口已接线")
main_activity = (JAVA / "ui" / "MainActivity.kt").read_text(encoding="utf-8")
check("aiSettingsFragment = AiSettingsFragment()" in main_activity and
      'openSubPage(aiSettingsFragment, "AI 接口设置", "aiPage")' in main_activity,
      "AI 接口设置注册为统一设置子页面")
http = (JAVA / "util" / "Http.kt").read_text(encoding="utf-8")
for token in ("HttpURLConnection", "CONNECT_TIMEOUT_MS = 10_000", "READ_TIMEOUT_MS = 30_000",
              "UnknownHostException", "SocketTimeoutException", "disconnect()"):
    check(token in http, f"Http 工具包含 {token}")
check("Log." not in http, "Http 工具不打印请求/响应日志")
secure = (JAVA / "util" / "SecureStore.kt").read_text(encoding="utf-8")
for token in ("AndroidKeyStore", '"xzb_ai_key"', "AES/GCM/NoPadding", "setKeySize(256)",
              "SecretResult.KeyUnavailable", "SecretResult.DecryptionFailed",
              "Base64.NO_WRAP", "Ledger.putSetting", "Ledger.deleteSetting"):
    check(token in secure, f"SecureStore 包含 {token}")
check("Log." not in secure and "println" not in secure,
      "SecureStore 不打印 Key 或密文")
ai_ui = (JAVA / "ui" / "AiSettingsFragment.kt").read_text(encoding="utf-8")
ai_layout = (MAIN / "res" / "layout" / "fragment_ai_settings.xml").read_text(encoding="utf-8")
ai_all = ai_ui + "\n" + ai_layout
for token in ("测试连接", "保存配置", "清除 API Key", "SecureStore.mask",
              "API Key 已失效（重装或系统变更），请重新填写",
              "API Key 数据异常，请重新填写", "尚未配置 AI 接口"):
    check(token in ai_all, f"AI 配置页包含 {token}")
check("AiConfigStore.presets" in ai_ui and "aiBaseUrlInput" in ai_ui and
      "aiModelInput" in ai_ui, "AI 配置页提供服务商预设且地址/模型可编辑")
backup = (JAVA / "util" / "Backup.kt").read_text(encoding="utf-8")
check("DataPayload(Ledger.accounts, Ledger.categories, Ledger.transactions, Ledger.books)" in backup and
      "ai_api_key_enc" not in backup,
      "备份只导出账本数据，不含 ai_api_key_enc")
help_text = (JAVA / "ui" / "InfoPageFragment.kt").read_text(encoding="utf-8")
check("每次冷启动会用已保存的更新源自动检查一次" in help_text and
      "冷启动自动检查更新" in help_text and
      "AI 功能发送前都会弹窗确认" in help_text and
      "卸载或清除数据会删除账本" in help_text,
      "帮助页隐私说明已更新为冷启动自动检查的真实联网行为")

# OCR 与 AI 表格。
ai_image = (JAVA / "util" / "AiImage.kt").read_text(encoding="utf-8")
check("val boundsStream = resolver.openInputStream(uri)" in ai_image and
      "boundsStream.use { BitmapFactory.decodeStream(it, null, bounds) }" in ai_image and
      "resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }" not in ai_image,
      "OCR 预览解码不再把 inJustDecodeBounds 的 null 当打开失败")
check("MAX_EDGE = 1536" in ai_image and "JPEG_QUALITY = 85" in ai_image and
      "Base64.NO_WRAP" in ai_image, "截图压缩为最长边 1536、JPEG 85 后 Base64")
check("ACTION_IMAGE_CAPTURE" in main_activity and "ACTION_OPEN_DOCUMENT" in main_activity and
      "REQ_AI_OCR_CAMERA" in main_activity and "FileProvider.getUriForFile" in main_activity,
      "截图 OCR 提供相册与拍照入口")
check("本次识别会把账单截图上传至你配置的 AI 服务商" in main_activity and
      "确认上传并识别" in main_activity and "API 费用由你自行承担" in main_activity,
      "OCR 上传前显示服务商与费用确认，且可取消")
check("AiImage.compressToJpegBase64" in main_activity and
      "AiService.recognizeImage" in main_activity and "AiOcrParser.parse" in main_activity,
      "OCR 完成本地压缩、AI 请求和严格 JSON 归一化")
ocr_parser = (JAVA / "util" / "AiOcrParser.kt").read_text(encoding="utf-8")
check("parseYuanToCents" in ocr_parser and "toDouble" not in ocr_parser,
      "AI OCR 金额仍使用字符串到分转换")
check("selectedSourceRows" in import_ui and
      "loaded.format == ImportFormatKind.AI_OCR" in import_ui,
      "AI OCR 结果默认不勾选，重复项同样不勾")
check("importCandidateEdit" in
      (MAIN / "res" / "layout" / "item_import_candidate.xml").read_text(encoding="utf-8") and
      "importAccountRow" in (MAIN / "res" / "layout" / "fragment_import_preview.xml").read_text(encoding="utf-8") and
      "importAccountValue" in (MAIN / "res" / "layout" / "fragment_import_preview.xml").read_text(encoding="utf-8"),
      "AI 核对页账本下方提供统一账户并保留逐条编辑")
check("binding.importAccountRow.setOnClickListener { showAccountPicker() }" in import_ui and
      'setTitle("选择统一账户")' in import_ui,
      "统一账户选择器已接线")
check("private fun applyAccountToAllRows" in import_ui and
      "private fun reevaluateAiDuplicates" in import_ui and
      "duplicateKeysForBook" in import_ui and
      "candidateDuplicateKey" in import_ui,
      "AI 核对页统一账户并支持按账本重新查重")
check("reevaluateAiDuplicates()" in import_ui and
      "已切换账本，重新检测到" in import_ui and
      "已统一切换账户，重新检测到" in import_ui,
      "换账本/换账户都会重新检测重复")
check("var selectedAccountId: String = \"\"" in import_ui and
      "BillImportSession.selectedAccountId" in import_ui,
      "统一账户选择可在核对会话中保留")
check("@+id/btnImportSelectAll" in
      (MAIN / "res" / "layout" / "fragment_import_preview.xml").read_text(encoding="utf-8") and
      "items.forEach { it.selected = true }" in import_ui and
      "BillImportSession.selectedSourceRows = mutableSetOf()" in import_ui,
      "AI 结果默认不勾选但核对页提供全选/清空")
edit_ui = (JAVA / "ui" / "ImportPreviewFragment.kt").read_text(encoding="utf-8")
check("private fun editCandidate" in edit_ui and "normalizeDateOrNull" in edit_ui and
      "DialogEditImportCandidateBinding" in edit_ui,
      "核对页可编辑日期/金额/类型/分类/账户/备注")
table_fallback = (JAVA / "util" / "AiTableFallback.kt").read_text(encoding="utf-8")
check("rows.take(21)" in table_fallback and "previewText" in table_fallback,
      "AI 表格解析只准备表头 + 前 20 行预览")
check("confirmAiTableUpload" in main_activity and
      "tvAiTablePreview.text = payload.previewText" in main_activity and
      "确认上传并解析" in main_activity,
      "AI 表格发送前展示将上传的完整预览并二次确认")
check("mapTableColumns" in (JAVA / "util" / "AiService.kt").read_text(encoding="utf-8") and
      "ImportFormatKind.AI_TABLE" in table_fallback,
      "AI 表格仅用于列映射并回到本地严格导入")

# dev6 应用内更新、下载校验与安装。
update_codec = (JAVA / "util" / "UpdateManifest.kt").read_text(encoding="utf-8")
update_net = (JAVA / "util" / "UpdateNet.kt").read_text(encoding="utf-8")
update_store = (JAVA / "util" / "UpdateSourceStore.kt").read_text(encoding="utf-8")
update_installer = (JAVA / "util" / "UpdateInstaller.kt").read_text(encoding="utf-8")
update_ui = (JAVA / "ui" / "UpdateFragment.kt").read_text(encoding="utf-8")
update_layout = (MAIN / "res" / "layout" / "fragment_update.xml").read_text(encoding="utf-8")
http = (JAVA / "util" / "Http.kt").read_text(encoding="utf-8")
file_paths = (MAIN / "res" / "xml" / "file_paths.xml").read_text(encoding="utf-8")
settings_kt = (JAVA / "ui" / "SettingsFragment.kt").read_text(encoding="utf-8")
main_activity_text = (JAVA / "ui" / "MainActivity.kt").read_text(encoding="utf-8")

check('const val UPDATE_MAX_BYTES = 50L * 1024L * 1024L' in update_codec,
      "下载硬上限为 50 MB")
check('UpdateManifestCodec.parse(Http.getText(safeUrl))' in update_net and
      'requireHttpsUrl' in update_net,
      "检查更新使用严格 JSON 且更新源强制 HTTPS")
check('fun parse(text: String)' in update_codec and
      'versionCode 必须是整数' in update_codec and 'sha256 必须是 64 位十六进制字符串' in update_codec and
      '缺少 $key' in update_codec,
      "update.json 必填字段、类型、整数和 SHA-256 均严格校验")
check('startsWith("https://", ignoreCase = true)' in update_codec and
      'uri.userInfo != null' in update_codec,
      "更新源和 downloadUrl 只允许 HTTPS 且拒绝 URL 内嵌凭据")
check('fun isNewer' in update_codec and 'manifest.versionCode > currentVersionCode' in update_codec,
      "versionCode 只有严格大于当前版本才提示更新")
check('const val KEY = "update_url"' in update_store and
      'Ledger.putSetting(KEY, value)' in update_store and
      'const val DEFAULT_UPDATE_URL' in update_store and
      'chyWhal21/xiaozhangben/main/update.json' in update_store and
      '?: DEFAULT_UPDATE_URL' in update_store,
      "更新源地址存 settings 的 update_url，默认填好 GitHub 且用户可改")
check('android.permission.REQUEST_INSTALL_PACKAGES' in manifest,
      "Manifest 声明安装包权限")
check('androidx.core.content.FileProvider' in manifest and manifest.count('androidx.core.content.FileProvider') == 1,
      "复用唯一的 FileProvider 声明")
check('name="update"' in file_paths and 'path="update/"' in file_paths and
      'path="ocr/"' in file_paths,
      "FileProvider 同时保留 OCR 缓存并新增 update 缓存目录")

check('requestMethod = "HEAD"' in http and 'contentLengthLong' in http,
      "检查更新可读取安装包大小")
check('安装包超过 50 MB，已中止' in http and
      'if (total != null && total > maxBytes)' in http and
      'if (downloaded > maxBytes)' in http,
      "Content-Length 与实际下载字节都执行 50 MB 限制")
check('MessageDigest.getInstance("SHA-256")' in http and
      'HttpDownloadResult' in http and 'destination.delete()' in http,
      "流式下载同时计算 SHA-256 且失败删除临时文件")
check('statusCode: Int? = null' in http and 'statusCode = code' in http,
      "HTTP 404 等状态码保留用于准确提示")
check('HTTPS 连接被重定向到不安全的 HTTP，已中止' in http,
      "拒绝 HTTPS 重定向降级到 HTTP")

check('84a51f27dce2c554336ae45337e343f3685db11f42f81fef8d0c7ba0964d400d' in update_installer,
      "APK 签名证书硬编码为项目证书")
check('PackageManager.GET_SIGNING_CERTIFICATES' in update_installer and
      'PackageManager.GET_SIGNATURES' in update_installer and
      'Build.VERSION.SDK_INT >= 28' in update_installer,
      "APK 签名校验同时覆盖 API 28+ 与 API 24-27")
check('signingInfo.hasMultipleSigners()' in update_installer and
      'apkContentsSigners' in update_installer and 'signingCertificateHistory' in update_installer,
      "签名证书从 SigningInfo 正确读取")
check('info.packageName != context.packageName' in update_installer and
      'actualVersion != manifest.versionCode.toLong()' in update_installer,
      "校验 APK 包名和 versionCode 与 update.json 一致")
check('FileProvider.getUriForFile' in update_installer and
      'application/vnd.android.package-archive' in update_installer and
      'FLAG_GRANT_READ_URI_PERMISSION' in update_installer,
      "通过 FileProvider 调起系统安装器")
check('Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES' in update_installer and
      'canRequestPackageInstalls' in update_installer and
      'Build.VERSION.SDK_INT < 26' in update_installer,
      "Android 8+ 安装未知应用权限引导")
check('UpdateInstaller.cleanStartupCache(applicationContext)' in main_activity_text and
      'startupCleaned' in update_installer,
      "进程启动时清理残留更新临时文件")
check('binding.rowUpdate.setOnClickListener' in settings_kt and 'openUpdatePage()' in settings_kt,
      "设置页检查更新入口打开更新页")
check('scheduleStartupUpdateCheck()' in main_activity_text and
      'private var startupUpdateChecked = false' in main_activity_text and
      '@Volatile' in main_activity_text and
      'UpdateNet.fetch(sourceUrl)' in main_activity_text and
      'setPositiveButton("立即更新")' in main_activity_text and
      'queueAutoDownload(manifest)' in main_activity_text,
      "进程冷启动自动检查一次，发现新版本弹窗并可立即更新")
check('updateFragment = UpdateFragment()' in main_activity_text and
      '"updatePage" -> updateFragment' in main_activity_text,
      "更新页注册到统一子页面与恢复路径")

check('btnUpdateCheck' in update_layout and 'updateUrlInput' in update_layout and
      'updateProgress' in update_layout and 'btnUpdateInstall' in update_layout,
      "更新页提供源配置、检查、进度与手动安装")
check('isNewer(manifest, installedVersion.versionCode)' in update_ui and
      '已是最新版本' in update_ui,
      "不高于当前版本明确提示已是最新")
check('下载' in update_ui and '更新说明' in update_ui and
      '安装包大小' in update_ui,
      "发现新版弹窗显示版本、说明和包大小")
check('Http.downloadToFile' in update_ui and 'UPDATE_MAX_BYTES' in update_ui and
      'result.sha256.equals(manifest.sha256' in update_ui and
      'UpdateInstaller.verifyApkSignature' in update_ui,
      "下载后依次进行 SHA-256 与签名校验")
check('安装包校验失败，已取消' in update_ui and
      'part.delete()' in update_ui and 'finalFile.delete()' in update_ui,
      "校验失败删除文件、取消安装并使用指定文案")
check('copyDownloadLink' in update_ui and '复制下载链接' in update_ui and
      'ClipboardManager' in update_ui,
      "网络错误兜底提供复制下载链接")
check('无法连接更新服务器（域名解析失败），请检查网络后重试' in update_codec and
      '连接更新服务器超时，可能是网络不稳定' in update_codec and
      '更新信息不存在（可能尚未发布）' in update_codec,
      "网络异常按 DNS/超时/404 给出明确通用提示")
check('showInstallPermissionGuide' in update_ui and
      '一次性安全设置' in update_ui and '安装已下载的更新' in update_ui,
      "安装未知应用权限有清晰一次性设置说明")
check('queueAutoDownload' in update_ui and 'pendingAutoDownload' in update_ui and
      'tryStartPendingAutoDownload' in update_ui and
      '应用冷启动时会自动检查一次更新信息' in update_layout,
      "自动检查的新版本可在进入更新页后直接开始下载")
check('UpdateNet.fetch' not in settings_kt,
      "设置页本身不发起网络请求")
check('onViewCreated' in update_ui and 'checkForUpdates()' in update_ui and
      'binding.btnUpdateCheck.setOnClickListener' in update_ui,
      "手动更新请求由检查按钮触发")
deps = re.search(r"dependencies\s*\{(.*?)\}", gradle, re.S)
assert deps, "无法读取 dependencies"
implementation_lines = [line for line in deps.group(1).splitlines() if 'implementation(' in line]
check(len(implementation_lines) == 6,
      "未新增第三方依赖")
update_template = ROOT / "releases" / "update.json"
check(update_template.exists(), "releases/update.json 模板存在")
template_text = update_template.read_text(encoding="utf-8")
for key in ("versionCode", "versionName", "downloadUrl", "sha256", "notes"):
    check(f'"{key}"' in template_text, f"update.json 模板包含 {key}")
template_data = json.loads(template_text)
check(type(template_data.get("versionCode")) is int and
      all(isinstance(template_data.get(key), str)
          for key in ("versionName", "downloadUrl", "sha256", "notes")),
      "update.json 模板字段类型正确")

# 多选批量“暂存—完成/取消”和冷启动自动检查。
bills_layout = (MAIN / "res" / "layout" / "fragment_bills.xml").read_text(encoding="utf-8")
check("@+id/btnSelectionDone" in bills_layout and
      'binding.btnSelectionDone.setOnClickListener { commitSelection() }' in bills,
      "多选顶栏提供“完成”按钮")
check('draftTransactions' in bills and 'draftDeletedIds' in bills and
      'draftReorderedDates' in bills and '已暂存' in bills,
      "多选操作只进入内存暂存并提示未保存")
check('private fun commitSelection' in bills and
      'Ledger.applyTransactionEdits(patches, deleted, orderByDate)' in bills and
      '点「完成」' in bills,
      "“完成”统一提交修改/删除/排序")
check('Ledger.batchSetCategory' not in bills and
      'Ledger.batchSetAccount' not in bills and
      'Ledger.batchDelete' not in bills and
      'Ledger.moveTransactionsToBook' not in bills and
      'private fun runBatch' not in bills,
      "多选操作不再点按钮即写数据库")
check('fun applyTransactionEdits' in ledger and
      'val changed = transaction {' in ledger and
      'orderByDate' in ledger and
      'db.delete("transactions", "id=?", arrayOf(id))' in ledger and
      'put("sort", index + 1)' in ledger,
      "数据层单事务提交修改、删除和同日排序")
check('fun setDraftState' in bills and
      'pendingDeleted = draftDeletedIds.contains(item.tx.id)' in bills and
      '待删除' in (JAVA / "ui" / "HomeFragment.kt").read_text(encoding="utf-8"),
      "暂存删除的账单在列表中标记为待删除")
check('scheduleStartupUpdateCheck()' in main_activity_text and
      'startupUpdateChecked' in main_activity_text and
      'UpdateNet.fetch(sourceUrl)' in main_activity_text,
      "冷启动自动检查更新一次")

# SQLite 等价：第二条插入失败时第一条也必须回滚。
db.commit()
db.execute("CREATE TABLE import_rows(id TEXT PRIMARY KEY)")
db.execute("""CREATE TRIGGER fail_import_second BEFORE INSERT ON import_rows
 WHEN NEW.id='second' BEGIN SELECT RAISE(FAIL, 'forced import failure'); END""")
try:
    db.execute("BEGIN")
    db.execute("INSERT INTO import_rows VALUES ('first')")
    db.execute("INSERT INTO import_rows VALUES ('second')")
    db.commit()
except sqlite3.DatabaseError:
    db.rollback()
check(db.execute("SELECT COUNT(*) FROM import_rows").fetchone()[0] == 0,
      "导入第二条失败时第一条同步回滚")

print(f"\ndev6 等价与接线检查通过：{checks} 项；Android D6.1-D6.10 仍需真机/真实安装验收。")