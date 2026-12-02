"""dev6 资源与版本静态检查；不代表 Android 界面、联网或真实安装实测。"""
from pathlib import Path
import re
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
APP = ROOT / "androidApp" / "app"
MAIN = APP / "src" / "main"
checks = 0


def check(condition: bool, message: str) -> None:
    global checks
    if not condition:
        raise AssertionError(message)
    checks += 1
    print(f"[通过] {message}")


xml_files = list((MAIN / "res").rglob("*.xml")) + [MAIN / "AndroidManifest.xml"]
for path in xml_files:
    ET.parse(path)
check(True, f"{len(xml_files)} 个 XML/Manifest 均可解析")

for path in xml_files:
    text = path.read_text(encoding="utf-8")
    ids = re.findall(r"@\+id/([A-Za-z0-9_]+)", text)
    if len(ids) != len(set(ids)):
        raise AssertionError(f"{path.relative_to(ROOT)} 存在重复 ID")

check(True, "各资源文件内部没有重复 ID")

activity = (MAIN / "res" / "layout" / "activity_main.xml").read_text(encoding="utf-8")
for required in ("tabHome", "tabBills", "tabStats", "tabSettings", "iconSettings", "labelSettings"):
    check(f"@+id/{required}" in activity, f"主导航包含 {required}")
check("tabAccounts" not in activity and "iconAccounts" not in activity and "labelAccounts" not in activity,
      "旧底部账户导航绑定已移除")
check("@drawable/ic_nav_settings" in activity, "设置导航使用新齿轮图标")
check("app:menu=" not in activity, "顶栏旧菜单已从主布局移除")

home = (MAIN / "res" / "layout" / "fragment_home.xml").read_text(encoding="utf-8")
check("btnBookSwitcher" not in home, "首页不再保留独立账本切换卡")
settings = (MAIN / "res" / "layout" / "fragment_settings.xml").read_text(encoding="utf-8")
for row in ("rowBooks", "rowAccounts", "rowBudget", "rowImport", "rowBackup", "rowAi", "rowUpdate", "rowHelp", "rowAbout"):
    check(f"@+id/{row}" in settings, f"设置页包含 {row}")
add_layout = (MAIN / "res" / "layout" / "dialog_add_action.xml").read_text(encoding="utf-8")
check("@+id/actionManual" in add_layout and "@+id/actionAiOcr" in add_layout,
      "加号气泡菜单包含手动填写与 AI 识别截图")
accounts = (MAIN / "res" / "layout" / "fragment_accounts.xml").read_text(encoding="utf-8")
check("tvBalanceHint" in accounts, "账户页包含全局余额提示条")
bills_layout = (MAIN / "res" / "layout" / "fragment_bills.xml").read_text(encoding="utf-8")
check("@+id/btnSelectionDone" in bills_layout and 'android:text="完成"' in bills_layout,
      "账单多选顶栏提供完成按钮")

manifest = (MAIN / "AndroidManifest.xml").read_text(encoding="utf-8")
check("android.permission.INTERNET" in manifest, "已保留 INTERNET 权限")
check("android.permission.REQUEST_INSTALL_PACKAGES" in manifest, "dev6 已加入安装包权限")
check("androidx.core.content.FileProvider" in manifest and "@xml/file_paths" in manifest,
      "FileProvider 已接入")
file_paths = (MAIN / "res" / "xml" / "file_paths.xml").read_text(encoding="utf-8")
check('path="ocr/"' in file_paths and 'path="update/"' in file_paths,
      "FileProvider 同时覆盖 OCR 与更新缓存")

update_layout = (MAIN / "res" / "layout" / "fragment_update.xml").read_text(encoding="utf-8")
for required in ("tvUpdateCurrent", "updateUrlInput", "btnUpdateSaveSource",
                 "btnUpdateCheck", "updateProgress", "tvUpdateStatus", "btnUpdateInstall"):
    check(f"@+id/{required}" in update_layout, f"更新页包含 {required}")
