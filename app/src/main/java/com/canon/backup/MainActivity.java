package com.canon.backup;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ContentResolver;
import android.content.Intent;
import android.graphics.Color;
import android.view.View;
import android.view.WindowInsets;
import android.content.ContentValues;
import android.database.Cursor;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.net.Uri;
import android.net.http.SslError;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.ActivityManager;
import android.content.Context;
import android.provider.Settings;
import java.util.ArrayList;
import java.util.List;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.SslErrorHandler;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.BufferedReader;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

import org.json.JSONObject;

/**
 * 佳能备份 - 手机直连相机版
 * 相机 CCAPI 无 CORS 设置，浏览器网页无法跨域直连；
 * 本 App 用原生网络层（HttpURLConnection）请求相机，完全不受浏览器 CORS 限制，
 * 因此手机连上相机 Wi-Fi（相机热点或同一路由器）后即可直接浏览并备份照片/视频。
 */
public class MainActivity extends Activity {

    private static final int REQ_STORAGE = 100;

    /** HTTPS：相机使用自签名证书（CN 可在相机菜单自定义、通常与 IP 不一致），
     *  局域网直连场景下统一信任相机证书并跳过主机名校验。 */
    private static volatile SSLContext tlsCtx;

    private static SSLContext tlsContext() throws Exception {
        if (tlsCtx == null) {
            synchronized (MainActivity.class) {
                if (tlsCtx == null) {
                    SSLContext sc = SSLContext.getInstance("TLS");
                    sc.init(null, new TrustManager[]{new X509TrustManager() {
                        @Override public void checkClientTrusted(X509Certificate[] chain, String authType) { }
                        @Override public void checkServerTrusted(X509Certificate[] chain, String authType) { }
                        @Override public X509Certificate[] getAcceptedIssuers() { return new X509Certificate[0]; }
                    }}, new SecureRandom());
                    tlsCtx = sc;
                }
            }
        }
        return tlsCtx;
    }

    /** 统一连接构造：http 原样，https 注入信任所有相机证书的 SSLSocketFactory 与宽松 HostnameVerifier。 */
    private static HttpURLConnection openConn(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        if (c instanceof HttpsURLConnection) {
            HttpsURLConnection h = (HttpsURLConnection) c;
            h.setSSLSocketFactory(tlsContext().getSocketFactory());
            h.setHostnameVerifier((hostname, session) -> true);
        }
        return c;
    }

