# 小账本 v6.0.0 · 第 3 批（dev3）

## 0. 怎么用这份文件

把本文件路径给执行者，说一句：**「读这个文件并执行，不要读 03_docs 下的其他文档」**。

本文件已包含全部所需信息，**不要再去读 `11-小账本-v6.0.0-完整实施计划.md`**（2596 行，纯浪费）。

---

## 1. 任务信息

| 项 | 值 |
|---|---|
| 工作目录 | `C:\Users\mrfz\Documents\deepseek-harness\default-workspace\xiaozhangben-v6-dev3`（从 dev2 复制） |
| 基线 | dev2 的成品（已完成数据层 + 设置页 + 账本切换） |
| 目标版本 | `versionName = "6.0.0-dev3"`，`versionCode = 530` |
| 本批内容 | P4 批量操作 + 拖动排序；P5 预算（全局 + 账本双轨） |
| 本批**不**做 | 导入、AI、OCR、联网更新 |

---

## 2. 绝对规则（违反即失败）

1. **金额一律 `Long`（分）**。1 元 = 100。禁止用 `Double` 存储或计算金额。
2. **不新增任何第三方依赖**。拖拽用 `androidx.recyclerview` 自带的 `ItemTouchHelper`。
3. **UI 沿用现有风格**：白卡片 `@drawable/bg_card`、文字 `@color/ink` / `@color/muted`、绿色 `@color/primary`（`#2DBF6F`）、橙色 `@color/expense`（`#F5A623`，用户指定，不要"优化"对比度）。
4. **按钮用 `TextView` + `android:gravity="center"` + `android:stateListAnimator="@null"`**，不要用 Material `Button`（带阴影、文字跑偏）。
5. **只改本批涉及的文件**，不重构无关代码。
6. **每完成一个子任务必须能编译通过**，不允许全写完再一次性调试。
7. **XML 注释里禁止出现连续 `--`**（aapt2 会报错）。
8. **不允许虚报**：没实际测过的，不要说"已验证"。区分「代码审查通过」和「功能测试通过」。

---

## 3. 开工前：用 30 秒确认现状（**只做这一步，不要通读源码**）

```bash
# 1) 确认数据层已有的东西（dev1 加的）
grep -n "ledgerId\|currentBookId\|visibleTransactions\|fun addBook\|fun moveTransactionsToBook" app/src/main/java/com/xiaozhangben/ledger/data/Ledger.kt | head -20

# 2) 确认 sort 列已存在（dev1 加的）
grep -n "sort" app/src/main/java/com/xiaozhangben/ledger/data/DbHelper.kt

# 3) 确认设置页与账本管理页已存在（dev2 加的）
ls app/src/main/java/com/xiaozhangben/ledger/ui/ | grep -i "settings\|book"

# 4) 确认当前版本号
grep -n "versionCode\|versionName" app/build.gradle.kts
```

**预期结果**：`ledgerId` / `currentBookId` / `visibleTransactions` / `transactions.sort` / `SettingsFragment.kt` / `BookManageDialogFragment.kt` 都应已存在。

**若发现不存在** → 停下来报告，不要自己补做前两批。

---

## 4. 本批要实现的三件事

### 4.1 账单页多选批量操作

**入口**：长按任意账单卡片进入多选模式。

**多选态 UI**：

```
┌─────────────────────────────────┐
│ 取消    已选 3 项        全选    │   ← 替换掉「全部账单」标题行
├─────────────────────────────────┤
│ ☑ 购物  -¥126.10                │   ← 选中行高亮 + 勾选框
│ ☑ 通讯  -¥18.00                 │
│ ☐ 餐饮  -¥2.97                  │
├─────────────────────────────────┤
│ 改分类   改账户   改账本   删除   │   ← 底部操作条，浮在列表上方
└─────────────────────────────────┘
```

**行为要求**：

| 操作 | 规则 |
|---|---|
| 改分类 | 若所选账单**同时含收入和支出** → 提示「所选账单包含收入和支出，请分开操作」，不弹选择器 |
| 改账户 | 支出改 `fromAccountId`，收入改 `toAccountId`，转账需同时改两个 → 混合类型时同样提示分开 |
| 改账本 | 列表**不含「全局」**选项 |
| 删除 | 二次确认后批量删 |

**事务要求（硬性）**：

