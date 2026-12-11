package com.qingling.xiaoshuo;

import android.Manifest;
import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.content.res.Configuration;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.Base64;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.DownloadListener;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.ServiceWorkerClient;
import android.webkit.ServiceWorkerController;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import java.util.HashMap;
import java.util.Map;
import android.widget.Toast;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.view.Display;
import android.view.Gravity;
import android.graphics.drawable.GradientDrawable;
import android.widget.TextView;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import android.content.Context;
import java.io.PrintWriter;
import java.io.StringWriter;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Thin WebView shell for the xiaoshuo reader.
 * Web content hot-updates from GitHub Pages on every launch;
 * the shell itself self-updates from GitHub Releases (tag app-vX.Y.Z).
 */
public class MainActivity extends Activity {
    private static final String HOME_URL = "https://qingling231011.github.io/xiaoshuo/";
    private static final String APP_VERSION = "1.0.13";
    // Primary update check goes through the github.com "latest release" redirect,
    // which does not consume the unauthenticated GitHub API quota (60 req/hour/IP;
    // shared/mobile IPs hit 403 rate-limit easily — 泰英 hit exactly that).
    private static final String RELEASE_LATEST_PAGE =
            "https://github.com/qingling231011/xiaoshuo/releases/latest";
    private static final String RELEASE_DOWNLOAD_BASE =
            "https://github.com/qingling231011/xiaoshuo/releases/download/";
    private static final String RELEASE_API =
            "https://api.github.com/repos/qingling231011/xiaoshuo/releases/latest";
    private static final int REQ_FILE = 1001;
    private static final long UPDATE_THROTTLE_MS = 24L * 60 * 60 * 1000;

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private boolean fallbackShown = false;
    // v1.0.7 离线保底：APK 内置一份网页（assets/web/，构建时从网页仓库拷入，
    // 构建时拷入当时最新网页）。有网照常从 GitHub Pages 热更新；断网或主框架加载
    // 失败时，在**同一个** https://qingling231011.github.io/xiaoshuo/ 地址下
    // 拦截请求喂内置副本——源（origin）不变，IndexedDB 书架/进度与在线版
    // 同一份，不会像 file:// 那样把数据劈成两份。
    private volatile boolean offlineFallback = false;
    private volatile boolean pageFinishedOnce = false;
    // v1.0.13 APK 更新玻璃化（泰英：App 内界面全部剥离原生安卓样式，
    // 改走网页玻璃弹窗；系统安装器最后一步改不了除外）：更新流程的
    // 状态全部存在这里，壳只推状态给网页渲染，不再弹原生 AlertDialog。
    private volatile String pendingUpdateUrl = null;
    private volatile String pendingUpdateVersion = null;
    private volatile File downloadedApk = null;
    private volatile boolean apkDownloadRunning = false;
    private volatile boolean apkCancelRequested = false;
    private volatile String lastApkStateJson = null; // 最后一次推给网页的更新状态
    private volatile String pendingCrashNotice = null; // 启动时崩溃提示，等页面起来再推玻璃弹窗
    private View splashView;
    private TextView splashTitle;
    private FrameLayout rootFrame;
    private boolean splashDismissed = false;

    // ---- crash log + breadcrumbs (vivo crash-on-launch diagnosis) ----
    private void crumb(String stage) {
        try {
            File f = new File(getFilesDir(), "breadcrumbs.log");
            try (FileOutputStream out = new FileOutputStream(f, true)) {
                out.write((System.currentTimeMillis() + " " + stage + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) { }
    }

    private void writeCrashLog(String text) {
        try {
            File f = new File(getFilesDir(), "last-crash.log");
            try (FileOutputStream out = new FileOutputStream(f)) {
                out.write(text.getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) { }
        // Also drop a copy in Downloads so the user can send it without a cable.
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                ContentValues v = new ContentValues();
                v.put(MediaStore.Downloads.DISPLAY_NAME, "xiaoshuo-crash.log");
                v.put(MediaStore.Downloads.MIME_TYPE, "text/plain");
                v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                if (uri != null) {
                    try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                        out.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                }
            } else {
                File dir = getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
                if (dir != null) {
                    try (FileOutputStream out = new FileOutputStream(new File(dir, "xiaoshuo-crash.log"))) {
                        out.write(text.getBytes(StandardCharsets.UTF_8));
                    }
                }
            }
        } catch (Throwable ignored) { }
    }

    private void installCrashHandler() {
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((thread, err) -> {
            try {
                StringWriter sw = new StringWriter();
                err.printStackTrace(new PrintWriter(sw));
                String crumbs = "";
                try {
                    File f = new File(getFilesDir(), "breadcrumbs.log");
                    if (f.exists()) crumbs = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                } catch (Throwable ignored) { }
                writeCrashLog("小说阅读器崩溃日志\n设备: " + Build.MANUFACTURER + " " + Build.MODEL
                        + "\nAndroid: " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")"
                        + "\nWebView: " + safeWebViewVersion()
                        + "\n--- 启动阶段 ---\n" + crumbs
                        + "\n--- 异常 ---\n" + sw);
            } catch (Throwable ignored) { }
            if (prev != null) prev.uncaughtException(thread, err);
        });
    }

    private String safeWebViewVersion() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                android.content.pm.PackageInfo pi = WebView.getCurrentWebViewPackage();
                if (pi != null) return pi.packageName + " " + pi.versionName;
            }
        } catch (Throwable ignored) { }
        return "unknown";
    }