    private WebView webView;
    /** 缩略图队列：2 线程（相机 HTTP 单流，一次只处理一个请求；2 个只为覆盖网络 RTT，多开只会排队/503）。 */
    private final ExecutorService thumbExec = Executors.newFixedThreadPool(2);
    /** 缩略图全局冷却截止时间：任一请求收到相机 429/502/503/504，全部缩略图线程先等一会儿再发，避免越忙越发。 */
    private static volatile long thumbPauseUntil = 0;
    /** 通用异步请求池：GET / 事件轮询 / 下载全部走后台线程 + 回调，避免阻塞 WebView UI 线程（卡死）。 */
    private final ExecutorService apiExec = Executors.newCachedThreadPool();
    /** 后台保持：退到后台/锁屏后仍持续备份（WakeLock 保 CPU + 前台服务保进程）。 */
    private PowerManager.WakeLock wakeLock;
    /** 后台心跳：WebView 退后台后 JS 定时器会被系统节流，用 Java Handler 每 2.5s 强制唤醒 JS 扫描/备份。 */
    private final Handler bgHandler = new Handler(Looper.getMainLooper());
    private boolean bgTickOn = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 状态栏适配：浅色背景 + 深色图标，内容不延伸（header 正常排在状态栏下方，不与状态栏重叠）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            getWindow().setStatusBarColor(Color.rgb(247, 248, 250));   // 与页面皎白背景 --bg 一致
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            getWindow().getDecorView().setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR);
        }

        webView = new WebView(this);
        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        // file:// 页面加载 http 相机缩略图/大图需要放行混合内容
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        webView.setWebChromeClient(new WebChromeClient());
        // WebView 直连预览（<img src=https://相机...>）：相机是自签名证书，放行 SSL 错误仅用于该本地页面加载相机资源
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onReceivedSslError(WebView view, SslErrorHandler handler, SslError error) {
                handler.proceed();
            }
        });
        // 渲染进程提权：退后台/锁屏后渲染进程不易被系统回收，JS 与 Java 心跳持续生效
        if (Build.VERSION.SDK_INT >= 26) {
            try { webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false); } catch (Exception e) { /* 忽略 */ }
        }
        webView.addJavascriptInterface(new CameraBridge(), "CameraBridge");
        webView.loadUrl("file:///android_asset/www/index.html");
        setContentView(webView);

        // 后台备份保持：锁屏/退后台后 WebView JS 定时器与下载桥仍可运行
        keepAlive();
        startBgTick();
    }

    /** 后台心跳：evaluateJavascript 唤醒不受 WebView 后台节流影响，等效后台持续快速检测 + 自动备份。 */
    private void startBgTick() {
        if (bgTickOn) return;
        bgTickOn = true;
        bgHandler.post(new Runnable() {
            @Override
            public void run() {
                if (!bgTickOn) return;
                try {
                    if (webView != null) {
                        webView.evaluateJavascript("window.__bgTick && window.__bgTick();", null);
                    }
                } catch (Exception e) { /* 忽略 */ }
                bgHandler.postDelayed(this, 2000);
            }
        });
    }

    private void stopBgTick() {
        bgTickOn = false;
        bgHandler.removeCallbacksAndMessages(null);
    }

    /** 后台保持：PARTIAL_WAKE_LOCK（锁屏后 CPU 不睡）+ 前台服务（进程不被回收）。
     *  注意：不调用 webView.onPause()，页面 JS 定时器在后台继续驱动备份。 */
    private void keepAlive() {
        try {
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "canon-backup:keep");
                wakeLock.setReferenceCounted(false);
                wakeLock.acquire();
            }
        } catch (Exception e) { /* 忽略：个别机型拒绝 WakeLock */ }
        try {
            Intent si = new Intent(this, BackupService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(si);
            } else {
                startService(si);
            }
        } catch (Exception e) { /* 忽略 */ }
        // Android 13+：通知 + 照片 + 视频 合并一次请求（系统一次只弹一个对话框，分开请求会被后一个顶掉）
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                List<String> perms = new ArrayList<>();
                perms.add("android.permission.POST_NOTIFICATIONS");
                if (checkSelfPermission("android.permission.READ_MEDIA_IMAGES") != PackageManager.PERMISSION_GRANTED) {
                    perms.add("android.permission.READ_MEDIA_IMAGES");
                }
                if (checkSelfPermission("android.permission.READ_MEDIA_VIDEO") != PackageManager.PERMISSION_GRANTED) {
                    perms.add("android.permission.READ_MEDIA_VIDEO");
                }
                if (!perms.isEmpty()) requestPermissions(perms.toArray(new String[0]), 101);
            } catch (Exception e) { /* 忽略 */ }
        }
    }

    /** 前台服务是否存活（Android 14 划掉保活通知会停服务，需在回前台时检查并恢复）。 */
    private boolean isBackupServiceRunning() {
        try {
            ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            if (am != null) {
                for (ActivityManager.RunningServiceInfo s : am.getRunningServices(Integer.MAX_VALUE)) {
                    if (BackupService.class.getName().equals(s.service.getClassName())) return true;
                }
            }
        } catch (Exception e) { /* 忽略 */ }
        return false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        // 通知被划掉/服务被系统停后，App 每次回到前台自动恢复保活（回前台启动前台服务不受后台限制）
        if (!isBackupServiceRunning()) {
            try {
                Intent si = new Intent(this, BackupService.class);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(si);
                else startService(si);
            } catch (Exception e) { /* 忽略 */ }
        }
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopBgTick();
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception e) { /* 忽略 */ }
        }
        try { stopService(new Intent(this, BackupService.class)); } catch (Exception e) { /* 忽略 */ }
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        // 存储权限结果回调给 JS（当前写入 MediaStore 不依赖该权限，仅为完整性）
        if (requestCode == REQ_STORAGE && webView != null) {
            boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
            webView.evaluateJavascript("window.__permResult && window.__permResult(" + granted + ")", null);
        }
    }

    /** 原生网络桥：JS 通过 window.CameraBridge 调用，绕过浏览器 CORS。 */
    private class CameraBridge {

        /** 取错误响应 JSON 里的 message（如 "Device busy" / "Already started"），取不到返回空串。 */
        private String errMessage(String body) {
            try {
                JSONObject o = new JSONObject(body);
                return o.optString("message", "").trim();
            } catch (Exception e) { return ""; }
        }

        private String doGet(String url, int readTimeoutMs) {
            String lastErr = null;
            // 相机忙（429/502/503/504）最多重试 1 次（短退避 700ms）：多个调用方层层重试只会把相机压得更忙
            for (int attempt = 0; attempt < 2; attempt++) {
                HttpURLConnection c = null;
                try {
                    c = openConn(url);
                    c.setConnectTimeout(2500);
                    c.setReadTimeout(readTimeoutMs);
                    c.setRequestProperty("Accept", "application/json");
                    c.setRequestProperty("Accept-Encoding", "");   // 官方 sendRequest：禁 gzip
                    c.setRequestProperty("User-Agent", "canon-backup/1.0");
                    int code = c.getResponseCode();
                    InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
                    ByteArrayOutputStream bos = new ByteArrayOutputStream();
                    if (in != null) {
                        byte[] buf = new byte[8192];
                        int n;
                        while ((n = in.read(buf)) != -1) bos.write(buf, 0, n);
                        in.close();
                    }
                    String body = bos.toString("UTF-8");
                    // 完整读完：不 disconnect，让连接回到 keep-alive 池复用（少一次 TCP/TLS 握手）
                    if (code == 200) c = null;
                    if ((code == 502 || code == 503 || code == 504 || code == 429) && attempt < 1) {
                        lastErr = "HTTP " + code;
                        sleepQuiet(700);
                        continue;
                    }
                    if (code >= 400) {
                        String m = errMessage(body);
                        return "{\"status\":" + code + ",\"body\":" + quote(body)
                                + ",\"error\":" + quote("HTTP " + code + (m.isEmpty() ? "" : " " + m)) + "}";
                    }
                    return "{\"status\":" + code + ",\"body\":" + quote(body) + "}";
                } catch (Exception e) {
                    // 网络瞬时异常也重试一次；把最终异常类型与原因透传给 JS
                    if (attempt < 1) {
                        lastErr = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "无详情" : e.getMessage());
                        sleepQuiet(700);
                        continue;
                    }
                    String msg = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "无详情" : e.getMessage());
                    return "{\"status\":0,\"body\":\"\",\"error\":" + quote(msg) + "}";
                } finally {
                    if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
                }
            }
            return "{\"status\":0,\"body\":\"\",\"error\":" + quote(lastErr == null ? "未知错误" : lastErr) + "}";
        }


        /** 内存缓冲上限：≤该大小的文件（常见 JPG/HEIF）整份放内存下载，完整才写相册；更大的（RAW/视频）流式写私有临时文件，成功或失败都会删掉。 */
        private static final long MEM_LIMIT = 12L * 1024L * 1024L;

        /**
         * 全新下载（替代旧的断点续传 downloadProg）：每次都是一次「从头下到完整」的独立任务。
         *  - 小文件（≤ MEM_LIMIT）：整份放内存 ByteArrayOutputStream，下载中不落盘；
         *  - 大文件 / 大小未知：流式写应用私有临时文件（唯一名），结束即删；
         *  - 读完校验：字节数必须等于 Content-Length（以及 JS 传入的相机侧大小 expectSize），不等整份丢弃；
         *  - 校验通过才写相册：Android 10+ 先以 IS_PENDING=1 插入（对其他 App 不可见），写完再置 0；
         *    任何异常都会删除该占位记录，相册/磁盘永远不会留下「半个文件」。
         * 回调 JSON：{"phase":"prog","bytes":N,"total":T} / {"phase":"done","ok":true,"bytes":N,"verified":true,"time":ms,"skipped":bool}
         *          / {"phase":"busy","error":"HTTP 502"} / {"phase":"err","error":"..."}
         * expectSize：相机侧文件大小（JS 若知道就传，不知道传 0 或负数；仅用于二次校验 + 本地已完整时跳过）。
         */
        @JavascriptInterface
        public void downloadFresh(String url, String filename, long expectSize, String cb) {
            apiExec.execute(() -> {
                String r;
                try {
                    r = doDownloadFresh(url, filename, expectSize, cb);
                } catch (Throwable t) {
                    String msg = t.getClass().getSimpleName() + ": " + (t.getMessage() == null ? "无详情" : t.getMessage());
                    r = "{\"phase\":\"err\",\"error\":" + quote(msg) + "}";
                }
                final String js = "try{" + cb + "(" + quote(r) + ");}catch(e){}";
                runOnUiThread(() -> { try { webView.evaluateJavascript(js, null); } catch (Exception e) { } });
            });
        }

        private static void cleanupTmp(File tmp) {
            if (tmp != null) { try { if (tmp.exists()) tmp.delete(); } catch (Exception ignored) { } }
        }

        private String doDownloadFresh(String url, String filename, long expectSize, String cb) {
            // 本地已有「大小正好等于相机文件大小」的完整备份 → 直接跳过（0 字节/半截不算）
            if (expectSize > 0) {
                try {
                    if (localFileSize(filename) == expectSize) {
                        final long t2 = queryLocalTime(filename);
                        return "{\"phase\":\"done\",\"ok\":true,\"bytes\":" + expectSize + ",\"verified\":true,\"skipped\":true,\"time\":" + t2 + "}";
                    }
                } catch (Exception ignored) { }
            }
            HttpURLConnection c = null;
            File tmp = null;
            try {
                c = openConn(url);
                c.setConnectTimeout(8000);
                c.setReadTimeout(30000);
                c.setRequestProperty("Accept", "*/*");
                c.setRequestProperty("Accept-Encoding", "");   // 官方 sendRequest：禁 gzip
                c.setRequestProperty("User-Agent", "canon-backup/1.0");
                int code = c.getResponseCode();
                if (code == 502 || code == 503 || code == 504 || code == 429) {
                    return "{\"phase\":\"busy\",\"error\":\"HTTP " + code + "\"}";
                }
                if (code != 200) return "{\"phase\":\"err\",\"error\":\"HTTP " + code + "\"}";
                long total = -1;
                String cl = c.getHeaderField("Content-Length");
                if (cl != null && cl.trim().length() > 0) {
                    try { total = Long.parseLong(cl.trim()); } catch (NumberFormatException ignored) { total = -1; }
                }
                long expectedL = expectSize > 0 ? expectSize : total;
                // 本地已有大小完全一致的完整备份（被强制重启的旧下载其实已写完 / 队列残留）→ 直接跳过，
                // 避免同一文件再下一遍导致相册出现「名字 (1)」重复副本
                if (expectedL > 0) {
                    try {
                        if (localFileSize(filename) == expectedL) {
                            try { c.disconnect(); } catch (Exception ignored) { }
                            c = null;
                            final long t2 = queryLocalTime(filename);
                            return "{\"phase\":\"done\",\"ok\":true,\"bytes\":" + expectedL + ",\"verified\":true,\"skipped\":true,\"time\":" + t2 + "}";
                        }
                    } catch (Exception ignored) { }
                }
                final long expected = expectedL;
                final boolean useMem = expected > 0 && expected <= MEM_LIMIT;
                ByteArrayOutputStream bos = useMem ? new ByteArrayOutputStream((int) expected) : null;
                FileOutputStream fos = null;
                if (!useMem) {
                    File base = getExternalFilesDir(null);
                    if (base == null) base = getCacheDir();
                    File dir = new File(base, "canon-tmp");
                    if (!dir.exists()) dir.mkdirs();
                    // 唯一名临时文件：不会和任何历史残片混淆，用完即删
                    tmp = new File(dir, filename.replaceAll("[^A-Za-z0-9._-]", "_") + "." + System.nanoTime() + ".dl");
                    fos = new FileOutputStream(tmp);
                }
                long got = 0, lastCb = 0;
                boolean fullyRead = false;
                InputStream in = new BufferedInputStream(c.getInputStream());
                try {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        got += n;
                        if (got > 512L * 1024L * 1024L) throw new java.io.IOException("文件超过 512MB 上限");
                        if (useMem) {
                            if (got > MEM_LIMIT) throw new java.io.IOException("超出内存缓冲上限");
                            bos.write(buf, 0, n);
                        } else {
                            fos.write(buf, 0, n);
                        }
                        if (got - lastCb >= 262144) {
                            lastCb = got;
                            final String prog = "{\"phase\":\"prog\",\"bytes\":" + got + ",\"total\":" + (expected > 0 ? expected : total) + "}";
                            final String js2 = "try{" + cb + "(" + quote(prog) + ");}catch(e){}";
                            runOnUiThread(() -> { try { webView.evaluateJavascript(js2, null); } catch (Exception e) { } });
                        }
                    }
                    fullyRead = true;
                } finally {
                    try { in.close(); } catch (Exception ignored) { }
                    if (fos != null) { try { fos.close(); } catch (Exception ignored) { } }
                    if (fullyRead) {
                        c = null;   // 完整读完不 disconnect：连接回 keep-alive 池，下个文件复用，省一次 TLS 握手
                    } else {
                        try { c.disconnect(); } catch (Exception ignored) { }
                        c = null;
                    }
                }
                // 完整性校验：任何一项不符 → 整份丢弃（内存直接丢、临时文件删除），绝不写相册
                if (got <= 0) return "{\"phase\":\"err\",\"error\":\"下载为空\"}";
                if (total > 0 && got != total) return "{\"phase\":\"err\",\"error\":\"传输不完整 " + got + "/" + total + "\"}";
                if (expectSize > 0 && got != expectSize) return "{\"phase\":\"err\",\"error\":\"大小不符 " + got + "/" + expectSize + "\"}";
                // 响应既无 Content-Length 也无外部期望大小（极少数固件/代理）：用官方 ?kind=info 的 filesize 做二次校验
                if (!(total > 0) && !(expectSize > 0)) {
                    long rs = fetchInfoSize(url);
                    if (rs > 0 && got != rs) return "{\"phase\":\"err\",\"error\":\"大小不符 " + got + "/" + rs + "\"}";
                }
                // 完整 → 写相册（内存字节直接写；大文件读临时文件写；写完 finally 会删临时文件）
                return saveToGallery(filename, useMem ? bos.toByteArray() : null, tmp, got);
            } catch (Exception e) {
                String msg = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "无详情" : e.getMessage());
                return "{\"phase\":\"err\",\"error\":" + quote(msg) + "}";
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
                cleanupTmp(tmp);
            }
        }

        /** 取相机侧文件大小（官方 ?kind=info 返回的 filesize）；失败/不支持返回 -1。仅下载响应缺 Content-Length 时兜底校验完整性。 */
        private long fetchInfoSize(String url) {
            try {
                if (url == null || url.isEmpty()) return -1;
                String u = url;
                if (!u.contains("?")) u = u + "?kind=info";
                else if (!u.contains("kind=")) u = u + "&kind=info";
                else return -1;
                byte[] raw = fetchSmallBytes(u, 1500, 3000, 32 * 1024, null, 1);
                if (raw == null || raw.length == 0) return -1;
                JSONObject o = new JSONObject(new String(raw, "UTF-8"));
                String fs = o.optString("filesize", "").trim();
                if (fs.isEmpty()) return -1;
                return Long.parseLong(fs);
            } catch (Exception e) { return -1; }
        }

        /**
         * 把已完整下载的内容写入系统相册（CanonBackup 相簿），CR3 兼容回退。
         * 防止「半个文件」：Android 10+ 先以 IS_PENDING=1 插入占位（对其他 App 不可见），
         * 写完校验字节数再把 IS_PENDING 置 0；任何一步失败都 delete 占位记录，相册里不会出现未完成的文件。
         */
        private String saveToGallery(String filename, byte[] mem, File tmp, long bytes) {
            Uri u = null;
            OutputStream os = null;
            boolean pendingUsed = false;
            try {
                String lower = filename.toLowerCase(Locale.ROOT);
                boolean isCr = lower.endsWith(".cr3") || lower.endsWith(".cr2");
                boolean isVideo = lower.endsWith(".mp4") || lower.endsWith(".mov");
                String mime;
                Uri collection;
                String ddir;
                if (isCr) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        collection = MediaStore.Downloads.EXTERNAL_CONTENT_URI;
                        ddir = Environment.DIRECTORY_DOWNLOADS + "/CanonBackup";
                        mime = "image/x-canon-cr3";
                    } else {
                        collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                        ddir = Environment.DIRECTORY_PICTURES + "/CanonBackup";
                        mime = "image/jpeg";
                    }
                } else if (isVideo) {
                    mime = "video/mp4";
                    collection = MediaStore.Video.Media.EXTERNAL_CONTENT_URI;
                    ddir = Environment.DIRECTORY_MOVIES + "/CanonBackup";
                } else {
                    mime = "image/jpeg";
                    collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                    ddir = Environment.DIRECTORY_PICTURES + "/CanonBackup";
                }
                ContentValues cv = new ContentValues();
                cv.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
                cv.put(MediaStore.MediaColumns.MIME_TYPE, mime);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, ddir);
                    cv.put(MediaStore.MediaColumns.IS_PENDING, 1);   // 写完前对其他 App 不可见
                    pendingUsed = true;
                }
                try {
                    u = getContentResolver().insert(collection, cv);
                } catch (IllegalArgumentException mie) {
                    if (isCr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, filename);
                        cv.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg");
                        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/CanonBackup");
                        cv.put(MediaStore.MediaColumns.IS_PENDING, 1);
                        collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI;
                        u = getContentResolver().insert(collection, cv);
                    } else {
                        throw mie;
                    }
                }
                if (u == null) return "{\"phase\":\"err\",\"error\":\"写入相册失败\"}";
                os = getContentResolver().openOutputStream(u);
                if (os == null) throw new java.io.IOException("无法打开相册输出流");
                InputStream src = mem != null ? new ByteArrayInputStream(mem) : new FileInputStream(tmp);
                try {
                    byte[] buf = new byte[65536];
                    int n;
                    long w = 0;
                    while ((n = src.read(buf)) != -1) { os.write(buf, 0, n); w += n; }
                    os.flush();
                    if (w <= 0 || (bytes > 0 && w != bytes)) throw new java.io.IOException("写入相册大小不符 " + w + "/" + bytes);
                } finally {
                    try { src.close(); } catch (Exception ignored) { }
                }
                try { os.close(); } catch (Exception ignored) { }
                os = null;
                if (pendingUsed) {
                    ContentValues done = new ContentValues();
                    done.put(MediaStore.MediaColumns.IS_PENDING, 0);
                    int upd = getContentResolver().update(u, done, null, null);
                    if (upd <= 0) throw new java.io.IOException("完成相册记录失败");
                }
                long shot = 0;
                try {
                    Cursor cq = getContentResolver().query(u, new String[]{MediaStore.Images.ImageColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED}, null, null, null);
                    if (cq != null && cq.moveToFirst()) {
                        long tk = cq.getLong(0);
                        long md = cq.getLong(1);
                        if (tk > 0) shot = tk; else if (md > 0) shot = md * 1000L;
                    }
                    if (cq != null) cq.close();
                } catch (Exception ignored) { }
                return "{\"phase\":\"done\",\"ok\":true,\"bytes\":" + bytes + ",\"verified\":true,\"time\":" + shot + "}";
            } catch (Exception e) {
                if (os != null) { try { os.close(); } catch (Exception ignored) { } }
                if (u != null) { try { getContentResolver().delete(u, null, null); } catch (Exception ignored) { } }
                String msg = e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "无详情" : e.getMessage());
                return "{\"phase\":\"err\",\"error\":" + quote(msg) + "}";
            }
        }

        /** 查询本地 MediaStore 是否存在同名文件（图片/视频/下载三个集合）：重装 App 后用于跳过已备份。
         *  Files 全集查询会被权限过滤掉下载目录，因此分别查三个集合；Downloads 无需权限必命中 CR3。 */
        @JavascriptInterface
        public boolean hasAllFilesAccess() {
            return Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager();
        }

        @JavascriptInterface
        public void openAllFilesSettings() {
            runOnUiThread(() -> {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        Intent it = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                Uri.parse("package:" + getPackageName()));
                        startActivity(it);
                    }
                } catch (Exception e) {
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                    } catch (Exception e2) {
                    }
                }
            });
        }

        /** 查询本地 MediaStore 中同名文件的拍摄时间（DATE_TAKEN 为 EXIF 时间 ms；无则用 DATE_MODIFIED 秒×1000）。
         *  返回 0 表示未找到/未知。 */
        private long queryLocalTime(String filename) {
            if (filename == null || filename.isEmpty()) return 0;
            String[] proj = new String[]{MediaStore.Images.ImageColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED};
            String sel = MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
            String[] args = new String[]{filename + "%"};
            ContentResolver cr = getContentResolver();
            Uri[] uris = new Uri[]{
                    MediaStore.Files.getContentUri("external"),
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI
            };
            for (Uri u : uris) {
                Cursor cur = null;
                try {
                    cur = cr.query(u, proj, sel, args, null);
                    if (cur != null && cur.moveToFirst()) {
                        long tk = cur.getLong(0);
                        long md = cur.getLong(1);
                        if (tk > 0) return tk;
                        if (md > 0) return md * 1000L;
                    }
                } catch (Exception ignored) {
                } finally {
                    if (cur != null) cur.close();
                }
            }
            return 0;
        }

        /** 批量返回 CanonBackup 目录下所有已备份文件的拍摄时间映射 {name: ms}。
         *  JS 启动/扫描完成后调用一次，让"谁最新排最前"按真实拍摄时间跨类型混排。 */
        @JavascriptInterface
        public String getBackedTimes() {
            JSONObject map = new JSONObject();
            try {
                String[] proj = new String[]{MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.Images.ImageColumns.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED};
                Uri[] uris = new Uri[]{
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI
                };
                String sel = null, arg = null;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
                    arg = "%CanonBackup%";
                }
                for (Uri u : uris) {
                    Cursor cur = null;
                    try {
                        cur = getContentResolver().query(u, proj, sel, arg == null ? null : new String[]{arg}, null);
                        if (cur != null) {
                            int iName = cur.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                            int iTaken = cur.getColumnIndex(MediaStore.Images.ImageColumns.DATE_TAKEN);
                            int iMod = cur.getColumnIndex(MediaStore.MediaColumns.DATE_MODIFIED);
                            if (iName >= 0) {
                                while (cur.moveToNext()) {
                                    String nm = cur.getString(iName);
                                    if (nm == null || nm.length() == 0) continue;
                                    long t = 0;
                                    if (iTaken >= 0) { long tk = cur.getLong(iTaken); if (tk > 0) t = tk; }
                                    if (t <= 0 && iMod >= 0) { long md = cur.getLong(iMod); if (md > 0) t = md * 1000L; }
                                    if (t > 0) map.put(nm, t);
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (cur != null) cur.close();
                    }
                }
            } catch (Exception ignored) {
            }
            return map.toString();
        }

        /**
         * 查询本地同名文件大小：-1 不存在；0 存在但为 0 字节（上次写相册失败留下的占位）；>0 实际字节数。
         * 前缀匹配：兼容历史重复副本（IMG_xxx.CR3、IMG_xxx.CR3 (1)…）；按 DISPLAY_NAME LIKE 命中的多个记录取最大大小。
         */
        private long localFileSize(String filename) {
            if (filename == null || filename.isEmpty()) return -1;
            String low = filename.toLowerCase(Locale.ROOT);
            long best = -1;
            // 0) 全部文件访问权限：直接文件系统检测（最可靠，重装后旧文件照样命中）；多个同名副本取最大
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                try {
                    File dl = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "CanonBackup");
                    if (dl.isDirectory()) {
                        File[] fs = dl.listFiles();
                        if (fs != null) {
                            for (File f : fs) {
                                if (f.getName().toLowerCase(Locale.ROOT).startsWith(low) && f.length() > 0 && f.length() > best) best = f.length();
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
            String[] proj = new String[]{MediaStore.MediaColumns.SIZE};
            String sel = MediaStore.MediaColumns.DISPLAY_NAME + " LIKE ?";
            String[] args = new String[]{filename + "%"};
            ContentResolver cr = getContentResolver();
            Uri[] uris = new Uri[]{
                    MediaStore.Files.getContentUri("external"),
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI
            };
            for (Uri u : uris) {
                Cursor cur = null;
                try {
                    cur = cr.query(u, proj, sel, args, null);
                    if (cur != null) {
                        while (cur.moveToNext()) {
                            long sz = cur.getLong(0);
                            if (sz > best) best = sz;
                        }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (cur != null) cur.close();
                }
            }
            return best;
        }

        /** 一次返回 CanonBackup 目录里所有本地备份文件 {文件名: 字节数}；用于「已备份审查」：本地删除→已删除、大小不符→不完整。 */
        @JavascriptInterface
        public String getLocalFiles() {
            JSONObject map = new JSONObject();
            try {
                // 0) 有「所有文件访问权限」：直接列公共目录（最全、最快）
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                    String[] dirs = {Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_DOWNLOADS};
                    for (String d : dirs) {
                        try {
                            File f = new File(Environment.getExternalStoragePublicDirectory(d), "CanonBackup");
                            if (!f.isDirectory()) continue;
                            File[] fs = f.listFiles();
                            if (fs == null) continue;
                            for (File x : fs) {
                                if (x.isFile() && x.length() > 0) {
                                    long prev = map.optLong(x.getName(), 0);
                                    if (x.length() > prev) map.put(x.getName(), x.length());
                                }
                            }
                        } catch (Exception ignored) { }
                    }
                }
                // 1) MediaStore：本 App 写入相册的文件（未开全部文件权限也能看到）
                String[] proj = new String[]{MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE};
                String sel;
                String[] args;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    sel = MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
                    args = new String[]{"%CanonBackup%"};
                } else {
                    sel = MediaStore.MediaColumns.DATA + " LIKE ?";
                    args = new String[]{"%/CanonBackup/%"};
                }
                Uri[] uris = new Uri[]{
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                        MediaStore.Downloads.EXTERNAL_CONTENT_URI
                };
                for (Uri u : uris) {
                    Cursor cur = null;
                    try {
                        cur = getContentResolver().query(u, proj, sel, args, null);
                        if (cur != null) {
                            int iN = cur.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                            int iS = cur.getColumnIndex(MediaStore.MediaColumns.SIZE);
                            while (cur.moveToNext()) {
                                if (iN < 0) continue;
                                String nm = cur.getString(iN);
                                long sz = iS >= 0 ? cur.getLong(iS) : 0;
                                if (nm == null || nm.length() == 0 || sz <= 0) continue;
                                long prev = map.optLong(nm, 0);
                                if (sz > prev) map.put(nm, sz);
                            }
                        }
                    } catch (Exception ignored) {
                    } finally {
                        if (cur != null) cur.close();
                    }
                }
            } catch (Exception ignored) { }
            return map.toString();
        }

        /**
         * 删除 CanonBackup 目录里指定文件名（含「名字 (n)」历史副本）且大小正好等于 badSize 的本地记录，
         * 用于重新下载「不完整/半截」文件前清理坏文件，避免相册里出现「名字 (1)」重复副本。
         * 只动 CanonBackup 目录且只删大小匹配的条目，不会误删原片。
         */
        @JavascriptInterface
        public int removeLocalBackup(String filename, long badSize) {
            if (filename == null || filename.isEmpty() || badSize <= 0) return 0;
            int removed = 0;
            // 0) 全部文件访问权限：直接删公共目录里的坏文件
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()) {
                String[] dirs = {Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_DOWNLOADS};
                for (String d : dirs) {
                    try {
                        File dir = new File(Environment.getExternalStoragePublicDirectory(d), "CanonBackup");
                        File[] fs = dir.listFiles();
                        if (fs == null) continue;
                        for (File f : fs) {
                            String nm = f.getName();
                            if ((nm.equals(filename) || nm.startsWith(filename + " (")) && f.length() == badSize) {
                                if (f.delete()) removed++;
                            }
                        }
                    } catch (Exception ignored) { }
                }
            }
            // 1) MediaStore：按大小 + 目录定位后逐条判断名字并删除（用 _ID 拼 item Uri）
            String[] proj = new String[]{MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME};
            String sel;
            String[] args;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                sel = MediaStore.MediaColumns.SIZE + " = ? AND " + MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ?";
                args = new String[]{String.valueOf(badSize), "%CanonBackup%"};
            } else {
                sel = MediaStore.MediaColumns.SIZE + " = ? AND " + MediaStore.MediaColumns.DATA + " LIKE ?";
                args = new String[]{String.valueOf(badSize), "%/CanonBackup/%"};
            }
            Uri[] uris = new Uri[]{
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI
            };
            for (Uri collection : uris) {
                Cursor cur = null;
                try {
                    cur = getContentResolver().query(collection, proj, sel, args, null);
                    List<Long> ids = new ArrayList<>();
                    if (cur != null) {
                        int iId = cur.getColumnIndex(MediaStore.MediaColumns._ID);
                        int iN = cur.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME);
                        while (cur.moveToNext()) {
                            if (iId < 0 || iN < 0) continue;
                            String nm = cur.getString(iN);
                            if (nm == null) continue;
                            if (nm.equals(filename) || nm.startsWith(filename + " (")) ids.add(cur.getLong(iId));
                        }
                    }
                    if (cur != null) cur.close();
                    cur = null;
                    for (Long id : ids) {
                        try {
                            Uri item = Uri.withAppendedPath(collection, String.valueOf(id));
                            if (getContentResolver().delete(item, null, null) > 0) removed++;
                        } catch (Exception ignored) { }
                    }
                } catch (Exception ignored) {
                } finally {
                    if (cur != null) cur.close();
                }
            }
            return removed;
        }

        /** 检查并请求存储权限（Android 10+ 写入相册无需权限，此方法保证兼容并满足应用完整性）。 */
        @JavascriptInterface
        public boolean ensureStoragePermission() {
            if (Build.VERSION.SDK_INT >= 33) {
                if (checkSelfPermission("android.permission.READ_MEDIA_IMAGES") != PackageManager.PERMISSION_GRANTED) {
                    SharedPreferences sp = getSharedPreferences("canon", MODE_PRIVATE);
                    if (sp.getBoolean("asked_storage", false)) {
                        return false;   // 已请求过（含被拒）：不再反复弹窗，用户可去系统设置开启
                    }
                    sp.edit().putBoolean("asked_storage", true).apply();
                    requestPermissions(new String[]{
                            "android.permission.READ_MEDIA_IMAGES",
                            "android.permission.READ_MEDIA_VIDEO"}, REQ_STORAGE);
                    return false;
                }
                return true;
            }
            return true; // API 29-32 写入 MediaStore 无需存储权限
        }

        /** 检测桥是否存在（供 JS 判断是否原生环境）。 */
        @JavascriptInterface
        public boolean available() {
            return true;
        }

        // ================= 官方 CCAPI 事件实现（1:1 移植 Sample/Android 1.4.0f） =================
        // 对应官方类：EventThread（事件循环/停止）、HttpCommunication（sendRequest/getChunkResponse/readChunk）、
        //           OrgFormatDataSet（binary-unit 帧）、WebAPI.sendEventPolling/sendEventMonitoring。
        // 事件句柄：官方 EventThread 同一时刻仅一个在途事件请求；stopEvent 对应官方 EventThread.stopThread。
        private volatile Thread evtThread;
        private volatile Socket evtSocket;
        private volatile HttpURLConnection evtConn;
        private volatile boolean evtStopped;

        /** 官方 binary-unit 帧解析（OrgFormatDataSet.java 1:1，Big-Endian）：
         *  Start 0xFF00(-256) + DataType(1B) + DataSize(4B) + Data + End 0xFFFF(-1)；
         *  DataType：0x00=LV 图像 / 0x01=LV 信息 / 0x02=事件 JSON；半包抛 BufferUnderflow 丢弃（官方容错）。 */
        private static class OrgFormatDataSet {
            private final byte[] eventData;
            OrgFormatDataSet(byte[] bytes) {
                byte[] ev = null;
                if (bytes != null) {
                    java.nio.ByteBuffer bb =
                            java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.BIG_ENDIAN);
                    try {
                        while (bb.position() < bb.limit()) {
                            short startByte = bb.getShort();              // Start Byte (2B)
                            if (startByte == (short) 0xFF00) {
                                byte dataType = bb.get();                 // Data Type (1B)
                                int dataSize = bb.getInt();               // Data Size (4B)
                                byte[] data = new byte[dataSize];
                                bb.get(data, 0, dataSize);                // Data
                                short endByte = bb.getShort();            // End Byte (2B)
                                if (dataType == 0x02) ev = data;          // 仅取事件
                                if (endByte != (short) 0xFFFF) break;
                            } else {
                                break;
                            }
                        }
                    } catch (java.nio.BufferUnderflowException e) { /* 官方：半包丢弃 */ }
                }
                this.eventData = ev;
            }
            byte[] getEventData() { return eventData; }
        }

        /** 官方 HttpCommunication.readLine 1:1：逐字节读到 CRLF，超过 256 字符判错。 */
        private static String readLineRaw(InputStream in) throws java.io.IOException {
            StringBuilder sb = new StringBuilder();
            int cnt = 0;
            while (true) {
                int ch = in.read();
                if (ch < 0) throw new java.io.IOException("eof");
                if (ch == '\r') {
                    int ch2 = in.read();
                    if (ch2 == '\n') break;
                    sb.append((char) ch2);
                } else {
                    sb.append((char) ch);
                }
                if (++cnt > 256) throw new java.io.IOException("line too long");
            }
            return sb.toString();
        }

        /** 官方 HttpCommunication.readBytes 1:1：精确读满 length 字节（不足则到 EOF）。 */
        private static byte[] readBytesRaw(InputStream in, int length) throws java.io.IOException {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] tmp = new byte[1024];
            int got = 0;
            while (got < length) {
                int want = Math.min(tmp.length, length - got);
                int r = in.read(tmp, 0, want);
                if (r < 0) break;
                bos.write(tmp, 0, r);
                got += r;
            }
            return bos.toByteArray();
        }

        /** 事件结果回调 JS（cb 为 JS 全局函数名）。 */
        private void evtCb(final String cb, final String v) {
            final String js = "try{" + cb + "(" + quote(v) + ");}catch(e){}";
            runOnUiThread(() -> { try { webView.evaluateJavascript(js, null); } catch (Exception e) { } });
        }

        /** 官方事件轮询 GET event/polling（WebAPI.sendEventPolling + HttpCommunication.sendRequest 1:1）：
         *  普通请求-响应（非 chunked），响应体即事件 JSON 文本；超时取官方 DEFAULT_TIMEOUT=60000（长轮询挂起）。
         *  query 由 JS 按官方 EventMethod 选定：ver110 端点默认 timeout=long，其余默认 continue=on。
         *  一次请求对应官方 EventThread 一轮，返回后由 JS 立即发起下一轮。 */
        @JavascriptInterface
        public void eventWatch(String url, String cb) {
            evtStopped = false;
            Thread t = new Thread(() -> {
                evtThread = Thread.currentThread();
                String out;
                HttpURLConnection c = null;
                try {
                    c = openConn(url);
                    evtConn = c;
                    c.setRequestMethod("GET");
                    c.setConnectTimeout(8000);                  // 连接超时独立收紧：相机断电时尽快返回由事件循环退避重试
                    c.setReadTimeout(60000);                    // 官方 DEFAULT_TIMEOUT（长轮询挂起）
                    c.setRequestProperty("Accept-Encoding", ""); // 与官方 sendRequest 一致
                    int code = c.getResponseCode();
                    if (code != 200) {
                        out = "HTTP " + code;
                        // 把相机 JSON 里的 message（Device busy / Already started …）带给 JS，便于区分处理
                        try {
                            InputStream es = c.getErrorStream();
                            if (es != null) {
                                byte[] eb = new byte[2048];
                                int r = es.read(eb);
                                if (r > 0) {
                                    String m = errMessage(new String(eb, 0, r, "UTF-8"));
                                    if (!m.isEmpty()) out += " " + m;
                                }
                                try { es.close(); } catch (Exception ignored) { }
                            }
                        } catch (Exception ignored) { }
                    } else {
                        int len = c.getContentLength();
                        InputStream in = c.getInputStream();
                        byte[] body;
                        if (len > 0) body = readBytesRaw(in, Math.min(len, 8 * 1024 * 1024));
                        else {
                            ByteArrayOutputStream bos = new ByteArrayOutputStream();
                            byte[] tmp = new byte[4096]; int r;
                            while ((r = in.read(tmp)) != -1) bos.write(tmp, 0, r);
                            body = bos.toByteArray();
                        }
                        out = new String(body, java.nio.charset.StandardCharsets.UTF_8);
                    }
                } catch (java.net.SocketTimeoutException e) {
                    out = "TIMEOUT";
                } catch (Exception e) {
                    out = "ERR " + e.getClass().getSimpleName();
                } finally {
                    if (evtConn == c) evtConn = null;   // 只清自己的引用，避免旧线程收尾把新会话的 evtConn 置空
                    if (c != null) { try { c.disconnect(); } catch (Exception e) { } }
                }
                evtCb(cb, out);
            });
            t.start();
        }

        /** 官方事件流 GET event/monitoring（HttpCommunication.getChunkResponse/readChunk +
         *  EventThread.onChunkResult 1:1）：原生 Socket 手写 HTTP/1.1，标准 HTTP chunked 传输，
         *  每个 chunk 即一个 binary-unit，经 OrgFormatDataSet 取 0x02 事件 JSON 并【持续回调】（多帧），
         *  仅当 size=0 流结束 / 60s 无任何 chunk / 异常 / 被 stopEvent 停止时回调一次结束信号：
         *  CLOSED / TIMEOUT / HTTP xxx / ERR xxx / STOPPED，JS 据此决定重连。 */
        @JavascriptInterface
        public void monitorWatch(String url, String cb) {
            evtStopped = false;
            Thread t = new Thread(() -> {
                evtThread = Thread.currentThread();
                Socket sock = null;
                String out = "CLOSED";
                try {
                    URL u = new URL(url);
                    boolean tlsUrl = "https".equalsIgnoreCase(u.getProtocol());
                    int uport = u.getPort() > 0 ? u.getPort() : (tlsUrl ? 443 : 80);
                    // 连接必须带超时（不带超时的阻塞 connect 在相机断电时可能卡 1~2 分钟，事件流迟迟无法重连）
                    if (tlsUrl) {
                        // https：先建立带超时的普通 Socket，再叠加 TLS（信任相机自签名证书，不做主机名校验）
                        Socket raw = new Socket();
                        raw.connect(new InetSocketAddress(u.getHost(), uport), 8000);
                        sock = ((javax.net.ssl.SSLSocketFactory) tlsContext().getSocketFactory())
                                .createSocket(raw, u.getHost(), uport, true);
                    } else {
                        sock = new Socket();
                        sock.connect(new InetSocketAddress(u.getHost(), uport), 8000);
                    }
                    evtSocket = sock;
                    sock.setSoTimeout(60000);                  // 官方 DEFAULT_TIMEOUT（心跳帧会持续重置）
                    if (sock instanceof SSLSocket) ((SSLSocket) sock).startHandshake();
                    InputStream in = sock.getInputStream();
                    OutputStream os = sock.getOutputStream();
                    // 官方请求行 + 请求头（HttpCommunication.getChunkResponse 原样）；
                    // 非默认端口时 Host 必须带端口（HTTP/1.1 规范），并禁 gzip（响应体是二进制事件帧，不能解压）
                    String hostHdr = u.getHost();
                    boolean defPort = ("https".equalsIgnoreCase(u.getProtocol()) && uport == 443)
                            || ("http".equalsIgnoreCase(u.getProtocol()) && uport == 80);
                    if (!defPort) hostHdr += ":" + uport;
                    StringBuilder req = new StringBuilder();
                    req.append("GET ").append(u.getFile()).append(" HTTP/1.1\r\n");
                    req.append("HOST: ").append(hostHdr).append("\r\n");
                    req.append("Accept-Encoding: identity\r\n");
                    req.append("\r\n");
                    os.write(req.toString().getBytes("ISO-8859-1"));
                    os.flush();
                    // 响应行（跳过 HTTP 100 Continue）
                    int code = 0;
                    String line;
                    while (true) {
                        line = readLineRaw(in);
                        if (line.startsWith("HTTP/1.")) {
                            java.util.regex.Matcher m =
                                    java.util.regex.Pattern.compile("\\s(\\d+)\\s(.+)").matcher(line);
                            if (m.find()) {
                                code = Integer.parseInt(m.group(1));
                                if (code != 100) break;
                            }
                        }
                    }
                    // 响应头（读到空行）
                    java.util.Map<String, String> hdr = new java.util.HashMap<>();
                    line = readLineRaw(in);
                    while (line != null && !line.isEmpty() && line.contains(":")) {
                        String[] kv = line.split(":", 2);
                        if (kv.length == 2) hdr.put(kv[0].trim(), kv[1].trim());
                        line = readLineRaw(in);
                    }
                    if (code == 200) {
                        // 官方 readChunk：十六进制 size 行 -> size 字节数据 -> 2B CRLF；size=0 结束
                        while (!evtStopped && !Thread.currentThread().isInterrupted()) {
                            String sizeLine = readLineRaw(in);
                            int size;
                            try {
                                int semi = sizeLine.indexOf(';');   // 忽略 chunk extension
                                String hex = (semi >= 0 ? sizeLine.substring(0, semi) : sizeLine).trim();
                                size = Integer.parseInt(hex, 16);
                            }
                            catch (NumberFormatException e) { out = "ERR BadChunk"; break; }
                            if (size == 0) { out = "CLOSED"; break; }
                            byte[] chunk = readBytesRaw(in, size);
                            readBytesRaw(in, 2);                 // 尾随 CRLF
                            // 官方 EventThread.onChunkResult：OrgFormat 解析，事件帧回调，线程存活则继续
                            OrgFormatDataSet org = new OrgFormatDataSet(chunk);
                            byte[] ev = org.getEventData();
                            if (ev != null) {
                                evtCb(cb, new String(ev, java.nio.charset.StandardCharsets.UTF_8));
                            }
                        }
                        if (evtStopped) out = "STOPPED";
                    } else {
                        long cl = 0;
                        try { if (hdr.containsKey("Content-Length")) cl = Long.parseLong(hdr.get("Content-Length")); }
                        catch (NumberFormatException e) { /* 忽略 */ }
                        if (cl > 0) readBytesRaw(in, (int) Math.min(cl, 4096));
                        out = "HTTP " + code;
                    }
                } catch (java.net.SocketTimeoutException e) {
                    out = "TIMEOUT";
                } catch (Exception e) {
                    out = evtStopped ? "STOPPED" : ("ERR " + e.getClass().getSimpleName());
                } finally {
                    if (evtSocket == sock) evtSocket = null;   // 只清自己的引用，避免旧流收尾把新流的 evtSocket 置空
                    if (sock != null) { try { sock.close(); } catch (Exception e) { } }
                }
                evtCb(cb, out);   // 结束信号（帧已在循环中持续回调）
            });
            t.start();
        }

        /** 官方停止事件监听（EventThread.stopThread 1:1）：
         *  POLLING_CONTINUE/SHORT/LONG -> DELETE event/polling；MONITORING -> DELETE event/monitoring。
         *  先解除在途阻塞读（关闭 Socket/连接、中断线程），再发官方 DELETE 清理相机侧事件会话。
         *  kind="polling"|"monitoring"；url=对应事件端点完整 URL（无则只中断不发 DELETE）。 */
        @JavascriptInterface
        public void stopEvent(String kind, String url) {
            evtStopped = true;
            try { if (evtSocket != null) evtSocket.close(); } catch (Exception e) { }
            try { if (evtConn != null) evtConn.disconnect(); } catch (Exception e) { }
            try { if (evtThread != null) evtThread.interrupt(); } catch (Exception e) { }
            if (url == null || url.length() == 0) return;
            apiExec.execute(() -> {
                HttpURLConnection c = null;
                try {
                    c = openConn(url);
                    c.setRequestMethod("DELETE");
                    c.setConnectTimeout(6000);
                    c.setReadTimeout(6000);
                    c.setRequestProperty("Accept-Encoding", "");
                    c.getResponseCode();
                } catch (Exception e) { /* 相机可能已断开，忽略 */ }
                finally { if (c != null) { try { c.disconnect(); } catch (Exception e) { } } }
            });
        }

        /** 异步 GET（列表/能力/增量探测都走它）：后台线程请求，完成回调 cb(<JSON 字符串>)。 */
        @JavascriptInterface
        public void asyncGet(String url, String cb) {
            apiExec.execute(() -> {
                final String r = doGet(url, 20000);   // 相机忙时枚举目录慢，放宽读超时到 20s
                final String js = "try{" + cb + "(" + quote(r) + ");}catch(e){}";
                runOnUiThread(() -> { try { if (webView != null) webView.evaluateJavascript(js, null); } catch (Exception e) { } });
            });
        }

        /* ===== 图库缩略图：只有一个尺寸，一次上屏就是正向的（已取消「高清缩略图」后台补图） =====
         * 同一任务内先取 ?kind=info 的 rotate（0/90/180/270，缓存 .rot 后同图 0 请求），
         * 再取 ?kind=thumbnail 内嵌小图（160x120，几 KB），需要时按 rotate 顺时针摆正后落盘，
         * 只回调一次最终图（final=1）—— 首屏即正图、无闪烁，也不再向相机请求 ?kind=display 大图。
         * 只有相机明确不支持缩略图（400/404/406/415）时才用一次 ?kind=display 摆正兜底；
         * 相机忙（503/超时）不走 display 兜底，直接失败交给 JS 稍后重试，避免忙时再压 8MB 大请求。
         * 缓存 cacheDir/thumbs3/：<key>.lo.jpg 摆正后的缩略图（rotate=0 且 JPEG 时原样落盘不转码），
         *   <key>.rot 该文件的 rotate 缓存（0 也缓存，避免重复 info 请求）。
         */
        @JavascriptInterface
        public void thumbGet(final String baseUrl, final String href, final String filename, final String cb) {
            thumbExec.execute(() -> {
                try {
                    if (href == null || !href.startsWith("/")) { emitThumb(cb, href, "", true); return; }
                    String base = normalizeBase(baseUrl);
                    if (base.isEmpty()) { emitThumb(cb, href, "", true); return; }
                    String baseKey = Integer.toHexString(base.hashCode()) + "_" + safeThumbName(filename);
                    File dir = thumbDir();
                    File loF = new File(dir, baseKey + ".lo.jpg");
                    File rotF = new File(dir, baseKey + ".rot");
                    // 只有「图 + 方向」都拿到才算有效缓存：方向未知时缓存的图可能是歪的，删掉重取一次
                    if (loF.exists() && loF.length() > 0 && rotF.exists()) {
                        emitThumb(cb, href, loF.toURI().toString(), true);
                        return;
                    }
                    if (loF.exists()) loF.delete();   // 0 字节坏缓存 / 方向未知的旧缓存
                    // 1) 先拿方向（缓存在 .rot，之后同图 0 请求；短超时 1 次，失败不阻塞缩略图）
                    int rot = fetchRotate(base, href, dir, baseKey);
                    if (rot < 0) rot = 0;   // 方向未知：先按 0 出图，但 .rot 未写，下次会重取方向
                    int[] st = new int[1];
                    byte[] raw = fetchSmallBytes(base + href + "?kind=thumbnail", 2500, 6000, 2 * 1024 * 1024, st);
                    if (raw != null && raw.length > 0) {
                        String loUrl;
                        if (rot == 0 && isJpeg(raw)) {
                            loUrl = saveBytesAtomic(dir, loF, raw) ? loF.toURI().toString() : "";
                        } else {
                            loUrl = saveScaledThumb(dir, loF.getName(), raw, 480, rot);
                        }
                        emitThumb(cb, href, loUrl, true);
                        return;
                    }
                    // 2) 仅「格式明确不支持缩略图」时用 display 兜底；503/超时不压大请求
                    boolean unsupported = st[0] == 400 || st[0] == 404 || st[0] == 406 || st[0] == 415;
                    if (unsupported) {
                        byte[] data = fetchSmallBytes(base + href + "?kind=display", 4000, 12000, 8 * 1024 * 1024);
                        if (data != null && data.length > 0) {
                            String u = saveScaledThumb(dir, loF.getName(), data, 480, rot);
                            if (!u.isEmpty()) { emitThumb(cb, href, u, true); return; }
                        }
                    }
                    emitThumb(cb, href, "", true);
                } catch (Throwable t) {
                    emitThumb(cb, href, "", true);
                }
            });
        }

        /** 读 rotate 缓存：0/90/180/270，未缓存或损坏返回 -1。 */
        private int readRotateCache(File dir, String baseKey) {
            File rf = new File(dir, baseKey + ".rot");
            try {
                if (rf.exists() && rf.length() > 0) {
                    String t = new String(java.nio.file.Files.readAllBytes(rf.toPath()), "UTF-8").trim();
                    int v = Integer.parseInt(t);
                    if (v == 0 || v == 90 || v == 180 || v == 270) return v;
                }
            } catch (Exception ignored) { }
            return -1;
        }

        /** 取 rotate：先查 .rot 缓存；否则 GET ?kind=info（短超时、只试 1 次）解析 rotate，成功才写缓存。
         *  返回 0/90/180/270；失败（相机忙/超时）返回 -1：不缓存，缩略图先按 0 出图，下次重试方向。 */
        private int fetchRotate(String base, String href, File dir, String baseKey) {
            int cached = readRotateCache(dir, baseKey);
            if (cached >= 0) return cached;
            int rot = 0;
            boolean ok = false;
            try {
                // info 只是元数据：短超时 + 不重试，避免相机忙时白白占住缩略图线程 6~12 秒
                byte[] raw = fetchSmallBytes(base + href + "?kind=info", 1500, 3000, 64 * 1024, null, 1);
                if (raw != null && raw.length > 0) {
                    JSONObject o = new JSONObject(new String(raw, "UTF-8"));
                    String r = o.optString("rotate", "0").trim();
                    if ("90".equals(r)) rot = 90;
                    else if ("180".equals(r)) rot = 180;
                    else if ("270".equals(r)) rot = 270;
                    else rot = 0;
                    ok = true;
                }
            } catch (Exception ignored) { ok = false; }
            if (ok) {
                File rf = new File(dir, baseKey + ".rot");
                File tmp = new File(dir, baseKey + ".rot." + System.nanoTime() + ".tmp");
                FileOutputStream fos = null;
                try {
                    fos = new FileOutputStream(tmp);
                    fos.write(String.valueOf(rot).getBytes("UTF-8"));
                    fos.close();
                    fos = null;
                    if (rf.exists()) rf.delete();
                    tmp.renameTo(rf);
                } catch (Exception ignored) {
                } finally {
                    if (fos != null) { try { fos.close(); } catch (Exception ignored) { } }
                    if (tmp.exists()) { try { tmp.delete(); } catch (Exception ignored) { } }
                }
            }
            return ok ? rot : -1;
        }

        private void emitThumb(String cb, String href, String url, boolean fin) {
            final String js = "try{" + cb + "(" + quote(href) + "," + quote(url) + "," + (fin ? "1" : "0") + ");}catch(e){}";
            runOnUiThread(() -> {
                try { webView.evaluateJavascript(js, null); } catch (Exception e) { }
            });
        }

        private String normalizeBase(String baseUrl) {
            String base = baseUrl == null ? "" : baseUrl.trim();
            while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
            return base;
        }

        private String safeThumbName(String filename) {
            String fname = (filename == null || filename.isEmpty()) ? "file" : filename;
            return fname.replaceAll("[^A-Za-z0-9._-]", "_");
        }

        private File thumbDir() {
            File dir = new File(getCacheDir(), "thumbs3");
            if (!dir.exists()) dir.mkdirs();
            return dir;
        }

        private boolean isJpeg(byte[] b) {
            return b != null && b.length > 64 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xFF) == 0xD8;
        }

        /** 原样写文件（先写临时文件再改名），用于直接缓存相机返回的小图字节，不解码不转码。 */
        private boolean saveBytesAtomic(File dir, File out, byte[] data) {
            File tmp = new File(dir, out.getName() + "." + System.nanoTime() + ".tmp");
            FileOutputStream fos = null;
            try {
                fos = new FileOutputStream(tmp);
                fos.write(data);
                fos.flush();
                fos.close();
                fos = null;
                if (out.exists()) out.delete();
                return tmp.renameTo(out);
            } catch (Exception e) {
                return false;
            } finally {
                if (fos != null) { try { fos.close(); } catch (Exception ignored) { } }
                if (tmp.exists()) { try { tmp.delete(); } catch (Exception ignored) { } }
            }
        }

        /** 解码并按 rotate 摆正、缩放到最大边 maxDim 后保存为 JPEG，返回 file:// URL（失败返回 ""）。 */
        private String saveScaledThumb(File dir, String name, byte[] data, int maxDim, int rotateDeg) {
            Bitmap bm = decodeScaledThumb(data, maxDim, rotateDeg);
            if (bm == null) return "";
            File out = new File(dir, name);
            File tmp = new File(dir, name + "." + System.nanoTime() + ".tmp");
            boolean ok = false;
            FileOutputStream fos = null;
            try {
                fos = new FileOutputStream(tmp);
                ok = bm.compress(Bitmap.CompressFormat.JPEG, 86, fos);
            } catch (Exception e) {
                ok = false;
            } finally {
                try { bm.recycle(); } catch (Exception ignored) { }
                if (fos != null) { try { fos.close(); } catch (Exception ignored) { } }
            }
            if (ok && tmp.length() > 0) {
                if (out.exists()) out.delete();
                ok = tmp.renameTo(out);
            } else {
                ok = false;
            }
            if (!ok) { try { tmp.delete(); } catch (Exception ignored) { } return ""; }
            return out.toURI().toString();
        }

        private static void sleepQuiet(long ms) {
            try { Thread.sleep(ms); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }

        /**
         * 拉取一个小 URL 的字节。相机忙（429/502/503/504）或网络异常自动重试（最多 3 次，短暂退避），
         * 成功读完归还连接复用 keep-alive；401/403/404 等确定性失败不重试直接返回 null。
         */
        private byte[] fetchSmallBytes(String url, int connectMs, int readMs, int maxBytes) {
            return fetchSmallBytes(url, connectMs, readMs, maxBytes, null);
        }

        /**
         * 拉取一个小 URL 的字节。相机忙（429/502/503/504）或网络异常最多重试 1 次（短退避 350ms），
         * 成功读完归还连接复用 keep-alive；401/403/404 等确定性失败不重试直接返回 null。
         * statusOut[0] 回写最后一次 HTTP 状态码（异常为 0），用于区分「格式不支持(400/404/415)」与「相机忙(503)/异常」。
         */
        private byte[] fetchSmallBytes(String url, int connectMs, int readMs, int maxBytes, int[] statusOut) {
            return fetchSmallBytes(url, connectMs, readMs, maxBytes, statusOut, 2);
        }

        /**
         * 缩略图/元数据专用的低速通道：
         *  - 全局冷却：任何一次请求遇相机 429/502/503/504 就设置 thumbPauseUntil，所有缩略图线程统一先等再发，
         *    避免 4 个线程在相机忙时各自重试、越忙越发（503 风暴）；
         *  - 最多 maxAttempts 次尝试（info 只 1 次，thumbnail 2 次），403/404 等确定性失败不重试。
         */
        private byte[] fetchSmallBytes(String url, int connectMs, int readMs, int maxBytes, int[] statusOut, int maxAttempts) {
            if (statusOut != null && statusOut.length > 0) statusOut[0] = 0;
            if (maxAttempts < 1) maxAttempts = 1;
            for (int attempt = 0; attempt < maxAttempts; attempt++) {
                long pause = thumbPauseUntil - System.currentTimeMillis();
                if (pause > 0) sleepQuiet(Math.min(pause, 1500) + (long) (Math.random() * 120));
                HttpURLConnection c = null;
                InputStream in = null;
                boolean keep = false;
                try {
                    c = openConn(url);
                    c.setConnectTimeout(connectMs);
                    c.setReadTimeout(readMs);
                    c.setRequestProperty("Accept", "*/*");
                    c.setRequestProperty("Accept-Encoding", "");   // 官方 sendRequest：禁 gzip
                    c.setRequestProperty("User-Agent", "canon-backup/1.0");
                    int code = c.getResponseCode();
                    if (statusOut != null && statusOut.length > 0) statusOut[0] = code;
                    if (code != 200) {
                        boolean busy = (code == 429 || code == 502 || code == 503 || code == 504);
                        if (busy) thumbPauseUntil = Math.max(thumbPauseUntil, System.currentTimeMillis() + 700);
                        try { c.disconnect(); } catch (Exception ignored) { }
                        c = null;
                        if (busy && attempt < maxAttempts - 1) { sleepQuiet(500); continue; }
                        return null;
                    }
                    in = new BufferedInputStream(c.getInputStream());
                    ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
                    byte[] buf = new byte[16384];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        bos.write(buf, 0, n);
                        if (bos.size() > maxBytes) return null;
                    }
                    try { in.close(); } catch (Exception ignored) { }
                    in = null;
                    keep = true;   // 完整读完：不 disconnect，连接放回池里复用
                    return bos.toByteArray();
                } catch (Exception e) {
                    if (attempt < maxAttempts - 1) { sleepQuiet(450); continue; }
                    return null;
                } finally {
                    if (in != null) { try { in.close(); } catch (Exception ignored) { } }
                    if (!keep && c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
                }
            }
            return null;
        }

        /** 解码、按 rotateDeg 顺时针旋转摆正，并缩放到最大边 maxDim 的位图（不放大小图；失败返回 null）。 */
        private Bitmap decodeScaledThumb(byte[] data, int maxDim, int rotateDeg) {
            Bitmap bm = null;
            try {
                BitmapFactory.Options o = new BitmapFactory.Options();
                o.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(data, 0, data.length, o);
                if (o.outWidth <= 0 || o.outHeight <= 0) return null;
                int sample = 1;
                while (Math.max(o.outWidth, o.outHeight) / (sample * 2) >= maxDim) sample *= 2;
                BitmapFactory.Options o2 = new BitmapFactory.Options();
                o2.inSampleSize = sample;
                bm = BitmapFactory.decodeByteArray(data, 0, data.length, o2);
                if (bm == null) return null;
                if (rotateDeg == 90 || rotateDeg == 180 || rotateDeg == 270) {
                    Matrix m = new Matrix();
                    m.postRotate(rotateDeg);
                    Bitmap rb = Bitmap.createBitmap(bm, 0, 0, bm.getWidth(), bm.getHeight(), m, true);
                    if (rb != bm) { bm.recycle(); bm = rb; }
                }
                int w = bm.getWidth(), h = bm.getHeight();
                int mx = Math.max(w, h);
                if (mx > maxDim) {
                    float sc = (float) maxDim / mx;
                    Bitmap sb = Bitmap.createScaledBitmap(bm, Math.max(1, Math.round(w * sc)), Math.max(1, Math.round(h * sc)), true);
                    if (sb != bm) { bm.recycle(); bm = sb; }
                }
                return bm;
            } catch (Exception e) {
                if (bm != null) { try { bm.recycle(); } catch (Exception ignored) { } }
                return null;
            }
        }

        /** 网络诊断：Wi-Fi / 本机 IP / 同网段 / TCP 端口 / HTTP(S) 接口，逐项返回结果文本。 */
        @JavascriptInterface
        public String diagnose(String scheme, String ip, String port) {
            String sch = (scheme != null && "https".equalsIgnoreCase(scheme.trim())) ? "https" : "http";
            StringBuilder sb = new StringBuilder();
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                WifiInfo wi = wm.getConnectionInfo();
                int ipInt = wi.getIpAddress();
                String localIp = String.format(Locale.ROOT, "%d.%d.%d.%d",
                        ipInt & 0xff, (ipInt >> 8) & 0xff, (ipInt >> 16) & 0xff, (ipInt >> 24) & 0xff);
                String ssid = wi.getSSID();
                sb.append("Wi-Fi: ").append(ssid == null || ssid.length() == 0 ? "(未连接 Wi-Fi)" : ssid.replace("\"", ""))
                        .append("  手机IP: ").append(localIp);
                String[] a = localIp.split("\\.");
                String[] b = ip.split("\\.");
                boolean same = a.length == 4 && b.length == 4
                        && a[0].equals(b[0]) && a[1].equals(b[1]) && a[2].equals(b[2]);
                sb.append("\n网段: 相机IP ").append(ip).append(same ? " 与手机同网段(/24)" : " 与手机不在同一网段!");
            } catch (Exception e) {
                sb.append("Wi-Fi信息获取失败: ").append(e.getMessage());
            }
            boolean tcp = false;
            try {
                Socket sock = new Socket();
                sock.connect(new InetSocketAddress(ip, Integer.parseInt(port)), 2500);
                sock.close();
                tcp = true;
            } catch (Exception e) { /* 不通 */ }
            sb.append("\nTCP: ").append(ip).append(":").append(port).append(tcp ? " 端口可达" : " 连接超时/失败（相机未开机/不在同一网络）");
            String http = doGet(sch + "://" + ip + ":" + port + "/ccapi", 5000);
            sb.append("\n").append(sch.toUpperCase(Locale.ROOT)).append(" /ccapi: ").append(http);
            return sb.toString();
        }

        // ================= 自动发现相机（SSDP + 局域网扫描） =================
        /** 单次只允许一个发现任务在跑，避免重复触发并发扫描。 */
        private final AtomicBoolean discovering = new AtomicBoolean(false);

        /** 发现结果。 */
        private static class FoundCam {
            String ip = "";
            int port = 8080;
            String scheme = "http";
            String name = "";
            String model = "";
            String via = "";
        }

        /**
         * 自动查找当前 Wi-Fi/局域网里的佳能相机，结果通过 cb 回调（JSON 字符串）：
         * {"ok":true,"devices":[{"ip":"192.168.1.2","port":8080,"scheme":"http","name":"...","model":"...","via":"ssdp|scan|hint"}]}
         * 顺序：① 上次保存的 IP 直接探活（最快）→ ② 官方 UPnP/SSDP（M-SEARCH）→ ③ 同网段扫描兜底（/24）。
         */
        @JavascriptInterface
        public void discoverCamera(String schemeArg, String portArg, String hintIp, String cb) {
            apiExec.execute(() -> {
                String r;
                try {
                    r = doDiscover(schemeArg, portArg, hintIp == null ? "" : hintIp.trim());
                } catch (Exception e) {
                    r = "{\"ok\":false,\"devices\":[],\"error\":" + quote(e.getClass().getSimpleName() + ": " + (e.getMessage() == null ? "无详情" : e.getMessage())) + "}";
                }
                final String js = "try{" + cb + "(" + quote(r) + ");}catch(e){}";
                runOnUiThread(() -> { try { webView.evaluateJavascript(js, null); } catch (Exception e) { } });
            });
        }

        private String doDiscover(String schemeArg, String portArg, String hintIp) {
            if (!discovering.compareAndSet(false, true)) {
                return "{\"ok\":false,\"devices\":[],\"error\":\"busy\"}";
            }
            try {
                String scheme = "https".equalsIgnoreCase(schemeArg == null ? "" : schemeArg.trim()) ? "https" : "http";
                int uiPort = 0;
                try { uiPort = Integer.parseInt(portArg == null ? "" : portArg.trim()); } catch (Exception ignored) { }
                if (uiPort <= 0 || uiPort > 65535) uiPort = "https".equals(scheme) ? 443 : 8080;

                Map<String, FoundCam> found = new LinkedHashMap<>();
                // ① 上次成功的 IP：直接探活，命中即秒连
                if (isIpv4(hintIp)) {
                    for (String[] t : targetList(scheme, uiPort)) {
                        FoundCam d = probeHost(hintIp, t[0], parseIntSafe(t[1], 8080));
                        if (d != null) { d.via = "hint"; found.put(d.ip + ":" + d.port, d); break; }
                    }
                }
                // ② 官方 UPnP/SSDP 发现（M-SEARCH，响应里带设备描述 Location → X_accessURL）
                if (found.isEmpty()) {
                    try { ssdpDiscover(found); } catch (Exception ignored) { }
                }
                // ③ 同网段扫描兜底（相机热点/路由器 DHCP 下 /24 内逐台探测）
                if (found.isEmpty()) {
                    try { scanSubnet(found, scheme, uiPort); } catch (Exception ignored) { }
                }
                // 网段扫描线程在 latch 超时后可能仍在收尾：加锁取快照再拼 JSON，避免并发修改 HashMap / 迭代异常
                List<FoundCam> devices;
                synchronized (found) { devices = new ArrayList<>(found.values()); }
                StringBuilder sb = new StringBuilder("{\"ok\":true,\"devices\":[");
                boolean first = true;
                for (FoundCam d : devices) {
                    if (!first) sb.append(",");
                    first = false;
                    sb.append("{\"ip\":").append(quote(d.ip))
                            .append(",\"port\":").append(d.port)
                            .append(",\"scheme\":").append(quote(d.scheme))
                            .append(",\"name\":").append(quote(d.name == null ? "" : d.name))
                            .append(",\"model\":").append(quote(d.model == null ? "" : d.model))
                            .append(",\"via\":").append(quote(d.via == null ? "" : d.via)).append("}");
                }
                sb.append("]}");
                return sb.toString();
            } finally {
                discovering.set(false);
            }
        }

        private static boolean isIpv4(String s) {
            if (s == null) return false;
            String[] p = s.trim().split("\\.");
            if (p.length != 4) return false;
            for (String x : p) {
                try { int v = Integer.parseInt(x); if (v < 0 || v > 255) return false; }
                catch (NumberFormatException e) { return false; }
            }
            return true;
        }

        private static int parseIntSafe(String s, int def) {
            try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
        }

        /** 探测目标列表：用户所选 (协议,端口) + 该协议的标准默认端口互补。 */
        private static List<String[]> targetList(String scheme, int port) {
            List<String[]> list = new ArrayList<>();
            list.add(new String[]{scheme, String.valueOf(port)});
            if ("https".equals(scheme)) {
                if (port != 8080) list.add(new String[]{"http", "8080"});
                if (port != 443) list.add(new String[]{"https", "443"});
            } else {
                if (port != 8080) list.add(new String[]{"http", "8080"});
                if (port != 443) list.add(new String[]{"https", "443"});
            }
            return list;
        }

        /** 官方 UPnP/SSDP 发现（M-SEARCH → Location 设备描述 XML → X_accessURL）。 */
        private void ssdpDiscover(Map<String, FoundCam> found) {
            WifiManager.MulticastLock lock = null;
            DatagramSocket sock = null;
            try {
                try {
                    WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                    if (wm != null) {
                        lock = wm.createMulticastLock("canon-ssdp");
                        lock.setReferenceCounted(false);
                        lock.acquire();
                    }
                } catch (Exception ignored) { }
                sock = new DatagramSocket();
                sock.setSoTimeout(300);
                String msg = "M-SEARCH * HTTP/1.1\r\n"
                        + "HOST: 239.255.255.250:1900\r\n"
                        + "MAN: \"ssdp:discover\"\r\n"
                        + "MX: 2\r\n"
                        + "ST: urn:schemas-canon-com:service:ICPO-CameraControlAPIService:1\r\n\r\n";
                byte[] data = msg.getBytes("UTF-8");
                InetAddress mc = InetAddress.getByName("239.255.255.250");
                for (int i = 0; i < 2; i++) {
                    sock.send(new DatagramPacket(data, data.length, mc, 1900));
                    try { Thread.sleep(120); } catch (InterruptedException ignored) { }
                }
                long deadline = System.currentTimeMillis() + 2500;
                long firstFound = 0;
                while (System.currentTimeMillis() < deadline) {
                    // 已收到应答：再等 0.5s 收齐网络里的多台相机后提前结束（单台相机时发现更快）
                    if (firstFound > 0 && System.currentTimeMillis() - firstFound > 500) break;
                    byte[] buf = new byte[4096];
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    try { sock.receive(p); } catch (SocketTimeoutException te) { continue; }
                    String resp = new String(p.getData(), 0, p.getLength(), "UTF-8");
                    String loc = headerValue(resp, "LOCATION");
                    if (loc == null || loc.length() == 0) continue;
                    FoundCam d = fetchDeviceDesc(loc);
                    if (d == null || d.ip.length() == 0) {
                        try {
                            URL lu = new URL(loc);
                            d = new FoundCam();
                            d.ip = lu.getHost();
                            d.port = lu.getPort() > 0 ? lu.getPort() : 8080;
                            d.scheme = "http";
                        } catch (Exception e) { continue; }
                    }
                    d.via = "ssdp";
                    found.put(d.ip + ":" + d.port, d);
                    if (firstFound == 0) firstFound = System.currentTimeMillis();
                }
            } catch (Exception ignored) {
            } finally {
                if (sock != null) { try { sock.close(); } catch (Exception ignored) { } }
                if (lock != null) { try { lock.release(); } catch (Exception ignored) { } }
            }
        }

        private static String headerValue(String resp, String key) {
            if (resp == null) return null;
            for (String line : resp.split("\r?\n")) {
                int i = line.indexOf(':');
                if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(key)) return line.substring(i + 1).trim();
            }
            return null;
        }

        /** 拉取 SSDP 响应里的设备描述 XML，解析 X_accessURL（CCAPI 根地址）与名称。 */
        private FoundCam fetchDeviceDesc(String location) {
            HttpURLConnection c = null;
            try {
                c = openConn(location);
                c.setConnectTimeout(1500);
                c.setReadTimeout(2000);
                c.setRequestProperty("Accept", "*/*");
                c.setRequestProperty("Accept-Encoding", "");
                int code = c.getResponseCode();
                if (code != 200) return null;
                InputStream in = c.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    if (bos.size() > 131072) break;
                }
                in.close();
                String xml = bos.toString("UTF-8");
                String access = xmlTag(xml, "X_accessURL");
                FoundCam d = new FoundCam();
                d.name = xmlTag(xml, "friendlyName");
                if (d.name == null || d.name.length() == 0) d.name = xmlTag(xml, "modelName");
                d.model = xmlTag(xml, "modelName");
                if (access != null && access.length() > 0) {
                    URL au = new URL(access.trim());
                    d.ip = au.getHost();
                    d.scheme = "https".equalsIgnoreCase(au.getProtocol()) ? "https" : "http";
                    d.port = au.getPort() > 0 ? au.getPort() : ("https".equals(d.scheme) ? 443 : 80);
                } else {
                    URL lu = new URL(location);
                    d.ip = lu.getHost();
                    d.port = 8080;
                    d.scheme = "http";
                }
                return d;
            } catch (Exception e) {
                return null;
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
            }
        }

        /** 从 XML 文本取标签值：兼容命名空间前缀（ns:X_accessURL）、属性与换行。 */
        private static String xmlTag(String xml, String tag) {
            if (xml == null || tag == null) return null;
            try {
                Pattern p = Pattern.compile("(?is)<(?:[\\w.-]+:)?" + tag + "[^>]*>\\s*(.*?)\\s*</");
                Matcher m = p.matcher(xml);
                if (m.find()) {
                    String v = m.group(1).replace("\\_", "_").trim();
                    if (v.length() > 0) return v;
                }
            } catch (Exception ignored) { }
            return null;
        }

        /** 同网段扫描：对本机所在 /24 的 1~254 并发探测（网关优先），命中佳能 CCAPI 即返回。
         *  按「探测目标（协议+端口）」分批：先用 UI 当前选择的协议/端口扫一轮全部主机（绝大多数情况一轮命中），
         *  未命中再用互补的默认端口重扫，避免每台主机都逐个端口试导致扫描时间成倍放大。 */
        private void scanSubnet(final Map<String, FoundCam> found, final String scheme, final int uiPort) {
            final List<String> hosts = candidateHosts();
            final List<String[]> targets = targetList(scheme, uiPort);
            final ExecutorService pool = Executors.newFixedThreadPool(48);
            try {
                for (String[] t : targets) {
                    if (!found.isEmpty()) break;
                    final String ts = t[0];
                    final int tp = parseIntSafe(t[1], 8080);
                    final CountDownLatch latch = new CountDownLatch(hosts.size());
                    for (final String ip : hosts) {
                        pool.execute(() -> {
                            try {
                                if (!found.isEmpty()) return;
                                FoundCam d = probeHost(ip, ts, tp);
                                if (d != null) {
                                    synchronized (found) {
                                        if (found.isEmpty()) found.put(d.ip + ":" + d.port, d);
                                    }
                                }
                            } finally {
                                latch.countDown();
                            }
                        });
                    }
                    try { latch.await(8, TimeUnit.SECONDS); } catch (InterruptedException ie) { break; }
                }
            } finally {
                pool.shutdownNow();
            }
        }

        private List<String> candidateHosts() {
            LinkedHashSet<String> set = new LinkedHashSet<>();
            // 优先：网关（相机开热点时相机通常就是网关）
            try {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
                if (wm != null) {
                    android.net.DhcpInfo di = wm.getDhcpInfo();
                    if (di != null) {
                        String gw = intToIp(di.gateway);
                        if (isIpv4(gw) && !gw.startsWith("0.")) set.add(gw);
                    }
                }
            } catch (Exception ignored) { }
            List<String> prefixes = new ArrayList<>();
            List<String> selfIps = new ArrayList<>();
            try {
                for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                    if (!ni.isUp() || ni.isLoopback()) continue;
                    for (InetAddress ia : Collections.list(ni.getInetAddresses())) {
                        if (!(ia instanceof Inet4Address) || ia.isLoopbackAddress()) continue;
                        String ip = ia.getHostAddress();
                        if (ip == null || !isIpv4(ip)) continue;
                        selfIps.add(ip);
                        String p = ip.substring(0, ip.lastIndexOf('.'));
                        if (!prefixes.contains(p)) prefixes.add(p);
                    }
                }
            } catch (Exception ignored) { }
            if (prefixes.isEmpty()) prefixes.add("192.168.1");
            for (String p : prefixes) {
                for (int i = 1; i <= 254; i++) {
                    String ip = p + "." + i;
                    if (selfIps.contains(ip)) continue;
                    set.add(ip);
                }
            }
            return new ArrayList<>(set);
        }

        private static String intToIp(int i) {
            return (i & 0xff) + "." + ((i >> 8) & 0xff) + "." + ((i >> 16) & 0xff) + "." + ((i >> 24) & 0xff);
        }

        /** 探测单台主机：TCP 端口通 → HTTP(S) 验证是否佳能 CCAPI。 */
        private FoundCam probeHost(String ip, String scheme, int port) {
            Socket s = null;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(ip, port), 300);
                if (!s.isConnected()) return null;
            } catch (Exception e) {
                return null;
            } finally {
                if (s != null) { try { s.close(); } catch (Exception ignored) { } }
            }
            String base = scheme + "://" + ip + ":" + port;
            // 官方能力清单优先（AVF 机型只有 topurlfordev；非 AVF 用 /ccapi）；再兜底探测已知 contents 端
            for (String path : new String[]{"/ccapi/ver100/topurlfordev", "/ccapi/ver140/contents", "/ccapi"}) {
                String body = httpProbe(base + path);
                if (body != null) {
                    FoundCam d = new FoundCam();
                    d.ip = ip;
                    d.port = port;
                    d.scheme = scheme;
                    d.via = "scan";
                    d.name = "Canon 相机";
                    d.model = "";
                    return d;
                }
            }
            return null;
        }

        /** 探测 URL 是否像佳能 CCAPI：200 且响应体是含 ver/path/url 的 JSON 对象，或 401/403（开了 Digest 鉴权也是相机）。 */
        private String httpProbe(String url) {
            HttpURLConnection c = null;
            try {
                c = openConn(url);
                c.setConnectTimeout(700);
                c.setReadTimeout(1000);
                c.setRequestProperty("Accept", "application/json");
                c.setRequestProperty("Accept-Encoding", "");
                c.setRequestProperty("User-Agent", "canon-backup/1.0");
                int code = c.getResponseCode();
                if (code == 401 || code == 403) return "";
                if (code != 200) return null;
                InputStream in = c.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n, tot = 0;
                while ((n = in.read(buf)) != -1) {
                    bos.write(buf, 0, n);
                    tot += n;
                    if (tot > 65536) break;
                }
                in.close();
                String body = bos.toString("UTF-8").trim();
                if (body.startsWith("{") && (body.contains("\"ver") || body.contains("\"path\"") || body.contains("\"url\""))) return body;
                return null;
            } catch (Exception e) {
                return null;
            } finally {
                if (c != null) { try { c.disconnect(); } catch (Exception ignored) { } }
            }
        }

        /** 复制文本到剪贴板（供"复制日志"使用）。 */
        @JavascriptInterface
        public void copyText(String text) {
            try {
                ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                cm.setPrimaryClip(ClipData.newPlainText("canon-log", text));
            } catch (Exception e) { /* 忽略 */ }
        }

        /** 悬浮窗权限：授予后 App 可从后台随时重新拉起前台服务（Android 官方豁免），通知被划掉即秒恢复。 */
        @JavascriptInterface
        public boolean hasOverlayPermission() {
            return Build.VERSION.SDK_INT >= 23 && Settings.canDrawOverlays(MainActivity.this);
        }

        @JavascriptInterface
        public void openOverlaySettings() {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)); } catch (Exception e2) { /* 忽略 */ }
            }
        }

        /** 电池优化白名单：防止系统杀后台进程，保活更稳。 */
        @JavascriptInterface
        public void openBatterySettings() {
            try {
                Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e) {
                try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); } catch (Exception e2) { /* 忽略 */ }
            }
        }

        /** 备份完成通知：App 退到后台也能在通知栏看到成功/失败数量。 */
        @JavascriptInterface
        public void notifyBackupDone(int done, int fail) {
            try {
                NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
                if (nm == null) return;
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    NotificationChannel ch = new NotificationChannel("backup", "后台备份", NotificationManager.IMPORTANCE_LOW);
                    ch.setDescription("佳能备份通知");
                    nm.createNotificationChannel(ch);
                }
                Intent i = new Intent(MainActivity.this, MainActivity.class);
                i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
                PendingIntent pi = PendingIntent.getActivity(MainActivity.this, 2, i,
                        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
                Notification.Builder b = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                        ? new Notification.Builder(MainActivity.this, "backup")
                        : new Notification.Builder(MainActivity.this);
                b.setSmallIcon(android.R.drawable.stat_sys_download);
                b.setContentTitle("佳能备份完成");
                b.setContentText("成功 " + done + " 个" + (fail > 0 ? " · 失败 " + fail + " 个" : ""));
                b.setContentIntent(pi);
                b.setAutoCancel(true);
                nm.notify(1002, b.build());
            } catch (Exception e) { /* 忽略：通知失败不影响备份 */ }
        }

        /** 拼成合法的 JS 字符串字面量 / JSON 字符串：转义控制字符与行分隔符（U+2028/2029），
         *  防止文件名、相机错误信息里的特殊字符截断回调脚本或让 JSON.parse 失败。 */
        private String quote(String s) {
            if (s == null) s = "";
            StringBuilder sb = new StringBuilder(s.length() + 16);
            sb.append('"');
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                switch (c) {
                    case '\\': sb.append("\\\\"); break;
                    case '"': sb.append("\\\""); break;
                    case '\n': sb.append("\\n"); break;
                    case '\r': sb.append("\\r"); break;
                    case '\t': sb.append("\\t"); break;
                    case '\b': sb.append("\\b"); break;
                    case '\f': sb.append("\\f"); break;
                    default:
                        if (c < 0x20 || c == 0x2028 || c == 0x2029) sb.append(String.format(Locale.ROOT, "\\u%04x", (int) c));
                        else sb.append(c);
                }
            }
            sb.append('"');
            return sb.toString();
        }
    }
}
