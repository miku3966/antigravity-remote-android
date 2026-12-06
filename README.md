# Antigravity Remote (Android 保活客户端)

> 第三方开源项目：专为解决在 Android 手机（尤其是小米 HyperOS / MIUI、ColorOS、HarmonyOS 等国产系统）访问 [Antigravity Remote Control](https://antigravity.google.com) 远程控制电脑时**切应用断连**、**息屏 10～20 分钟断连**以及**缺少任务完成系统通知**问题而设计的轻量级原生壳应用。

- **开箱即用**：默认直连官方地址 `https://antigravity.google.com`，登录你自己的 Google 账号即可使用，无需任何服务端部署。
- **纯净全屏**：App 内无任何悬浮窗或多余顶栏，所有控制收纳在系统通知栏中。
- **自动省电**：连续 20 分钟无交互自动释放唤醒锁与前台服务，退回普通网页低功耗待机；切回应用自动恢复。
- **系统通知桥接**：将网页端任务完成/需确认提醒（Web Notification API）桥接为 Android 原生系统通知。

---

## 一、快速安装与使用

### 1. 下载 APK
前往本仓库的 **[GitHub Releases 页面](https://github.com/miku3966/antigravity-remote-android/releases/latest)**，下载最新的 `AntigravityRemote-v*.apk` 直接安装即可（支持 Android 8.0 / API 26 及以上，后续新版本由同一持久化签名构建，可直接覆盖升级）。

### 2. 首次启动设置
1. 打开 **Antigravity Remote**，在弹出提示时：
   - 允许 **发送通知**（用于在通知栏显示保活控制按钮，以及接收任务完成提醒）。
   - 允许 **忽略电池优化**。
2. 直接在页面内登录你的 Google 账号并连接你的电脑端 Antigravity Remote Control 会话（也支持在浏览器/其他应用中直接通过 `https://antigravity.google.com` 深度链接拉起本应用）。

### 3. 各品牌手机后台保活建议
如果切后台或息屏后仍被系统杀进程，请将本应用（以及你正在使用的网络代理工具）的后台策略调整为无限制：
- **小米 / 红米（HyperOS / MIUI）**：`设置 → 应用设置 → 应用管理 → Antigravity Remote → 省电策略 → 无限制`，必要时在最近任务中下拉锁定卡片。
- **OPPO / 一加 / 真我（ColorOS）**：`应用详情 → 耗电管理 → 允许完全后台行为`。
- **vivo / iQOO（OriginOS）**：`应用详情 → 电池 → 后台耗电管理 → 允许后台高耗电`。
- **华为 / 荣耀（HarmonyOS / MagicOS）**：`应用启动管理 → 关闭自动管理 → 手动开启允许后台活动`。
- **三星 / 原生 Android（One UI / Pixel）**：`应用信息 → 电池 → 不受限制`。

---

## 二、通知栏控制说明（零界面遮挡）

下拉手机通知栏即可看到常驻保活通知，提供三个快捷按钮：

| 按钮 | 作用 |
| :--- | :--- |
| **暂停保活 / 恢复保活** | 按需开关后台与息屏保活；暂停后切后台会优雅通知网页释放 WebRTC 连接并进入低功耗 |
| **刷新网页** | 网络切换或会话异常时一键重新加载当前页面 |
| **彻底退出** | 停止前台服务、释放所有唤醒锁与 Wi-Fi 锁、销毁 WebView 并移出最近任务列表，零后台耗电 |

> 若连续 **20 分钟** 没有任何点击/输入交互，应用会自动退出保活并停止前台服务以节省电量；重新切回应用时会自动恢复保活。

---

## 三、核心技术原理

针对 Antigravity 网页端（`RemoteControlComponent` + 跨源 `antigravity.static.usercontent.goog` iframe + WebRTC `mesh-dc` DataChannel）的断连机制，实现了四层加固与原生通知桥接：

1. **WebView 原生窗口可见性维持与渲染器优先级（[`KeepAliveWebView.kt`](app/src/main/java/com/antigravity/keepalive/KeepAliveWebView.kt)）**
   - 保活开启时设置 `RENDERER_PRIORITY_IMPORTANT`（`waivedWhenNotVisible = false`），防止切后台后渲染进程被系统降级或冻结。
   - 重写 `dispatchWindowVisibilityChanged`、`onWindowVisibilityChanged` 与 `onVisibilityAggregated` 在保活期间维持可见状态；切后台不调用 `webView.onPause()` / `pauseTimers()`，避免主动断开 WebRTC DataChannel。
2. **Blink 引擎层 `DocumentStart` 全框架注入（[`KeepAliveJs.kt`](app/src/main/java/com/antigravity/keepalive/KeepAliveJs.kt)）**
   - 通过 `WebViewCompat.addDocumentStartJavaScript(..., setOf("*"))` 在主框架与所有跨源子 iframe 初始化前注入脚本（穿透严格 CSP）。
   - 维持 `document.visibilityState = 'visible'`、`document.hidden = false`，拦截 `visibilitychange` / `pagehide` / `freeze` / `blur`，同时在后台正确报告 `document.hasFocus() = false` 以触发网页通知提醒。
   - 后台期间将 `requestAnimationFrame` 节流至 1fps 降低无效渲染功耗。
   - 为较旧的 Android System WebView 自动补充 `AbortSignal.any`、`Promise.withResolvers`、`Promise.try`、`URL.canParse`、`Array.prototype.findLast` 等垫片，防止登录后白屏/卡死。
   - 屏蔽顶部隐藏的 `a.skip-to-content-link` 无障碍节点，防止自动跳过广告类无障碍工具误触导致跳离 `/r/<uuid>` 会话循环重载。
3. **原生通知桥接（[`WebNotificationHelper.kt`](app/src/main/java/com/antigravity/keepalive/WebNotificationHelper.kt)）**
   - Android WebView 原生缺失 `window.Notification`，通过 JS Bridge 将网页通知与 `ServiceWorkerRegistration.showNotification` 转发为 Android 高优先级系统通知，点击通知直接回到当前会话。
4. **零音频前台服务 + 按需硬件锁 + 20 分钟空闲退避（[`KeepAliveService.kt`](app/src/main/java/com/antigravity/keepalive/KeepAliveService.kt)）**
   - 使用 `FOREGROUND_SERVICE_SPECIAL_USE`（不播放静音音频，不抢占系统媒体焦点）。
   - 持有 `PARTIAL_WAKE_LOCK`（带自动续期与 OEM 权限容错），仅在当前活跃网络为 Wi-Fi 时按需持有 `WIFI_MODE_FULL_LOW_LATENCY`。
   - 通过 [`IdleKeepAlivePolicy.kt`](app/src/main/java/com/antigravity/keepalive/IdleKeepAlivePolicy.kt) 追踪用户交互，超 20 分钟自动释放锁并降级为普通网页待机。
5. **Google OAuth 登录兼容与持久化**
   - 自动剥离 WebView UA 中的 `; wv` 与 `Version/x.x` 标记，规避 Google 登录 `403 disallowed_useragent`。
   - 开启第三方 Cookie 与 DOM Storage，在页面加载完成及生命周期切换时主动 `CookieManager.flush()` 落盘。

---

## 四、自行编译（开发者）

需要 **JDK 17** 与 **Android SDK（API 34）**：

```bash
# 运行单元测试
./gradlew testDebugUnitTest --no-daemon

# 编译 Release APK（未配置签名环境变量时默认使用 debug 签名）
./gradlew assembleRelease --no-daemon
```

产物位于 `app/build/outputs/apk/release/`。

### 使用自定义签名 / Fork 后自动发版
本项目已配置 GitHub Actions（[`.github/workflows/android.yml`](.github/workflows/android.yml)）。若你 Fork 本仓库并希望每次推送 `v*` Tag 自动构建正式签名 Release，可在仓库 `Settings → Secrets and variables → Actions` 中配置以下 4 个 Secrets（PKCS12 格式 keystore）：
- `ANDROID_KEYSTORE_BASE64`：`.p12` 证书文件的 Base64 编码
- `ANDROID_KEYSTORE_PASSWORD`：Keystore 密码
- `ANDROID_KEY_ALIAS`：Key 别名
- `ANDROID_KEY_PASSWORD`：Key 密码

---

## 五、隐私安全与免责声明

- **非官方项目**：本项目是个人开发并开源的第三方 Android WebView 封装客户端，与 Google 或 Antigravity 官方团队无任何关联。应用图标与名称仅用于本地快捷识别，相关商标与资产版权归其各自所有者所有。
- **纯本地直连**：应用仅加载官方网页 `https://antigravity.google.com` 及其官方认证域名，**不包含任何第三方统计 SDK、广告或中转服务器**，不会收集、上传或存储你的 Google 账号密码与远程会话内容。所有源码均已完整公开，欢迎自行审计与编译。

---

## 六、主要版本历史

- **v1.0.9**：安全加固（禁用明文 HTTP 与混合内容、关闭 `allowBackup` 防止 Cookie 备份泄露、仅对 Antigravity 官方域名开放 Deep Link 与 WebView 权限请求）。
- **v1.0.8**：整理并稳定 Web Notification 原生通知桥接与后台焦点状态上报。
- **v1.0.7**：修复后台 `document.hasFocus()` 状态上报，确保网页端在应用切后台时能正确触发任务完成通知。
- **v1.0.6**：新增 `WebNotificationHelper` 桥接网页通知至 Android 系统通知；优化暂停保活与空闲休眠时后台 WebView 的优雅暂停流程。
- **v1.0.5**：适配 Android 自适应图标、Android 13+ 单色主题图标与状态栏通知小图标。
- **v1.0.4**：新增 20 分钟无操作自动退避低功耗机制；开启 R8 代码与资源压缩大幅缩小 APK 体积；后台 `requestAnimationFrame` 节流至 1fps；仅 Wi-Fi 下按需持有 `WifiLock`。
- **v1.0.3**：彻底移除静音音频保活方案，改为纯 `specialUse` 前台服务；拦截 `skip-to-content-link` 避免无障碍工具误触循环重载。
- **v1.0.2**：为旧版 Android WebView 注入现代 Web API 兼容垫片，修复登录后跳转卡死问题。

---

## License

[MIT License](LICENSE)
