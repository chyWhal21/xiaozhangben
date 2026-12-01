"""dev4 SQL 等价与源码接线检查；不替代 Android D0.1-D0.6、D4.1-D4.13。"""
from pathlib import Path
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
              "batchSetCategory", "batchSetAccount", "batchDelete", "Int.MAX_VALUE"):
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

gradle = (APP / "build.gradle.kts").read_text(encoding="utf-8")
check('versionCode = 540' in gradle and 'versionName = "6.0.0-dev4"' in gradle,
      "版本为 6.0.0-dev4 / 540")
main_texts = "\n".join(
    path.read_text(encoding="utf-8")
    for path in list((MAIN / "java").rglob("*.kt")) + list((MAIN / "res").rglob("*.xml"))
)
check("6.0.0-dev3" not in main_texts and "versionCode 530" not in main_texts and
      "6.0.0-dev4" in (JAVA / "ui" / "InfoPageFragment.kt").read_text(encoding="utf-8") and
      "6.0.0-dev4(540)" in (MAIN / "res" / "layout" / "fragment_settings.xml").read_text(encoding="utf-8"),
      "关于与设置页不再残留 dev3，显示 dev4(540)")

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
fab = re.search(r"binding\.fabAdd\.setOnClickListener \{(?P<body>.*?)\n        \}",
                main_activity, re.S)
check(fab is not None and "selectTab(Tab.ADD)" in fab.group("body") and
      "addFragment.startNew()" in fab.group("body") and
      fab.group("body").index("selectTab(Tab.ADD)") <
      fab.group("body").index("addFragment.startNew()"),
      "底部加号先显示记账页再执行 startNew")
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

print(f"\ndev4 等价与接线检查通过：{checks} 项；Android D0.1-D0.6、D4.1-D4.13 仍未执行。")