check("6.0.0-dev6" in settings, "设置页显示 dev6 版本")

gradle = (APP / "build.gradle.kts").read_text(encoding="utf-8")
check(re.search(r"versionCode\s*=\s*560", gradle) is not None, "versionCode=560")
check(re.search(r"versionName\s*=\s*\"6\.0\.0-dev6\"", gradle) is not None, "versionName=6.0.0-dev6")

# 关键源码接线检查，防止仅布局存在但调用顺序或数据源接错。
java = MAIN / "java" / "com" / "xiaozhangben" / "ledger"
main_activity = (java / "ui" / "MainActivity.kt").read_text(encoding="utf-8")
start_edit = re.search(r"fun startEditTransaction\(txId: String\) \{(?P<body>.*?)\n    \}", main_activity, re.S)
check(start_edit is not None, "存在全局兼容的编辑入口")
if start_edit:
    body = start_edit.group("body")
    check(body.find("addFragment.startEdit(txId)") >= 0 and
          body.find("addFragment.startEdit(txId)") < body.find("selectTab(Tab.ADD)"),
          "先设置编辑 ID 再显示记账页，避免全局编辑被新增拦截")
check('请先切换到具体账本再记账' not in main_activity,
      "全局视图新增不再被旧拦截")
check("settingsFragment.refresh()" in main_activity and ".hide(settingsFragment)" in main_activity,
      "设置 Fragment 已纳入刷新和 hide/show")

home_kt = (java / "ui" / "HomeFragment.kt").read_text(encoding="utf-8")
check("Ledger.visibleTransactions" in home_kt and "btnBookSwitcher" not in home_kt and
      "showBookPicker" not in home_kt,
      "首页可见流水保持当前账本，旧卡片切换器已移除")
check("binding.toolbar.setOnClickListener" in main_activity and
      "showBookSwitcher()" in main_activity and "currentBookName()" in main_activity and
      "当前账本：" in main_activity and "if (!inSubPage) showBookSwitcher()" in main_activity,
      "所有主页面顶栏已接为账本切换器")
bills_kt = (java / "ui" / "BillsFragment.kt").read_text(encoding="utf-8")
check("return Ledger.visibleTransactions" in bills_kt, "账单筛选数据源限定当前账本")
add_kt = (java / "ui" / "AddFragment.kt").read_text(encoding="utf-8")
check("rejectGlobalNew" not in add_kt and
      "picked ?: current ?: Ledger.defaultBook()?.id.orEmpty()" in add_kt and
      "Ledger.currentBookId =" not in add_kt,
      "全局视图新增使用默认账本且不修改全局账本")
check("editTxId, bookId)" in add_kt and "selectedBookId = t.ledgerId" in add_kt,
      "新增/编辑保存账本归属且编辑从原流水初始化")
check("toDoubleOrNull" not in add_kt and "parseYuanToCents" in add_kt,
      "记账页金额不再使用 Double 解析")
accounts_kt = (java / "ui" / "AccountsFragment.kt").read_text(encoding="utf-8")
check("plainYuan(it.initBalance)" in accounts_kt and "toDoubleOrNull" not in accounts_kt,
      "账户回填和解析已移除千分位清零链路")
stats_kt = (java / "ui" / "StatsFragment.kt").read_text(encoding="utf-8")
check("Ledger.visibleTransactions" in stats_kt and "showCategoryTransactions" in stats_kt,
      "统计分类下钻使用当前账本流水")
preview_kt = (java / "ui" / "ImportPreviewDialog.kt").read_text(encoding="utf-8")
check("showBalanceConflictPicker" in preview_kt and "useBackupBalanceAccountIds" in preview_kt,
      "导入预览提供账户初始金额逐项选择")

print(f"\n资源、版本与源码契约检查通过：{checks} 项。未运行 Android 界面。")
