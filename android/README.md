# 小说阅读器 · 安卓壳（青灵）

薄 WebView 壳，解决 Via / vivo 浏览器全屏强制横屏、无法装 PWA 的问题。

- 包名 `com.qingling.xiaoshuo`，应用名「小说阅读器」，竖屏锁定 + 沉浸式全屏（状态栏/导航栏隐藏，边缘滑动临时唤出）。
- 打开即加载 https://qingling231011.github.io/xiaoshuo/ ，**网页内容每次启动从 GitHub Pages 热更新**，推新版网页不用重装 App。
- 离线保底（v1.0.7 起）：APK 内置一份网页（构建时从网页仓库拷入 `assets/web/`，v1.0.14 内置网页 v2.1.28）。断网、GitHub 连不上或 15 秒加载不完时，在**同一个 github.io 地址**下拦截请求喂内置副本——源不变，IndexedDB 书架/进度与在线版同一份，不分家；有网仍走热更新。离线时检测新版本如实提示断网（不拿内置版冒充最新），`sw.js` 离线不喂内置版以免降级已装的 Service Worker。v1.0.14 起兜底不再整会话锁死：触发时玻璃提示「当前为离线内置版」，网络恢复（系统网络回调/回前台/拦截探活）探通 `version.json` 后自动复位并提示刷新用最新版，不打断正在读的页面；ServiceWorker 通道拦截需 API 24+，minSdk 26 已覆盖，下调 minSdk 时需重评估。
- 日夜跟随系统（v1.0.9 起）：`configChanges` 含 `uiMode`，系统切换深色/日间时 Activity 不重建、页面不重载，网页 `prefers-color-scheme` 实时跟随。
- 开屏跟随系统日/夜（v1.0.10 起）：系统深色模式冷启动为深色开屏（深蓝灰→暖暗渐变 + 浅色标题，与网页夜间氛围一致），日间保持浅色开屏；窗口背景（drawable/drawable-night）、WebView 初始背景、splash 层三处同色，第一帧不闪浅色。
- 书架数据（IndexedDB）存在 App 自己的空间，与浏览器分开；首次使用用整库备份 zip 导入。
- 导入书籍：系统文件选择器（多选，取消/异常必回调不悬空）；导出备份/笔记：拦截 blob 下载，v1.0.14 起经 `saveBase64Start/Chunk/End` 分块（768KB/块）流式过桥写临时文件、校验总字节数后发布到「下载」文件夹，大库不整包 base64 占内存；旧整包 `saveBase64` 保留兼容。
- 原生电量桥（v1.0.14 起）：`AndroidBridge.getBattery()` 返回 JSON 字符串 `{level:0-1, charging:bool}`（拿不到返回 `{}`，网页降级只显示时间）；电量/充电变化时壳推 `window.__onBatteryChanged(json)`，回前台重推。
- 外链（v1.0.14 起）：`target="_blank"`/`window.open` 经 `onCreateWindow` 接住，外部 http/https 跳系统浏览器、自家站回主 WebView；下载兜底与外链共用 http/https 白名单。
- APK 更新玻璃化（v1.0.13 起）：更新流程不再弹原生 AlertDialog，壳只推状态给网页玻璃 sheet（桥方法 `downloadApkUpdate` / `cancelApkDownload` / `installApkUpdate` / `openInstallPermission` / `requestApkUpdateState`）；下载进度实时推、可取消、去重；壳内提示改走网页玻璃 toast，崩溃提示改走网页玻璃弹窗；离线兜底错误页跟随系统日/夜。系统安装器、文件选择器、系统权限弹窗是安卓系统自己的，改不了。
- 原生日夜接口（v1.0.12 起）：网页跟随系统档优先问 `AndroidBridge.isSystemDark()`（直接读系统 uiMode），系统切日/夜时壳主动推 `window.__onSystemThemeChanged()`；旧壳没有该方法时网页回退 matchMedia。
- 原生震动桥（v1.0.11 起）：网页在壳内经 `AndroidBridge.vibrate(ms)` 走原生 Vibrator 单次脉冲（USAGE_TOUCH，跟随系统触感强度；分级时长/开关/强度仍由网页设置决定，绝不连震）。Android WebView 的 `navigator.vibrate` 即使声明 VIBRATE 权限也常静默无-op，不能依赖。
- 震动、文件导入、本地存储均已开权限。
- 帧率（v1.0.6 起，v1.0.8 补 WebView 生命周期 onPause/onResume 与获焦延后重申刷新率）：窗口显式硬件加速 + 向系统请求同分辨率最高刷新率模式（120Hz 设备不再停默认 60Hz 档，后台回来/获焦时重复声明）；WebView 显式硬件层、离屏预光栅化、渲染优先级 HIGH、关原生滚动条/边缘辉光；Safe Browsing 关（壳只加载自家 GitHub Pages，外部链接跳系统浏览器）；缓存保持 LOAD_DEFAULT 保网页热更新。

## 壳自更新

启动时每天最多检测一次 GitHub Releases 最新版（tag 形如 `app-v1.0.2`），有新版弹窗 → App 内下载 APK → 拉起系统安装（需用户确认，安卓规定不能静默安装）。网页也可调用 `AndroidBridge.checkUpdate()` 手动检测，`AndroidBridge.appVersion()` 返回壳版本。

检测主通道走 `github.com/.../releases/latest` 重定向解析 tag，不占 GitHub API 未登录限额（60 次/小时/IP，v1.0.4 以前只走 API，移动网络共享 IP 容易 403）；API 仅作兜底。下载地址按 `releases/download/<tag>/xiaoshuo-app-v<版本号>.apk` 拼接，所以 Release 附件必须保持这个命名。v1.0.14 起下载完做完整性校验：字节数与 Content-Length 一致、系统能解析且包名/版本与待更新版一致才进安装器，截断/损坏包删掉并在玻璃 sheet 报错重试；SHA-256 记日志并推给网页（Release 无预期哈希，靠大小+解析校验，哈希供人工核对）。安装 URI 只经 `ApkFileProvider.uriForFile()` 生成（无 AndroidX 依赖，用不了 androidx FileProvider）。

发新版壳：改 `build.sh` 的 `VERSION_NAME/VERSION_CODE`（或环境变量传入）重新打包，把 APK 传到仓库 Releases，tag 用 `app-v<版本号>`。签名必须用同一把钥匙才能覆盖安装且不丢数据。

## 构建

无 Gradle，手动流水线（aapt2 → javac → d8 → zipalign → apksigner）：

```bash
./build.sh            # 产物 dist/xiaoshuo-app-v1.0.14.apk（自动拷入同级 ../xiaoshuo 网页作离线保底）
VERSION_NAME=1.0.14 VERSION_CODE=15 ./build.sh
```

工具链在 `~/workspace/android-toolchain/`（JDK 17 Temurin + Android build-tools 34.0.0 + platform android-34，用户空间安装，无 sudo）。sdkmanager 因代理鉴权不可用，SDK 包为 dl.google.com 官方 zip 直下解压。

签名钥匙 `signing/xiaoshuo.keystore` 与密码 `signing/signing.properties` **不进 git**（已在 .gitignore），务必单独备份——丢了就无法覆盖升级已装的 App。
