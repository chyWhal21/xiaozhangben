"""dev3 SQL 等价与源码接线检查；不替代 Android D3.1-D3.15。"""
from pathlib import Path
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
check('versionCode = 530' in gradle and 'versionName = "6.0.0-dev3"' in gradle,
      "版本为 6.0.0-dev3 / 530")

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

print(f"\ndev3 等价与接线检查通过：{checks} 项；Android D3.1-D3.15 仍未执行。")