    private void showPreviousCrashIfAny() {
        try {
            File f = new File(getFilesDir(), "last-crash.log");
            if (!f.exists()) return;
            String text = new String(java.nio.file.Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
            f.delete();
            String summary = text.length() > 900 ? text.substring(0, 900) : text;
            // v1.0.13：不再弹原生 AlertDialog——页面还没起来时先存着，
            // onPageFinished 后推给网页，用玻璃弹窗显示（见 maybeShowCrashNotice）。
            pendingCrashNotice = "崩溃日志已存到下载文件夹 xiaoshuo-crash.log，发给青灵就能定位。\n\n" + summary;
        } catch (Throwable ignored) { }
    }


    // v1.0.4 启动屏：与网页氛围同色的渐变 + 居中图标，页面就绪后淡出。
    // 旧版 windowBackground/WebView 背景是纯蓝 #0a84ff，加载期间整屏蓝闪（泰英反馈）。
    // v1.0.10 开屏跟随系统日/夜（泰英反馈：系统深色时开屏闪浅色与深色界面不一致）：
    // 窗口背景走 drawable / drawable-night 资源（冷启动第一帧即对色），
    // WebView 初始背景与 splash 层按 uiMode 取同套颜色，三处一致不闪。
    // 深色取网页夜间氛围：深蓝灰 #1c222c → 暖暗 #1f1b16，标题浅色字 #e8f1fb。
    private boolean isNightMode() {
        try {
            int mode = getResources().getConfiguration().uiMode
                    & Configuration.UI_MODE_NIGHT_MASK;
            return mode == Configuration.UI_MODE_NIGHT_YES;
        } catch (Throwable ignored) { return false; }
    }
    private GradientDrawable ambientGradient() {
        if (isNightMode()) {
            return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    new int[]{Color.parseColor("#1c222c"), Color.parseColor("#1e2126"),
                            Color.parseColor("#211d18"), Color.parseColor("#1f1b16")});
        }
        return new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#eaf2fb"), Color.parseColor("#f2f7fc"),
                        Color.parseColor("#f7f4ec"), Color.parseColor("#f6f1e7")});
    }
    private int splashTitleColor() {
        return Color.parseColor(isNightMode() ? "#e8f1fb" : "#2b2118");
    }
    private int webViewBgColor() {
        return Color.parseColor(isNightMode() ? "#1c222c" : "#eaf2fb");
    }
    private View buildSplash() {
        FrameLayout root = new FrameLayout(this);
        // 硬件层：淡出只走 GPU alpha 合成，不逐帧重绘渐变/图标。
        try { root.setLayerType(View.LAYER_TYPE_HARDWARE, null); } catch (Throwable ignored) { }
        root.setBackground(ambientGradient());
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setGravity(Gravity.CENTER);
        ImageView icon = new ImageView(this);
        try { icon.setImageResource(getResources().getIdentifier("ic_launcher", "mipmap", getPackageName())); }
        catch (Throwable ignored) { }
        int iconPx = Math.round(96 * getResources().getDisplayMetrics().density);
        col.addView(icon, new LinearLayout.LayoutParams(iconPx, iconPx));
        TextView title = new TextView(this);
        splashTitle = title;
        title.setText("小说阅读器");
        title.setTextSize(20);
        title.setTextColor(splashTitleColor());
        title.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams tp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        tp.topMargin = Math.round(16 * getResources().getDisplayMetrics().density);
        col.addView(title, tp);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.CENTER);
        root.addView(col, cp);
        return root;
    }
    private void dismissSplash() {
        if (splashDismissed || splashView == null) return;
        splashDismissed = true;
        final View v = splashView;
        try {
            v.animate().alpha(0f).setDuration(360)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(1.6f))
                    .withEndAction(() -> {
                try { ((android.view.ViewGroup) v.getParent()).removeView(v); } catch (Throwable ignored) { }
            }).start();
        } catch (Throwable e) {
            try { v.setVisibility(View.GONE); } catch (Throwable ignored) { }
        }
        // 兜底：动画被系统打断也绝不挡住书架
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { v.setVisibility(View.GONE); } catch (Throwable ignored) { }
        }, 900);
    }

    // 页面 finished != 首帧画稳：等 WebView 视觉状态回调（首帧真正上屏）
    // 再多留一帧让书架布局稳定，然后淡出启动屏，避免进 App 时
    // 启动屏已消失、书架还在跳/闪的那一下。回调不来有 6 秒兜底。
    private void dismissSplashWhenPainted() {
        if (splashDismissed) return;
        try {
            if (webView != null && Build.VERSION.SDK_INT >= 23) {
                webView.postVisualStateCallback(1, new WebView.VisualStateCallback() {
                    @Override
                    public void onComplete(long requestId) {
                        new Handler(Looper.getMainLooper()).postDelayed(
                                MainActivity.this::dismissSplash, 90);
                    }
                });
                return;
            }
        } catch (Throwable ignored) { }
        dismissSplash();
    }

    // 运行中系统切日/夜：configChanges 含 uiMode，Activity 不重建、网页实时跟随；
    // 若开屏还没淡出，把开屏三处颜色同步换过去，不留浅色残影。
    // v1.0.12：同时主动推给网页（WebView 的 media-query 变化事件可能不发，
    // 尤其应用在后台时改系统日夜），网页跟随档收到即重算。
    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        try {
            if (!splashDismissed) {
                if (rootFrame != null) rootFrame.setBackground(ambientGradient());
                if (splashView != null) splashView.setBackground(ambientGradient());
                if (splashTitle != null) splashTitle.setTextColor(splashTitleColor());
                if (webView != null) webView.setBackgroundColor(webViewBgColor());
            }
            if (webView != null) webView.evaluateJavascript(
                    "window.__onSystemThemeChanged&&window.__onSystemThemeChanged()", null);
        } catch (Throwable ignored) { }
    }

    private boolean isOnline() {
        try {
            ConnectivityManager cm = (ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
            if (cm == null) return true;
            Network net = cm.getActiveNetwork();
            if (net == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(net);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Throwable ignored) {
            return true; // 判断不了就当有网，走正常热更新路径
        }
    }

    private WebResourceResponse emptyResponse(int code, String reason) {
        Map<String, String> headers = new HashMap<>();
        headers.put("Cache-Control", "no-store");
        return new WebResourceResponse("text/plain", "utf-8", code, reason, headers,
                new java.io.ByteArrayInputStream(new byte[0]));
    }

    /**
     * 离线时拦截自家 GitHub Pages 的外壳文件请求，喂 APK 内置副本。
     * 返回 null = 不拦截，走正常网络（热更新）。
     * WebViewClient 与 ServiceWorkerClient 共用：SW 的 network-first fetch
     * 不经过 WebViewClient，必须在 SW 通道同样拦截，否则断网时 SW 缓存
     * 一旦被清，导航会直接失败、白屏。
     */
    private WebResourceResponse interceptShell(WebResourceRequest request) {
        try {
            if (request == null || !"GET".equalsIgnoreCase(request.getMethod())) return null;
            Uri uri = request.getUrl();
            if (uri == null || !"qingling231011.github.io".equals(uri.getHost())) return null;
            String path = uri.getPath();
            if (path == null) return null;
            if (!offlineFallback && isOnline()) return null; // 有网：热更新，不碰
            String asset = null;
            String mime = null;
            String encoding = "utf-8";
            if (path.equals("/xiaoshuo") || path.equals("/xiaoshuo/")
                    || path.equals("/xiaoshuo/index.html")) {
                // 检测新版本是 fetch("index.html?check=...")：离线时不能拿
                // 内置版冒充最新版，返回 504 让页面如实提示断网。
                String query = uri.getQuery();
                if (query != null && query.contains("check=")) {
                    return emptyResponse(504, "Offline");
                }
                asset = "web/index.html"; mime = "text/html";
            } else if (path.equals("/xiaoshuo/sw.js")) {
                // 离线不喂内置 sw.js：避免已装的较新 SW 被旧脚本"降级"替换、
                // 清掉新缓存。注册/更新失败页面已有 catch，不打扰阅读；
                // 离线打开靠本拦截，不靠 SW。
                return emptyResponse(504, "Offline");
            } else if (path.equals("/xiaoshuo/manifest.webmanifest")) {
                asset = "web/manifest.webmanifest"; mime = "application/manifest+json";
            } else if (path.equals("/xiaoshuo/CHANGELOG.md")) {
                asset = "web/CHANGELOG.md"; mime = "text/markdown";
            } else if (path.equals("/xiaoshuo/icons/icon-192.png")
                    || path.equals("/xiaoshuo/icons/icon-512.png")) {
                asset = "web" + path.substring("/xiaoshuo".length());
                mime = "image/png"; encoding = null;
            } else {
                return null;
            }
            InputStream in = getAssets().open(asset);
            Map<String, String> headers = new HashMap<>();
            headers.put("Cache-Control", "no-store");
            return new WebResourceResponse(mime, encoding, 200, "OK", headers, in);
        } catch (Throwable e) {
            crumb("interceptShell failed: " + e);
            return null;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        installCrashHandler();
        crumb("onCreate start");
        try { requestWindowFeature(Window.FEATURE_NO_TITLE); } catch (Throwable ignored) { }
        try { applyImmersive(); crumb("immersive ok"); }
        catch (Throwable e) { crumb("immersive failed: " + e); }

        try {
            webView = new WebView(this);
            crumb("webview created");
        } catch (Throwable e) {
            crumb("webview failed: " + e);
            TextView tv = new TextView(this);
            tv.setText("小说阅读器\n\n这台手机的 WebView 组件打不开，所以应用启动失败。\n错误：" + e
                    + "\n\n请到应用商店更新「Android System WebView」或系统浏览器后重试。");
            tv.setTextSize(17);
            tv.setPadding(56, 120, 56, 56);
            setContentView(tv);
            return;
        }
        try { webView.setBackgroundColor(webViewBgColor()); } catch (Throwable ignored) { }
        try {
            // 显式硬件层：WebView 合成走 GPU，避免软件绘制路径在动画时掉帧。
            webView.setLayerType(View.LAYER_TYPE_HARDWARE, null);
            // 原生滚动条/边缘辉光会与网页自己的 UI 叠加逐帧重绘，关掉。
            webView.setVerticalScrollBarEnabled(false);
            webView.setHorizontalScrollBarEnabled(false);
            webView.setOverScrollMode(View.OVER_SCROLL_NEVER);
        } catch (Throwable ignored) { }
        try {
            webView.setFitsSystemWindows(false);
            webView.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Throwable ignored) { }
        FrameLayout frame = new FrameLayout(this);
        rootFrame = frame;
        frame.setBackground(ambientGradient());
        frame.addView(webView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        try { splashView = buildSplash(); frame.addView(splashView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)); }
        catch (Throwable e) { crumb("splash failed: " + e); splashView = null; }
        setContentView(frame);
        applyImmersive();
        crumb("content view set");

        WebSettings s;
        try { s = webView.getSettings(); } catch (Throwable e) { crumb("settings failed: " + e); s = null; }
        if (s != null) {
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(true);
        s.setAllowContentAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);
        // LOAD_DEFAULT：尊重 HTTP 缓存头 + Service Worker，网页热更新不被旧缓存挡住；
        // LOAD_CACHE_ELSE_NETWORK 虽快但会让新版网页迟迟不生效，不用。
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        // 离屏预光栅化：滑入/横滑即将露出的内容提前在 GPU 光栅化，减少滑动中途补绘卡顿。
        try { s.setOffscreenPreRaster(true); } catch (Throwable ignored) { }
        // 渲染优先级拉满（旧 API，新版 WebView 可能忽略，无副作用）。
        try { s.setRenderPriority(WebSettings.RenderPriority.HIGH); } catch (Throwable ignored) { }
        // Safe Browsing 关：壳只加载自家 GitHub Pages，外部链接一律跳系统浏览器
        // （见 shouldOverrideUrlLoading），不加载任意第三方页面；关掉可省去
        // 每次导航的安全浏览查询开销与偶发延迟。
        try { s.setSafeBrowsingEnabled(false); } catch (Throwable ignored) { }
        s.setUserAgentString(s.getUserAgentString() + " XiaoshuoApp/" + APP_VERSION);
        }
        try { WebView.setWebContentsDebuggingEnabled(false); } catch (Throwable ignored) { }
        crumb("settings ok");

        try { webView.setHapticFeedbackEnabled(true); } catch (Throwable ignored) { }
        webView.addJavascriptInterface(new Bridge(), "AndroidBridge");
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback,
                                             FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent intent = new Intent(Intent.ACTION_GET_CONTENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
                try {
                    startActivityForResult(Intent.createChooser(intent, "选择书籍文件"), REQ_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                String url = request.getUrl().toString();
                if (url.startsWith("https://qingling231011.github.io/")) return false;
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception ignored) { }
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view,
                                                              WebResourceRequest request) {
                return interceptShell(request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                pageFinishedOnce = true;
                injectDownloadHook();
                applyImmersive();
                dismissSplashWhenPainted();
                maybeShowCrashNotice();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request.isForMainFrame() && !offlineFallback) {
                    // 有网但 GitHub 连不上（或 SW 缓存被清）：切离线保底，
                    // 同地址重载，拦截器喂内置网页，书架数据原样在。
                    offlineFallback = true;
                    crumb("main frame error, offline fallback: " + error);
                    view.loadUrl(HOME_URL);
                    return;
                }
                if (request.isForMainFrame() && !fallbackShown) {
                    fallbackShown = true;
                    // v1.0.13：兜底错误页也跟随系统日/夜、圆角玻璃卡样式，
                    // 不再是白底蓝按钮的老样式（仍是网页，不是原生对话框）。
                    String html = "<!doctype html><html lang=zh><meta charset=utf-8>"
                            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                            + "<meta name=color-scheme content='light dark'>"
                            + "<style>body{font-family:sans-serif;margin:0;min-height:100vh;display:flex;"
                            + "align-items:center;justify-content:center;text-align:center;"
                            + "background:#eaf2fb;color:#123}"
                            + "@media(prefers-color-scheme:dark){body{background:#1c222c;color:#e8f1fb}}"
                            + ".card{background:rgba(255,255,255,.72);border-radius:28px;padding:32px 28px;"
                            + "box-shadow:0 12px 40px rgba(20,60,120,.18);max-width:320px;margin:16px}"
                            + "@media(prefers-color-scheme:dark){.card{background:rgba(38,48,64,.82)}}"
                            + "button{font-size:17px;padding:12px 40px;border:0;border-radius:999px;"
                            + "background:linear-gradient(160deg,#6db3f2,#2f7fe0);color:#fff}</style>"
                            + "<body><div class=card><h2>小说阅读器</h2>"
                            + "<p>网络没连上，书架暂时打不开。<br>连上网后点重试。</p>"
                            + "<button onclick=\"location.href='" + HOME_URL + "'\">重试</button></div></body></html>";
                    view.loadDataWithBaseURL(HOME_URL, html, "text/html", "utf-8", null);
                    dismissSplash();
                }
            }
        });
        webView.setDownloadListener(new DownloadListener() {
            @Override
            public void onDownloadStart(String url, String userAgent, String contentDisposition,
                                        String mimeType, long contentLength) {
                try {
                    startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
                } catch (Exception e) {
                    toast("无法下载：" + url);
                }
            }
        });

        // SW 通道同样拦截（见 interceptShell 注释）。
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                ServiceWorkerController.getInstance().setServiceWorkerClient(
                        new ServiceWorkerClient() {
                            @Override
                            public WebResourceResponse shouldInterceptRequest(
                                    WebResourceRequest request) {
                                return interceptShell(request);
                            }
                        });
            }
        } catch (Throwable e) { crumb("sw client failed: " + e); }

        try {
            if (savedInstanceState != null) {
                webView.restoreState(savedInstanceState);
            } else {
                webView.loadUrl(HOME_URL);
            }
            crumb("loadUrl ok");
        } catch (Throwable e) {
            crumb("loadUrl failed: " + e);
            try { webView.loadUrl(HOME_URL); } catch (Throwable ignored) { }
        }
        new Handler(Looper.getMainLooper()).postDelayed(this::dismissSplash, 6000);
        // 看门狗：有网但 15 秒主框架还没加载完（GitHub 被墙/极慢），
        // 切离线保底打开内置版，不让泰英对着启动屏干等；下次打开有网
        // 仍走热更新。已加载过一次的页面不再触发。
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            if (!pageFinishedOnce && !offlineFallback && webView != null) {
                offlineFallback = true;
                crumb("watchdog offline fallback");
                try { webView.loadUrl(HOME_URL); } catch (Throwable ignored) { }
            }
        }, 15000);
        showPreviousCrashIfAny();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { maybeCheckUpdate(false); } catch (Throwable ignored) { }
        }, 6000);
    }

    // v1.0.6 帧率稳定性：向系统明确请求本机最高刷新率（泰英手机 120Hz）。
    // 只在同分辨率模式里挑最高刷新率，避免切模式时分辨率变化引起重排；
    // preferredRefreshRate 只是偏好，系统仍可因省电/发热降帧——壳能做的是
    // 不让窗口停在默认 60Hz 档。onCreate/onResume/获焦时重复声明，
    // 防止从后台回来或系统栏唤出后刷新率档位被重置。
    private void applyHighRefreshRate() {
        try {
            Window w = getWindow();
            w.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED);
            WindowManager.LayoutParams lp = w.getAttributes();
            float best = 0f;
            int bestModeId = 0;
            try {
                Display display = getWindowManager().getDefaultDisplay();
                Display.Mode current = display.getMode();
                for (Display.Mode mode : display.getSupportedModes()) {
                    if (mode.getPhysicalWidth() == current.getPhysicalWidth()
                            && mode.getPhysicalHeight() == current.getPhysicalHeight()
                            && mode.getRefreshRate() > best) {
                        best = mode.getRefreshRate();
                        bestModeId = mode.getModeId();
                    }
                }
                // 同模式的 alternativeRefreshRates 里可能有更高档（如 120Hz
                // 作为 60Hz 模式的备选），一并考虑。
                for (float rate : current.getAlternativeRefreshRates()) {
                    if (rate > best) best = rate;
                }
                if (current.getRefreshRate() > best) best = current.getRefreshRate();
            } catch (Throwable ignored) { }
            if (bestModeId != 0) lp.preferredDisplayModeId = bestModeId;
            // 至少请求 120Hz；设备不支持时系统自动取最接近的档位。
            lp.preferredRefreshRate = Math.max(best, 120f);
            w.setAttributes(lp);
        } catch (Throwable ignored) { }
    }

    private void applyImmersive() {
        applyHighRefreshRate();
        try {
        Window w = getWindow();
        // Edge-to-edge into the punch-hole cutout area (Android 15/16 black-bar fix):
        // without shortEdges the system letterboxes content below the cutout.
        try {
            if (Build.VERSION.SDK_INT >= 28) {
                WindowManager.LayoutParams lp = w.getAttributes();
                lp.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
                w.setAttributes(lp);
            }
        } catch (Throwable ignored) { }
        try {
            w.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
            w.clearFlags(WindowManager.LayoutParams.FLAG_TRANSLUCENT_STATUS
                    | WindowManager.LayoutParams.FLAG_TRANSLUCENT_NAVIGATION);
            w.setStatusBarColor(Color.TRANSPARENT);
            w.setNavigationBarColor(Color.TRANSPARENT);
            if (Build.VERSION.SDK_INT >= 29) {
                w.setStatusBarContrastEnforced(false);
                w.setNavigationBarContrastEnforced(false);
            }
        } catch (Throwable ignored) { }
        try { w.getDecorView().setFitsSystemWindows(false); } catch (Throwable ignored) { }
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
            }
        } else {
            w.getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
        } catch (Throwable ignored) { }
    }

    @Override
    protected void onResume() {
        super.onResume();
        // v1.0.8 WebView 生命周期：后台回来显式恢复 WebView 渲染/
        // 定时器，再重申沉浸式+最高刷新率，避免回前台头几帧停在
        // 旧档位或 rAF 节奏未恢复就滑动。
        try { if (webView != null) { webView.onResume(); webView.resumeTimers(); } }
        catch (Throwable ignored) { }
        applyImmersive();
        try { getWindow().getDecorView().post(this::applyImmersive); } catch (Throwable ignored) { }
    }

    @Override
    protected void onPause() {
        // v1.0.8 进后台暂停 WebView 渲染与 JS 定时器：后台不空转
        // 耗电抢帧，回前台由 onResume 恢复；书架数据在 IndexedDB，
        // 暂停不丢数据。
        try { if (webView != null) { webView.onPause(); webView.pauseTimers(); } }
        catch (Throwable ignored) { }
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            applyImmersive();
            // 获焦后下一帧再重申一次：系统栏唤出/切回应用时刷新率
            // 档位可能在获焦瞬间被系统重置（与 onResume 同做法）。
            try { getWindow().getDecorView().post(this::applyImmersive); }
            catch (Throwable ignored) { }
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE && fileCallback != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null) {
                if (data.getClipData() != null) {
                    int n = data.getClipData().getItemCount();
                    result = new Uri[n];
                    for (int i = 0; i < n; i++) result[i] = data.getClipData().getItemAt(i).getUri();
                } else if (data.getData() != null) {
                    result = new Uri[]{data.getData()};
                }
            }
            fileCallback.onReceiveValue(result);
            fileCallback = null;
        }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        if (webView != null) webView.saveState(outState);
    }

    // v1.0.13 全面剥离原生界面（泰英）：壳内提示（更新/下载/导出/
    // 安装等）全部走网页玻璃 toast；页面还没起来时才用原生 Toast 兜底一次。
    private void pushToWeb(String js) {
        try {
            WebView w = webView;
            if (w == null) return;
            runOnUiThread(() -> { try { w.evaluateJavascript(js, null); } catch (Throwable ignored) { } });
        } catch (Throwable ignored) { }
    }
    private void toast(String msg) {
        if (pageFinishedOnce) {
            pushToWeb("window.__onShellToast && window.__onShellToast(" + JSONObject.quote(msg) + ")");
            return;
        }
        final String m = msg;
        runOnUiThread(() -> Toast.makeText(this, m, Toast.LENGTH_LONG).show());
    }
    // 崩溃提示：页面起来后用网页玻璃弹窗显示（v2.1.16 __onShellNotice）。
    private void maybeShowCrashNotice() {
        String notice = pendingCrashNotice;
        if (notice == null) return;
        pendingCrashNotice = null;
        try {
            JSONObject o = new JSONObject();
            o.put("title", "上次打开崩溃了");
            o.put("text", notice);
            pushToWeb("window.__onShellNotice && window.__onShellNotice(" + o.toString() + ")");
        } catch (Throwable ignored) { }
    }
    // 把更新状态推给网页玻璃 sheet（v2.1.16 __onApkUpdate）。
    private void pushApkState(JSONObject st) {
        try {
            lastApkStateJson = st.toString();
            pushToWeb("window.__onApkUpdate && window.__onApkUpdate(" + lastApkStateJson + ")");
        } catch (Throwable ignored) { }
    }
    private JSONObject apkState(String state) {
        try {
            JSONObject o = new JSONObject();
            o.put("state", state);
            if (pendingUpdateVersion != null) o.put("version", pendingUpdateVersion);
            return o;
        } catch (Throwable e) { return new JSONObject(); }
    }

    /** Intercept blob: anchor downloads (backup zip / notes export) -> native save. */
    private void injectDownloadHook() {
        String js = "(function(){if(window.__xsHook)return;window.__xsHook=1;"
                + "document.addEventListener('click',function(e){"
                + "var a=e.target.closest&&e.target.closest('a[download]');"
                + "if(!a||!a.href||a.href.indexOf('blob:')!==0)return;"
                + "e.preventDefault();e.stopPropagation();"
                + "var name=a.getAttribute('download')||'download';"
                + "fetch(a.href).then(function(r){return r.blob()}).then(function(b){"
                + "var fr=new FileReader();fr.onload=function(){"
                + "var s=String(fr.result);var i=s.indexOf(',');"
                + "AndroidBridge.saveBase64(name,b.type||'application/octet-stream',s.slice(i+1));};"
                + "fr.readAsDataURL(b);}).catch(function(err){AndroidBridge.toast('导出失败：'+err)});"
                + "},true);})();";
        webView.evaluateJavascript(js, null);
    }

    // 原生单次震动脉冲：USAGE_TOUCH 触感用途（跟随系统触感强度），
    // API 31+ 走 VibratorManager + VibrationAttributes，旧版走 Vibrator。
    private void nativeVibrate(int ms) {
        try {
            int dur = Math.max(1, Math.min(200, ms));
            Vibrator vib;
            if (Build.VERSION.SDK_INT >= 31) {
                VibratorManager vm = (VibratorManager) getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vib = vm != null ? vm.getDefaultVibrator() : null;
            } else {
                vib = (Vibrator) getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vib == null || !vib.hasVibrator()) return;
            VibrationEffect effect = VibrationEffect.createOneShot(dur, VibrationEffect.DEFAULT_AMPLITUDE);
            if (Build.VERSION.SDK_INT >= 31) {
                VibrationAttributes attrs = new VibrationAttributes.Builder()
                        .setUsage(VibrationAttributes.USAGE_TOUCH).build();
                vib.vibrate(effect, attrs);
            } else {
                vib.vibrate(effect);
            }
        } catch (Throwable ignored) { }
    }

    public class Bridge {
        @JavascriptInterface
        public void toast(String msg) { MainActivity.this.toast(msg); }

        @JavascriptInterface
        public String appVersion() { return APP_VERSION; }

        @JavascriptInterface
        public void checkUpdate() { maybeCheckUpdate(true); }

        // v1.0.13 APK 更新玻璃化：网页 sheet 里的按钮调这些方法，壳只负责
        // 查版本/下载/拉起安装，所有界面由网页玻璃 sheet 渲染。
        @JavascriptInterface
        public void downloadApkUpdate() { startApkDownload(); }
        @JavascriptInterface
        public void cancelApkDownload() { apkCancelRequested = true; }
        @JavascriptInterface
        public void installApkUpdate() {
            File apk = downloadedApk;
            if (apk == null || !apk.exists() || apk.length() == 0) {
                try { JSONObject o = apkState("error"); o.put("message", "安装包还没下载好，请先点下载安装"); pushApkState(o); } catch (Throwable ignored) { }
                return;
            }
            installApk(apk);
        }
        @JavascriptInterface
        public void openInstallPermission() {
            try {
                Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        Uri.parse("package:" + getPackageName()));
                startActivity(settings);
            } catch (Throwable ignored) { }
        }
        // 切回前台时网页问壳要最新更新状态（下载在后台继续，回来进度不断）。
        @JavascriptInterface
        public void requestApkUpdateState() {
            try {
                if (lastApkStateJson != null) pushToWeb("window.__onApkUpdate && window.__onApkUpdate(" + lastApkStateJson + ")");
            } catch (Throwable ignored) { }
        }

        // v1.0.11 原生震动桥（泰英真机：设置开+标准、手机震动正常，
        // App 内却没震感）：Android WebView 的 navigator.vibrate 即使
        // 声明了 VIBRATE 权限也常静默无-op，网页在壳内改走这里。
        // 单次脉冲、时长由网页分级决定（6–65ms），绝不连震。
        @JavascriptInterface
        public void vibrate(int ms) { nativeVibrate(ms); }

        // v1.0.12 原生日夜接口（泰英真机：系统明明是日间，点跟随系统却成
        // 夜间）：Android WebView 的 prefers-color-scheme 不跟系统走——
        // 它由应用夜模式/forceDark 决定，且后台改系统日夜时变化事件
        // 可能不发。网页跟随档优先问这里，直接读 Resources uiMode，
        // 永远是当下系统值；旧壳没有这个方法时网页自动回退 matchMedia。
        @JavascriptInterface
        public boolean isSystemDark() { return isNightMode(); }

        @JavascriptInterface
        public void saveBase64(String name, String mime, String base64) {
            new Thread(() -> {
                try {
                    byte[] data = Base64.decode(base64, Base64.DEFAULT);
                    String safe = name.replaceAll("[\\\\/:*?\"<>|]", "_");
                    if (Build.VERSION.SDK_INT >= 29) {
                        ContentValues v = new ContentValues();
                        v.put(MediaStore.Downloads.DISPLAY_NAME, safe);
                        v.put(MediaStore.Downloads.MIME_TYPE, mime);
                        v.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                        Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                        if (uri == null) throw new Exception("MediaStore insert failed");
                        try (OutputStream out = getContentResolver().openOutputStream(uri)) {
                            out.write(data);
                        }
                    } else {
                        if (checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                != PackageManager.PERMISSION_GRANTED) {
                            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
                            toast("请先允许存储权限，再重新导出");
                            return;
                        }
                        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
                        try (OutputStream out = new FileOutputStream(new File(dir, safe))) {
                            out.write(data);
                        }
                    }
                    toast("已保存到下载文件夹：" + safe);
                } catch (Exception e) {
                    toast("保存失败：" + e.getMessage());
                }
            }).start();
        }
    }

    // ---------- shell self-update via GitHub Releases ----------
    // Primary: github.com/releases/latest redirect -> tag in final URL.
    // This does NOT use the GitHub API, so no unauthenticated rate limit
    // (60 req/hour/IP) — the old API-only check failed with 403 on 泰英's phone.
    // Fallback: GitHub API with proper UA/Accept headers.
    private static class UpdateInfo {
        final String version;
        final String apkUrl;
        UpdateInfo(String version, String apkUrl) {
            this.version = version;
            this.apkUrl = apkUrl;
        }
    }

    private static class UpdateCheckException extends Exception {
        final boolean rateLimited;
        UpdateCheckException(String message, boolean rateLimited) {
            super(message);
            this.rateLimited = rateLimited;
        }
    }

    private void maybeCheckUpdate(boolean manual) {
        SharedPreferences prefs = getSharedPreferences("shell", MODE_PRIVATE);
        long last = prefs.getLong("lastUpdateCheck", 0);
        if (!manual && System.currentTimeMillis() - last < UPDATE_THROTTLE_MS) return;
        prefs.edit().putLong("lastUpdateCheck", System.currentTimeMillis()).apply();
        new Thread(() -> {
            try {
                UpdateInfo info = checkForUpdate();
                if (info != null && compareVersions(info.version, APP_VERSION) > 0) {
                    // v1.0.13：不再弹原生 AlertDialog——把新版推给网页玻璃 sheet，
                    // 泰英在 sheet 里点「下载安装」才开始下载。
                    pendingUpdateUrl = info.apkUrl;
                    pendingUpdateVersion = info.version;
                    downloadedApk = null;
                    JSONObject o = apkState("available");
                    o.put("version", info.version);
                    pushApkState(o);
                } else if (manual) {
                    pushApkState(apkState("uptodate"));
                }
            } catch (UpdateCheckException e) {
                if (manual) { try { JSONObject o = apkState("error"); o.put("message", e.getMessage()); pushApkState(o); } catch (Throwable ignored) { } }
            } catch (Exception e) {
                if (manual) { try { JSONObject o = apkState("error"); o.put("message", "检测更新失败：网络异常，请检查网络后重试"); pushApkState(o); } catch (Throwable ignored) { } }
            }
        }).start();
    }

    private UpdateInfo checkForUpdate() throws UpdateCheckException {
        UpdateCheckException primaryError = null;
        try {
            return checkViaLatestRedirect();
        } catch (UpdateCheckException e) {
            primaryError = e;
        }
        try {
            return checkViaApi();
        } catch (UpdateCheckException apiError) {
            // A rate-limit answer is the most informative one to show.
            if (apiError.rateLimited) throw apiError;
            throw primaryError != null ? primaryError : apiError;
        }
    }

    private UpdateInfo infoFromTag(String tag) {
        if (tag == null || !tag.startsWith("app-v")) return null;
        String remote = tag.substring(5);
        if (!remote.matches("[0-9]+(\\.[0-9]+)*")) return null;
        String apkUrl = RELEASE_DOWNLOAD_BASE + tag + "/xiaoshuo-app-v" + remote + ".apk";
        return new UpdateInfo(remote, apkUrl);
    }

    private String parseTagFromUrl(String url) {
        if (url == null) return null;
        String marker = "/releases/tag/";
        int i = url.indexOf(marker);
        if (i < 0) return null;
        String rest = url.substring(i + marker.length());
        int end = rest.length();
        for (char c : new char[]{'/', '?', '#'}) {
            int j = rest.indexOf(c);
            if (j >= 0 && j < end) end = j;
        }
        try {
            return java.net.URLDecoder.decode(rest.substring(0, end), "UTF-8");
        } catch (Exception e) {
            return rest.substring(0, end);
        }
    }

    private UpdateInfo checkViaLatestRedirect() throws UpdateCheckException {
        String url = RELEASE_LATEST_PAGE;
        for (int hop = 0; hop < 6; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setInstanceFollowRedirects(false);
                conn.setRequestProperty("User-Agent", "XiaoshuoApp/" + APP_VERSION);
                conn.setRequestProperty("Accept", "text/html");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String location = conn.getHeaderField("Location");
                    if (location == null) break;
                    String tag = parseTagFromUrl(location);
                    if (tag != null) return infoFromTag(tag);
                    url = new URL(new URL(url), location).toString();
                    continue;
                }
                if (code == 200) {
                    String tag = parseTagFromUrl(conn.getURL().toString());
                    if (tag != null) return infoFromTag(tag);
                    break;
                }
                if (code == 403 || code == 429) {
                    throw new UpdateCheckException(
                            "检测更新失败：GitHub 暂时限制了访问（" + code + "），请过一会儿再试", true);
                }
                throw new UpdateCheckException(
                        "检测更新失败：GitHub 返回 " + code + "，请稍后再试", false);
            } catch (UpdateCheckException e) {
                throw e;
            } catch (Exception e) {
                throw new UpdateCheckException(
                        "检测更新失败：连不上 GitHub，请检查网络后重试", false);
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        throw new UpdateCheckException("检测更新失败：没找到最新版本信息，请稍后再试", false);
    }

    private UpdateInfo checkViaApi() throws UpdateCheckException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(RELEASE_API).openConnection();
            conn.setRequestProperty("Accept", "application/vnd.github+json");
            conn.setRequestProperty("X-GitHub-Api-Version", "2022-11-28");
            conn.setRequestProperty("User-Agent", "XiaoshuoApp/" + APP_VERSION);
            conn.setConnectTimeout(10000);
            conn.setReadTimeout(10000);
            int code = conn.getResponseCode();
            if (code == 403 || code == 429) {
                throw new UpdateCheckException(
                        "检测更新失败：GitHub 接口次数受限（" + code
                                + "），请过一会儿再试，或到 GitHub Releases 手动下载", true);
            }
            if (code == 404) return null;
            if (code != 200) {
                throw new UpdateCheckException(
                        "检测更新失败：GitHub 返回 " + code + "，请稍后再试", false);
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) sb.append(line);
            }
            JSONObject rel = new JSONObject(sb.toString());
            String tag = rel.optString("tag_name", "");
            UpdateInfo info = infoFromTag(tag);
            if (info == null) return null;
            // Prefer the real asset URL from the API; fall back to the
            // constructed releases/download/<tag>/xiaoshuo-app-v<version>.apk.
            JSONArray assets = rel.optJSONArray("assets");
            if (assets != null) {
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject a = assets.getJSONObject(i);
                    if (a.optString("name", "").endsWith(".apk")) {
                        String assetUrl = a.optString("browser_download_url", "");
                        if (!assetUrl.isEmpty()) return new UpdateInfo(info.version, assetUrl);
                        break;
                    }
                }
            }
            return info;
        } catch (UpdateCheckException e) {
            throw e;
        } catch (java.io.IOException e) {
            throw new UpdateCheckException(
                    "检测更新失败：连不上 GitHub，请检查网络后重试", false);
        } catch (Exception e) {
            throw new UpdateCheckException("检测更新失败：版本信息解析出错，请稍后再试", false);
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private int compareVersions(String a, String b) {
        String[] pa = a.split("\\."), pb = b.split("\\.");
        for (int i = 0; i < Math.max(pa.length, pb.length); i++) {
            int va = i < pa.length ? parseInt(pa[i]) : 0;
            int vb = i < pb.length ? parseInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }
        return 0;
    }

    private int parseInt(String s) {
        try { return Integer.parseInt(s.replaceAll("[^0-9].*$", "")); }
        catch (Exception e) { return 0; }
    }

    // v1.0.13：下载进度实时推给网页玻璃 sheet（约每 200ms 或 1% 推一次，
    // 含已下载/总量/速度/百分比）；可取消（删掉未下完的包）；重复点下载
    // 不会重复开线程；下载在独立线程跑，切后台继续；失败不丢书架。
    private void startApkDownload() {
        final String url = pendingUpdateUrl;
        if (url == null) {
            JSONObject o = apkState("error"); try { o.put("message", "请先点检测APK更新，再下载"); } catch (Throwable ignored) { }
            pushApkState(o); return;
        }
        if (apkDownloadRunning) { try { if (lastApkStateJson != null) pushToWeb("window.__onApkUpdate && window.__onApkUpdate(" + lastApkStateJson + ")"); } catch (Throwable ignored) { } return; }
        if (downloadedApk != null && downloadedApk.exists() && downloadedApk.length() > 0) {
            try { JSONObject o = apkState("downloaded"); o.put("total", downloadedApk.length()); pushApkState(o); } catch (Throwable ignored) { }
            return;
        }
        apkDownloadRunning = true;
        apkCancelRequested = false;
        new Thread(() -> {
            File apk = null;
            try {
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists()) dir.mkdirs();
                apk = new File(dir, "xiaoshuo-update.apk");
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestProperty("User-Agent", "XiaoshuoApp/" + APP_VERSION);
                conn.setInstanceFollowRedirects(true);
                conn.setConnectTimeout(15000);
                conn.setReadTimeout(60000);
                int code = conn.getResponseCode();
                if (code == 404) { failDownload(apk, "下载失败：新版安装包还没上传完整，请稍后再试"); return; }
                if (code == 403 || code == 429) { failDownload(apk, "下载失败：GitHub 暂时限制了访问（" + code + "），请过一会儿再试"); return; }
                if (code != 200) { failDownload(apk, "下载失败：GitHub 返回 " + code + "，请稍后再试"); return; }
                long total = conn.getContentLengthLong();
                long done = 0;
                long startMs = System.currentTimeMillis();
                long lastPushMs = 0;
                long lastDone = 0;
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) {
                        if (apkCancelRequested) {
                            try { apk.delete(); } catch (Throwable ignored) { }
                            apkDownloadRunning = false;
                            downloadedApk = null;
                            pushApkState(apkState("cancelled"));
                            return;
                        }
                        out.write(buf, 0, n);
                        done += n;
                        long now = System.currentTimeMillis();
                        if (now - lastPushMs >= 200 || (total > 0 && done * 100 / total != lastDone * 100 / total)) {
                            lastPushMs = now; lastDone = done;
                            try {
                                JSONObject o = apkState("downloading");
                                o.put("downloaded", done);
                                o.put("total", total);
                                long secs = Math.max(1, (now - startMs) / 1000);
                                o.put("speed", done / secs);
                                pushApkState(o);
                            } catch (Throwable ignored) { }
                        }
                    }
                }
                if (apk.length() == 0) { failDownload(apk, "下载失败：安装包是空的，请重新检测更新"); return; }
                apkDownloadRunning = false;
                downloadedApk = apk;
                try { JSONObject o = apkState("downloaded"); o.put("total", apk.length()); pushApkState(o); } catch (Throwable ignored) { }
            } catch (java.io.IOException e) {
                failDownload(apk, "下载失败：网络异常，请检查网络后重试");
            } catch (Exception e) {
                failDownload(apk, "下载失败：" + e.getMessage());
            }
        }).start();
    }

    private void failDownload(File apk, String msg) {
        apkDownloadRunning = false;
        downloadedApk = null;
        try { if (apk != null) apk.delete(); } catch (Throwable ignored) { }
        try { JSONObject o = apkState("error"); o.put("message", msg); pushApkState(o); } catch (Throwable ignored) { }
    }

    private void installApk(File apk) {
        // v1.0.13：没开安装权限时不再直接跳系统设置——先推给网页玻璃 sheet，
        // 泰英在 sheet 里点「去开启权限」再去系统授权页（系统页本身改不了样式）。
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            pushApkState(apkState("needsPermission"));
            return;
        }
        Uri uri = Uri.parse("content://com.qingling.xiaoshuo.apkprovider/" + apk.getName());
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }
}
