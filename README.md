# 小账本（Xiaozhangben）

GitHub：<https://github.com/chyWhal21/xiaozhangben>

Releases：<https://github.com/chyWhal21/xiaozhangben/releases>

当前更新源：<https://raw.githubusercontent.com/chyWhal21/xiaozhangben/main/update.json>

一个本地优先的 Android 记账应用：多账本、账户/分类、预算、统计、CSV/XLSX 导入、AI 截图 OCR、AI 表格列映射和应用内更新。

- 当前版本：`6.0.0`（versionCode `600`）
- 包名：`com.xiaozhangben.ledger`
- 最低 Android：8.0（API 24）
- 目标 SDK：34
- 开源许可：MIT（见 [LICENSE](LICENSE)）

## v6.0.0 主要功能

- 多账本：各账本独立统计，账户余额全局统一；顶部可切换具体账本或全局视图。
- 全局视图也可记账：表单内选择目标账本，不会改变其它页面的全局视图。
- 预算：全局月预算 + 分账本月预算，首页/统计页显示进度和超支提醒；统计预算跟随浏览月份。
- 账单导入：选择一个 CSV/XLSX 文件后自动识别微信、支付宝或标准模板；无法识别时提示是否使用 AI 列映射。
- AI 识别截图：支持相册/拍照，上传前确认；核对页可统一选择账户，切换账户/账本重新查重。
- 应用内更新：默认 GitHub 更新源，冷启动自动检查一次；下载后校验 HTTPS、SHA-256、签名、包名和版本。
- 批量编辑：改分类/账户/账本/删除先暂存，点“完成”统一提交，取消则回退。

## 更新与发布文件

- 正式 APK：`releases/xiaozhangben-v6.0.0.apk`
- 更新清单：`update.json`、`releases/update.json`
- 更新公告：[docs/更新公告-v6.0.0.md](docs/更新公告-v6.0.0.md)
- 回归记录：[docs/回归结果-v6.0.0.md](docs/回归结果-v6.0.0.md)
- 交付说明：[docs/交付说明-v6.0.0.md](docs/交付说明-v6.0.0.md)

默认更新源指向仓库根目录的 `update.json`，发布正式版时保持该文件与 Release 资产一致；也可在更新页改为其它 HTTPS 地址。

## 构建

需要：

- JDK 17
- Android SDK 34 / Build Tools 34
- Gradle 8.7

本地签名构建：

```powershell
Copy-Item androidApp\keystore.properties.example androidApp\keystore.properties
# 填入自己的 keystore 配置
.\scripts\build.ps1
```

构建输出：`releases/xiaozhangben-v<version>.apk`。
