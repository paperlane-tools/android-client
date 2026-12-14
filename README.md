# 易智教助手安卓版 · android-client

把“刷题助手”和“资料助手”放进一个安卓 App，并提供多实例、扫码登录、日志模式和本地配置。

> **状态：v2.0-beta.2 签名测试版**
>
> **适用平台：** 易智教云课堂（`csgmooc.com`）
>
> **系统要求：** Android 8.0 及以上

- 下载：[Releases](https://github.com/paperlane-tools/android-client/releases)
- Beta 包名：`com.yzj.client.beta`（可与正式版 `com.yzj.client` 并存）
- 当前内置脚本：答题助手 `v2.0`，已整合资料自动浏览
- 主界面副标题显示当前应用版本号

> 安卓版仍是测试项目。追求稳定时，请优先在电脑浏览器里使用
> [quiz-helper](https://github.com/paperlane-tools/quiz-helper) 和
> [materials-helper](https://github.com/paperlane-tools/materials-helper)。

## 能做什么

- 在一个 App 中创建 2～6 个独立账号实例。
- 每个实例使用独立 WebView 数据、Cookie 和登录态。
- 通过 v2.0 做题脚本统一提供任务答题、单元评测和资料自动浏览。
- 支持账号密码页、扫码登录、登录态导入/导出。
- 支持单实例配置和统一配置方案。
- 支持题库导入、导出和清空。
- 支持“仅日志”模式，减少页面预览占用。
- 登录态和 API Key 使用 Android Keystore 加密保存。
- 支持 12 小时会话保活。
- 支持停止、重置和批量启动实例。
- 支持内嵌查看 App 日志和单实例日志。
- 支持导出 ZIP 诊断包，包含 App、各实例 WebView 和两个脚本的日志。
- 诊断包会附带设备型号、安卓版本、WebView、运行环境、屏幕、存储和网络信息。

## 诊断日志

主界面“APP 日志”查看全局日志；实例卡片“实例日志”查看当前实例。
“导出诊断包”会生成 ZIP：

- `manifest.json` 和 `device-info.json`：版本与设备环境。
- `app/app.log`：App 主进程日志。
- `instances/instance-N/app.log`：实例 App、会话和网络摘要。
- `instances/instance-N/webview-console.log`：实例 WebView 控制台。
- `instances/instance-N/quiz-script.log`：刷题脚本日志。
- `instances/instance-N/materials-script.log`：资料脚本日志。
- `instances/instance-N/status.json`：实例最后运行状态。
- `android/logcat-yzj.txt`：与本 App 相关的 Android 系统日志。

日志写入前会自动隐藏 token、Cookie 和 API Key。分享诊断包前仍建议检查账号姓名、
学号等内容。

## 安装

1. 打开 [Releases](https://github.com/paperlane-tools/android-client/releases)。
2. 下载最新的测试版 APK。
3. 在安卓设备或模拟器中允许“安装未知来源应用”。
4. 安装并打开 App。

如果系统提示应用来自未知开发者，这是测试版 APK 的正常提示。安装前请自行确认 APK 来源。

## 第一次使用

1. 打开实例 1。
2. 选择登录方式：
   - 在网页内直接登录；
   - 点“扫码登录”；
   - 点“粘贴登录态”；
   - 点“导入文件”。
3. 登录成功后进入任务页。
4. 打开“配置”，填写 AI 服务商、API Key、模型等设置。
5. 在网页里使用“AI 自动作答”或“资料助手”。

## 扫码登录

1. 在实例页点“扫码登录”。
2. 输入学校名称。
3. 点“获取二维码”。
4. 使用 **易智教 App** 扫码。
5. 在手机端点击“确认登录”。
6. App 会自动获取登录态并跳转任务页。

二维码有有效期。过期后返回重新获取。

## 登录态迁移

实例页顶部提供：

- **导出登录态：** 把当前实例完整 `sessionStorage` 复制到剪贴板。
- **粘贴登录态：** 从剪贴板导入登录态。
- **导入文件：** 导入 `session_storage.json`。
- **清空登录态：** 清除当前实例登录状态。

登录态包含账号凭据，请勿发送给他人或提交到 GitHub。

## 配置

主界面的“统一配置”用于编辑配置方案：

- AI 服务商
- 接口地址
- 文本模型和图片模型
- API Key
- 超时、批量和重试
- 刷题与资料功能开关
- 延迟与无人值守参数

修改后可以：

- 只保存方案；
- 保存并应用到全部实例；
- 给单个实例保存覆盖配置；
- 导出/导入配置文件。

导出的配置文件不包含 API Key，导入后需要重新填写 Key。

## 题库

题库由全部实例共享，底层使用 SQLite。每个实例可以导入、导出或清空题库：

- 导出题库到文件；
- 从文件导入；
- 从剪贴板导入；
- 清空本地题库。

从 v1.0.4 或更早版本升级时，`files/banks/shared_answerBank.json` 和
`files/banks/shared_bankNotes.json` 会自动迁入 SQLite。迁移前原文件会复制到
`files/banks/migrations/<时间>/`，原 JSON 不会删除；迁移失败时事务回滚，下次打开会重试。

题库与登录态、配置分开保存，重置实例不会删除题库。导入支持 App/网页导出 JSON、
平铺 JSON、数组和 CSV；导出继续生成 `yzj-bank-export/v1` 兼容格式。

## 日志模式

点击“日志模式”后，网页预览会缩到最小，页面区域显示运行日志。

适合：

- 无人值守；
- 后台长时间运行；
- 排查脚本错误；
- 减少页面渲染占用。

需要人工操作时再切换回页面模式。

## 重置实例

“重置”会清除该实例的：

- 登录态
- Cookie
- 运行状态
- 预览图

配置方案和题库会保留。

“全部重置”会重置所有实例的网页登录数据。执行前会再次确认。

## 常见问题

### 网页一直是空白

- 检查网络是否能访问易智教。
- 尝试停止实例后重新打开。
- 部分旧版 WebView 可能不兼容，更新系统 WebView 后重试。

### 扫码后没有跳转

确认使用的是易智教 App，并在手机端点击了“确认登录”。

### 登录过期

重新扫码或重新登录。保存的旧 token 失效后不能继续使用。

### AI 请求失败

- 检查 API Key。
- 检查模型名。
- 检查当前网络。
- 切换日志模式查看错误码。

### 后台任务变慢

安卓系统会节流后台 WebView。长时间运行时：

- 保持 App 前台；
- 使用日志模式；
- 或一个模拟器实例只运行一个账号。

### 配置导入后没有 API Key

这是预期行为。配置导出不会包含 Key，防止配置文件泄露。

## 当前限制

- 仍处于测试阶段，部分设备、Android 版本和 WebView 版本可能有兼容问题。
- Android 与电脑浏览器使用各自的原生存储引擎（SQLite / IndexedDB），通过 JSON 格式交换题库，不共享同一个数据库文件。
- 同一设备开启多个实例会占用较多内存。
- 后台定时器可能被系统限制。
- 不保证所有题型、图片和平台改版后的页面都能正常处理。

## 开发构建

需要 JDK 17、Android SDK 34 和 Gradle 8.13。

```powershell
./gradlew assembleDebug
```

构建产物位于：

```text
app/build/outputs/apk/debug/app-debug.apk
```

Beta 签名包：

```powershell
gradle assembleBeta
```

产物位于 `app/build/outputs/apk/beta/app-beta.apk`。Beta 分支的 `v2.0-beta.*`
标签由 `.github/workflows/beta.yml` 构建并发布为预发布版本。

开发树中如果存在相邻的 `quiz/` 和 `materials/` 目录，构建任务会尝试同步最新用户脚本；独立克隆本仓库时应使用仓库内 `app/src/main/assets/` 的版本。

## 数据与隐私

- API Key 与登录态使用 Android Keystore 加密。
- 配置、题库和运行记录保存在本机应用目录。
- 判题时会向配置的 AI 服务发送题目文字或图片。
- 不要把登录态、API Key 或应用数据目录上传到公开仓库。

## 许可证

[GPL-3.0-only](LICENSE) © 2026 paperlane-tools

附加条款见 [NOTICE](NOTICE)。
