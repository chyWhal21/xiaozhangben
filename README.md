# 小账本（Xiaozhangben）

GitHub：<https://github.com/chyWhal21/xiaozhangben>
Releases：<https://github.com/chyWhal21/xiaozhangben/releases>
当前更新源：<https://raw.githubusercontent.com/chyWhal21/xiaozhangben/main/update.json>

一个本地优先的 Android 记账应用，支持多账本、账户/分类管理、预算、统计、CSV/XLSX 账单导入、AI 截图 OCR、AI 表格列映射和带三重校验的应用内更新。

- 当前版本：`6.0.0-dev6`（versionCode `560`）
- 包名：`com.xiaozhangben.ledger`
- 最低 Android：8.0（API 24）
- 目标 SDK：34
- 开源许可：MIT（见 [LICENSE](LICENSE)）

> 这是开发版本（dev6）。真机与真实安装用例尚未执行，详见 [第6批-真机验收清单](docs/第6批-真机验收清单.md)。

## 6.0.0-dev6 更新功能

- 设置页「检查更新」进入更新页；更新源地址保存在 settings 的 `update_url`，可随时更换。
- 只有用户主动点「检查更新」或「下载」才联网；没有后台自动检查。
- `update.json` 字段和类型严格校验，`versionCode` 必须为整数且高于当前安装版本。
- 更新源与 `downloadUrl` 都必须是 HTTPS；HTTPS 被重定向到 HTTP 会被中止。
- 下载使用 `HttpURLConnection` 流式写入 `cacheDir/update/`，Content-Length 与实际字节都限制 50 MB，并显示进度。
- 下载后同时校验 SHA-256、APK 签名证书（API 28+ 与 24–27 两条路径）、包名和 versionCode。
- 校验失败删除临时文件并提示「安装包校验失败，已取消」；通过后通过 FileProvider 调起系统安装器。
- Android 8+ 缺少「安装未知应用」权限时展示安全设置说明并跳转系统页面。
- 网络错误区分域名解析、超时、IO、HTTP 404；下载失败可重试、复制下载链接。
- 进程启动时清理残留更新缓存。

更新源没有硬编码的公开仓库地址，应用内默认留空。发布时使用 `releases/update.json` 模板，填入实际的 HTTPS `update.json` 地址。

## 构建

需要：

- JDK 17
- Android SDK 34 / Build Tools 34
- Gradle 8.7（项目当前使用本地工具链；也可用 Android Studio 打开 `androidApp/`）

本地签名构建：

```powershell
Copy-Item androidApp\keystore.properties.example androidApp\keystore.properties
# 编辑 androidApp\keystore.properties，填入你自己的 keystore
```

`androidApp/keystore.properties` 和所有 `*.jks` / `*.keystore` 已被 `.gitignore` 排除，**不要提交签名密钥或口令**。没有本地配置时，debug 构建使用默认调试签名；release 构建为未签名。

构建与检查脚本见 `scripts/`。它们包含本机 Windows/Android 工具链路径；在其它机器上请按环境调整。

## 目录

- `androidApp/`：Android 源码
- `releases/`：当前 dev6 APK 和 `update.json` 发布模板
- `docs/`：变更记录、自动验证结果和真机验收清单
- `verification/`：SQL、JVM 与资源静态检查
- `scripts/`：构建和验证脚本

## 应用内更新发布流程

1. 提升 `versionCode` / `versionName` 并构建 APK。
2. 在 GitHub Release 上传 APK。
3. 复制 `releases/update.json`，填写更高版本号、HTTPS 下载地址、APK 的 64 位 SHA-256 和更新说明。
4. 把 `update.json` 放到公开 HTTPS 地址（raw GitHub 或 Release 资产）。
5. 在 App 的「设置 → 检查更新 → 更新源」填入该地址。

APK 签名证书 SHA-256 固定为：

`84a51f27dce2c554336ae45337e343f3685db11f42f81fef8d0c7ba0964d400d`

更换签名密钥后必须同步更新 `UpdateInstaller.kt` 中的固定证书，否则所有更新都会被拒绝。

## 隐私与网络

- 账本数据只存本机，不后台自动上传。
- 只有用户主动点击检查更新、AI 识别截图或 AI 解析表格时才联网。
- AI 请求在发送前有确认；API Key 使用 AndroidKeyStore 加密保存。
- 应用内更新还会校验 HTTPS、SHA-256 和 APK 签名证书。

## 验证

自动检查（506 项）和未执行的真机项目详见 [第6批-变更与验证](docs/第6批-变更与验证.md)。

## 许可

本项目源码采用 MIT License。AndroidX、Material Components、Kotlin 和 kotlinx.serialization 的许可说明见 [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md)。