- 全部写操作放**同一个 SQLite 事务**
- **任一条失败 → 整体回滚**，提示「操作失败，数据未改动」
- **不允许**出现"成功 8 条、失败 2 条"的中间状态

**与分页的关系**：多选期间分页状态（已加载数量）保持不变；退出多选恢复正常。

**与精灵视图的关系**：全局视图下**允许**多选和批量操作（只有"新增"被禁止）。

**实现提示**：`BillsFragment` 里已有 `BillsListAdapter`（含 header / 日期头 / 流水 / footer 四种 viewType）和分页状态机。多选态建议用 `selectedIds: MutableSet<String>` + `notifyItemChanged` 局部刷新，**不要** `notifyDataSetChanged`。

---

### 4.2 拖动排序

#### 4.2.1 账单页：仅同一天内可拖

- 用 `ItemTouchHelper` + `ItemTouchHelper.SimpleCallback(UP or DOWN, 0)`
- `onMove` 中判断：起始位置与目标位置的**日期分组头必须相同**，否则返回 `false`（不可跨天）
- 松手（`clearView`）后把该日新顺序写入 `Ledger.reorderTransactions(该日按顺序的 id 列表)`
- `reorderTransactions` 需在 `Ledger` 中新增（若 dev1 未提供）：按传入顺序从 1 开始写 `transactions.sort`，同事务

#### 4.2.2 关键前置：开始拖动时加载当天全部记录

账单页是**每页 15 笔分页**的。若某天记录跨页，必须先把当天加载完才允许拖动。

实现：`ItemTouchHelper.Callback.onSelectedChanged` 中，当 `actionState == ACTION_STATE_DRAG` 时，循环调用现有 `loadMore()` 直到该日最后一笔已加载或全局到底。

#### 4.2.3 排序规则（必须稳定）

列表排序改为：

```
date 倒序
→ 其次 sort 升序（sort == 0 视为 Int.MAX_VALUE，排到最后）
→ 最后 createdAt 倒序
```

这样老数据（`sort = 0`）保持原有顺序不变。

#### 4.2.4 账户页拖动

- `AccountsFragment` 的列表同样用 `ItemTouchHelper` 拖动
- 松手后把新顺序写回 `accounts.sort`（0..n-1）
- **保留现有的上移/下移按钮**（无障碍友好）

---

### 4.3 预算（全局 + 账本双轨）

#### 4.3.1 数据存储

存在现有 `settings` 表：

| 层级 | key 格式 | 示例 |
|---|---|---|
| 全局预算 | `budget::{YYYY-MM}` | `budget::2026-12` |
| 账本预算 | `budget:{bookId}:{YYYY-MM}` | `budget:book_default:2026-12` |

value = 金额的**分的字符串**，如 `"300000"` 表示 3000 元。

`Ledger` 新增：

```kotlin
fun budgetOf(bookId: String, y: Int, m: Int): Long?   // bookId="" 表示全局；null=未设置
fun setBudget(bookId: String, y: Int, m: Int, cents: Long?)  // cents=null 表示清除
```

#### 4.3.2 展示规则

```kotlin
data class BudgetView(
    val amount: Long,     // 预算（分）
    val spent: Long,      // 已花（分）
    val scope: String     // "book" 或 "global"
) {
    val remaining: Long get() = amount - spent
    val over: Boolean get() = remaining < 0
    val percent: Int get() = if (amount <= 0) 0 else ((spent * 100) / amount).toInt()
    val barPercent: Int get() = percent.coerceIn(0, 100)   // 进度条必须夹紧
}

/** 返回 null 表示不显示进度条 */
fun currentBudgetView(y: Int, m: Int): BudgetView?
```

`currentBudgetView` 逻辑：

```
当前是全局视图        → 全局预算（spent = 全部支出）
当前账本本月有预算     → 该账本预算（spent = 该账本支出）
当前账本无预算但全局有 → 全局预算，scope="global"
两者都没有            → null
```

**进度条宽度必须用 `barPercent`**，否则超支时会画出控件边界。

#### 4.3.3 首页展示

在首页绿色大卡片**下方**加一条进度条：

```
预算 ¥3,000.00   已用 ¥2,500.00（83%）   剩余 ¥500.00
[██████████████████░░░░]
```

