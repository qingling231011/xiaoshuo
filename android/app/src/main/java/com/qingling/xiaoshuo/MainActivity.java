package com.qingling.xiaoshuo;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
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
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.view.Gravity;
import android.graphics.drawable.GradientDrawable;
import android.widget.TextView;
import android.os.Handler;
import android.os.Looper;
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
    private static final String RELEASE_API =
            "https://api.github.com/repos/qingling231011/xiaoshuo/releases/latest";
    private static final int REQ_FILE = 1001;
    private static final long UPDATE_THROTTLE_MS = 24L * 60 * 60 * 1000;

    private WebView webView;
    private ValueCallback<Uri[]> fileCallback;
    private boolean fallbackShown = false;
    private View splashView;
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
            new AlertDialog.Builder(this)
                    .setTitle("上次打开崩溃了")
                    .setMessage("崩溃日志已存到下载文件夹 xiaoshuo-crash.log，发给青灵就能定位。\n\n" + summary)
                    .setPositiveButton("知道了", null)
                    .show();
        } catch (Throwable ignored) { }
    }


    // v1.0.4 启动屏：与网页氛围同色的浅蓝灰渐变 + 居中图标，页面就绪后淡出。
    // 旧版 windowBackground/WebView 背景是纯蓝 #0a84ff，加载期间整屏蓝闪（泰英反馈）。
    private GradientDrawable ambientGradient() {
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{Color.parseColor("#eaf2fb"), Color.parseColor("#f2f7fc"),
                        Color.parseColor("#f7f4ec"), Color.parseColor("#f6f1e7")});
        return g;
    }
    private View buildSplash() {
        FrameLayout root = new FrameLayout(this);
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
        title.setText("小说阅读器");
        title.setTextSize(20);
        title.setTextColor(Color.parseColor("#2b2118"));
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
            v.animate().alpha(0f).setDuration(280).withEndAction(() -> {
                try { ((android.view.ViewGroup) v.getParent()).removeView(v); } catch (Throwable ignored) { }
            }).start();
        } catch (Throwable e) {
            try { v.setVisibility(View.GONE); } catch (Throwable ignored) { }
        }
        // 兜底：动画被系统打断也绝不挡住书架
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { v.setVisibility(View.GONE); } catch (Throwable ignored) { }
        }, 600);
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
        try { webView.setBackgroundColor(Color.parseColor("#eaf2fb")); } catch (Throwable ignored) { }
        try {
            webView.setFitsSystemWindows(false);
            webView.setLayoutParams(new android.view.ViewGroup.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT));
        } catch (Throwable ignored) { }
        FrameLayout frame = new FrameLayout(this);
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
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setUserAgentString(s.getUserAgentString() + " XiaoshuoApp/1.0.4");
        }
        try { WebView.setWebContentsDebuggingEnabled(false); } catch (Throwable ignored) { }
        crumb("settings ok");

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
            public void onPageFinished(WebView view, String url) {
                injectDownloadHook();
                applyImmersive();
                dismissSplash();
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request.isForMainFrame() && !fallbackShown) {
                    fallbackShown = true;
                    String html = "<!doctype html><html lang=zh><meta charset=utf-8>"
                            + "<meta name=viewport content='width=device-width,initial-scale=1'>"
                            + "<body style='font-family:sans-serif;background:#f4f8fc;color:#123;"
                            + "display:flex;flex-direction:column;align-items:center;justify-content:center;"
                            + "height:100vh;margin:0;text-align:center'>"
                            + "<h2>小说阅读器</h2><p>网络没连上，书架暂时打不开。<br>连上网后点重试。</p>"
                            + "<button style='font-size:18px;padding:12px 36px;border:0;border-radius:999px;"
                            + "background:#0a84ff;color:#fff' onclick=\"location.href='" + HOME_URL + "'\">重试</button>"
                            + "</body></html>";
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
        showPreviousCrashIfAny();
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try { maybeCheckUpdate(false); } catch (Throwable ignored) { }
        }, 6000);
    }

    private void applyImmersive() {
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
        applyImmersive();
        try { getWindow().getDecorView().post(this::applyImmersive); } catch (Throwable ignored) { }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) applyImmersive();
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

    private void toast(String msg) {
        runOnUiThread(() -> Toast.makeText(this, msg, Toast.LENGTH_LONG).show());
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

    public class Bridge {
        @JavascriptInterface
        public void toast(String msg) { MainActivity.this.toast(msg); }

        @JavascriptInterface
        public String appVersion() { return "1.0.4"; }

        @JavascriptInterface
        public void checkUpdate() { maybeCheckUpdate(true); }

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
    private void maybeCheckUpdate(boolean manual) {
        SharedPreferences prefs = getSharedPreferences("shell", MODE_PRIVATE);
        long last = prefs.getLong("lastUpdateCheck", 0);
        if (!manual && System.currentTimeMillis() - last < UPDATE_THROTTLE_MS) return;
        prefs.edit().putLong("lastUpdateCheck", System.currentTimeMillis()).apply();
        new Thread(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(RELEASE_API).openConnection();
                conn.setRequestProperty("Accept", "application/vnd.github+json");
                conn.setRequestProperty("User-Agent", "XiaoshuoApp/1.0.4");
                conn.setConnectTimeout(10000);
                conn.setReadTimeout(10000);
                if (conn.getResponseCode() != 200) {
                    if (manual) toast("检测更新失败（" + conn.getResponseCode() + "）");
                    return;
                }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(
                        new InputStreamReader(conn.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) sb.append(line);
                }
                JSONObject rel = new JSONObject(sb.toString());
                String tag = rel.optString("tag_name", "");
                String remote = tag.startsWith("app-v") ? tag.substring(5) : null;
                if (remote == null) {
                    if (manual) toast("已是最新版本");
                    return;
                }
                String apkUrl = null;
                JSONArray assets = rel.optJSONArray("assets");
                if (assets != null) {
                    for (int i = 0; i < assets.length(); i++) {
                        JSONObject a = assets.getJSONObject(i);
                        if (a.optString("name", "").endsWith(".apk")) {
                            apkUrl = a.optString("browser_download_url", null);
                            break;
                        }
                    }
                }
                if (apkUrl != null && compareVersions(remote, "1.0.4") > 0) {
                    final String url = apkUrl;
                    runOnUiThread(() -> new AlertDialog.Builder(this)
                            .setTitle("发现新版应用 v" + remote)
                            .setMessage("下载后会拉起安装，书架数据不会丢。")
                            .setPositiveButton("下载安装", (d, w) -> downloadAndInstall(url))
                            .setNegativeButton("以后再说", null)
                            .show());
                } else if (manual) {
                    toast("已是最新版本");
                }
            } catch (Exception e) {
                if (manual) toast("检测更新失败：" + e.getMessage());
            }
        }).start();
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

    private void downloadAndInstall(String url) {
        toast("正在下载新版…");
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "updates");
                if (!dir.exists()) dir.mkdirs();
                File apk = new File(dir, "xiaoshuo-update.apk");
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setRequestProperty("User-Agent", "XiaoshuoApp/1.0.4");
                conn.setInstanceFollowRedirects(true);
                try (InputStream in = conn.getInputStream();
                     OutputStream out = new FileOutputStream(apk)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                }
                runOnUiThread(() -> installApk(apk));
            } catch (Exception e) {
                toast("下载失败：" + e.getMessage());
            }
        }).start();
    }

    private void installApk(File apk) {
        if (Build.VERSION.SDK_INT >= 26 && !getPackageManager().canRequestPackageInstalls()) {
            toast("请先允许本应用安装未知应用，然后重新检测更新");
            Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + getPackageName()));
            startActivity(settings);
            return;
        }
        Uri uri = Uri.parse("content://com.qingling.xiaoshuo.apkprovider/" + apk.getName());
        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setDataAndType(uri, "application/vnd.android.package-archive");
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
        startActivity(intent);
    }
}
