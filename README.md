# Apple Podcasts Android Wrapper

用于在 Android 12+ 设备上以全屏沉浸式 WebView 加载 [Apple Podcasts](https://podcasts.apple.com) 并解决后台播放、系统媒体控制、单集音频下载与睡眠定时的原生 Android 客户端工程。

我是用 Antigravity 做的，如果需要增加什么功能，自己把库下载去丢给 AI 改啊。

## 应用截图

<p align="center">
  <img src="https://github.com/user-attachments/assets/ee60a601-a8e1-4542-8181-3263ef23e766" width="280" alt="应用截图" />
</p>

## 核心功能

- **后台持续播放**：将 `BackgroundWebView` 独立托管在 `Activity` 生命周期之外（结合 `MutableContextWrapper` 与 `mediaPlayback` 前台服务），切后台、息屏、旋转屏幕均不中断音频；从“最近任务”划掉 App 或在菜单点击“停止并退出后台”时停止播放、清除通知并释放资源。
- **完整 Apple 账号登录**：清洗 WebView User-Agent（移除 `; wv` 标识）、开启第三方 Cookie 与多窗口弹窗支持（支持 `idmsa.apple.com` 登录流程），同步订阅、待播列表与播放进度。
- **链接路由拦截与接管**：静默拦截 `podcasts://`、`itms://` 等原生 App 跳转；仅放行 `*.apple.com` / `*.icloud.com` / `*.mzstatic.com` 在应用内打开；节目单中的第三方外链交由系统浏览器打开；同时支持从其他应用直接接管并打开 `podcasts.apple.com` 链接。
- **系统通知栏与锁屏控制**：通过 JS Bridge Hook 网页 `navigator.mediaSession` 与 `<audio>` 元素并桥接原生 `MediaSessionCompat`，支持封面展示、单集标题/节目名、可拖动进度条、**快退 15 秒 / 快进 30 秒**、蓝牙耳机按键、音频焦点（来电/其他媒体闪避）及拔耳机自动暂停。
- **单集音频下载**：在播客单集页点击悬浮菜单「下载本页音频」，自动解析公开音频流并做可访问性预检，调用系统下载管理器保存至 `Download/ApplePodcasts`（加密流或受限资源会给出具体原因提示）。
- **播放失败智能诊断**：拦截无法在 Android 端处理的跳转或播放失败，自动识别 Apple 原生 App 跳转、FairPlay DRM 加密、付费订阅专享、Explicit 分级未登录及第三方音频托管服务器网络/地区限制等原因并弹窗说明。
- **睡眠定时与悬浮菜单**：全屏视图搭配可自由拖动并贴边的半透明悬浮球（定时开启后实时显示倒计时），支持 **30 / 45 / 60 / 90 分钟**、**+15 分钟延长** 与 **本集结束时停止**；倒计时最后 8 秒平滑线性淡出音量后暂停，下次重新播放自动恢复原始音量；菜单内同时提供刷新页面、回到首页、分享当前链接等快捷操作。

## 技术栈

- **语言与构建**：Kotlin + Gradle Kotlin DSL（AGP `9.5.3` / Kotlin `2.2.10` / JDK 17）
- **系统要求**：`minSdk = 31`（Android 12+），`compileSdk / targetSdk = 35`（适配 Android 13–15 通知权限与 `FOREGROUND_SERVICE_MEDIA_PLAYBACK`）

## 构建与运行

1. 使用 **Android Studio**（Ladybug 或更新版本）直接打开项目根目录，等待 Gradle 同步完成即可安装调试。
2. 如使用命令行构建，请先安装 **Android SDK（Platform 35 / Build-Tools 35）** 并在项目根目录创建 `local.properties` 指定 `sdk.dir`，随后生成或执行 Gradle Wrapper 构建 Debug APK：

```powershell
gradle :app:assembleDebug
```

## 国产 ROM 防杀后台建议

点击应用内右下角悬浮球打开控制菜单，点击 **“允许后台使用”** 设为无限制；部分系统（如 MIUI/HyperOS、ColorOS、OriginOS、HarmonyOS）还建议在最近任务卡片中锁定本应用或允许自启动，以防息屏长时间播放时系统强杀进程。