- 未超支：进度条 `@color/primary`
- 超支：进度条 `@color/expense`，文字改为「超支 ¥X」
- `scope == "global"` 且当前不是全局视图时：末尾加灰字「（全局预算）」
- 返回 null：整条隐藏

**统计页**同样展示。

#### 4.3.4 设置入口

设置页新增「预算」项。点击弹出对话框：

```
┌─────────────────────────────────────┐
│ 预算设置                             │
│ 月份    [2026 年 12 月 ▾]            │
│ 全局月预算（所有账本合计）            │
│ [3000.00             ] 元            │
│ 账本月预算                           │
│   日常账本  [2000.00    ] 元         │
│   旅游账本  [未设置      ] 元         │
│        [清除本月全部]  [保存]         │
└─────────────────────────────────────┘
```

**输入校验**：非数字报错；`0` 或负数报错（提示「预算必须大于 0」）；小数超过 2 位报错。

**金额解析必须用字符串整数运算**（若 `Format.kt` 已有 `parseYuanToCents` 就用它），**不要用 `toDoubleOrNull()`**。

#### 4.3.5 账本删除时清理预算

删除账本时，**同一事务内**删除 `settings` 里所有 `budget:{该账本id}:*` 的记录，避免留下无主配置。

---

## 5. 验证（必须真实执行，不许凭代码推断）

```bash
# 编译
$env:JAVA_HOME="...\jdk17"; $env:ANDROID_HOME="...\sdk"
gradle.bat -p <项目> assembleDebug --offline --console=plain

# 检查版本号
aapt2.exe dump badging <apk> | Select-String "^package"
```

**必须逐条记录**（状态只能是 通过 / 失败 / 未执行 / 受阻）：

| 编号 | 用例 | 预期 |
|---|---|---|
| D3.1 | 长按账单 | 进入多选，标题变「已选 1 项」 |
| D3.2 | 选 3 笔改账本 | 全部转移，两账本笔数和不变 |
| D3.3 | 选含收支混合的账单改分类 | 提示需分开操作 |
| D3.4 | 批量操作失败（可构造无效分类） | 整体回滚，数据无变化 |
| D3.5 | 同一天 3 笔拖动换序 | 顺序改变，退出重进仍保持 |
| D3.6 | 拖到另一天 | 不接受 |
| D3.7 | 跨页的一天开始拖动 | 自动加载当天全部 |
| D3.8 | 账户页拖动排序 | 顺序保存，重启仍在 |
| D3.9 | 设全局预算 3000，花 2500 | 显示剩余 500，进度 83% |
| D3.10 | 花到 3200 | 进度条不超过 100%，显示超支 200 |
| D3.11 | 设账本预算，切到该账本 | 显示账本预算（非全局） |
| D3.12 | 账本无预算但有全局预算 | 显示全局预算 + 标注「（全局预算）」 |
| D3.13 | 预算填 0 或负数 | 报错，不保存 |
| D3.14 | 删除有预算的账本 | 预算记录被清理 |
| D3.15 | 全局视图下多选改账本 | 允许 |

**环境限制提醒**：执行者若无法运行 Android 模拟器（本机无 emulator、无 system-images），以上用例**只能由用户装到手机上测**，执行者必须如实标注「未执行」，**不得标记为通过**。

---

## 6. 交付物

1. `app/build.gradle.kts`：`versionName = "6.0.0-dev3"`、`versionCode = 530`
2. APK（用 `keystore/xiaozhangben.jks` 正式签名，可直接覆盖安装）
3. 变更说明：改了哪些文件、每处改了什么
4. 上表的验证结果（如实标注）
5. APK 的 SHA-256 与实际大小

---

## 7. 常见坑

| 现象 | 原因 | 解决 |
|---|---|---|
| `Could not connect to Kotlin compile daemon` | 沙箱禁止守护进程 | `gradle.properties` 临时加 `kotlin.compiler.execution.strategy=in-process`，**构建完删除** |
| `Task '.compiler.execution.strategy=in-process' not found` | PowerShell 拆了 `-D` 参数 | 写进 `gradle.properties`，别用 `-D` |
| aapt2「注释中不能包含字符串 `--`」 | XML 注释有连续减号 | 删掉 |
| 拖动后列表错位 | 用了 `notifyDataSetChanged` | 改用 `notifyItemMoved` |
| 进度条画出边界 | 用了 `percent` 而不是 `barPercent` | 改用 `barPercent` |
