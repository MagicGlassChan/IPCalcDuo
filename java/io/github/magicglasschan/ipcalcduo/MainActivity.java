package io.github.magicglasschan.ipcalcduo;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * IPCalcDuo 主界面，作者：MagicGlassChan。
 * 纯 WebView 壳：加载本地 assets/index.html，计算逻辑全部在页面内完成。
 * 无任何 native 代码，应用在 arm64-v8a / x86_64 设备上以 64 位运行时执行。
 */
public class MainActivity extends Activity {

    private WebView webView;
    private GeoUpdateManager geoUpdateManager;
    private volatile Process diagProc = null;
    private volatile Future<String> dnsFuture = null;
    private volatile Thread diagThread = null;
    private volatile boolean diagRunning = false;
    private volatile boolean diagCanceled = false;
    private volatile boolean diagTimedOut = false;
    private volatile boolean destroyed = false;
    private final ExecutorService dnsExecutor = Executors.newCachedThreadPool(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "IPCalcDuo-DNS");
            t.setDaemon(true);
            return t;
        }
    });

    @SuppressLint("SetJavaScriptEnabled")
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        geoUpdateManager = new GeoUpdateManager(this, new GeoUpdateManager.Callback() {
            @Override public void onResult(boolean updated, String version, String message) {
                emitGeoUpdateResult(updated, version, message);
            }
        });
        webView = new WebView(this);
        webView.setBackgroundColor(0xFF0B1220);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);          // localStorage 历史记录
        s.setAllowFileAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setDisplayZoomControls(false);
        s.setTextZoom(100);                     // 不随系统字体缩放破坏布局

        webView.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                emitGeoDataInfo();
                geoUpdateManager.maybeAutoUpdate();
            }
        });
        webView.addJavascriptInterface(new Bridge(), "Android");
        webView.loadUrl("file:///android_asset/index.html");
        setContentView(webView);
    }

    /** 返回键：页面内可后退则后退，否则退出应用 */
    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
        } else {
            super.onBackPressed();
        }
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        super.onPause();
    }

    @Override
    protected void onResume() {
        if (webView != null) webView.onResume();
        super.onResume();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        cancelDiag();
        dnsExecutor.shutdownNow();
        if (geoUpdateManager != null) geoUpdateManager.close();
        WebView w = webView;
        webView = null;
        if (w != null) w.destroy();
        super.onDestroy();
    }

    /** JS 桥：复制到系统剪贴板并弹出提示；读取 assets 二进制（geo 数据库） */
    class Bridge {
        @JavascriptInterface
        public void copy(final String text) {
            runOnUiThread(new Runnable() {
                @Override public void run() {
                    ClipboardManager cm =
                            (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    cm.setPrimaryClip(ClipData.newPlainText("IPCalcDuo", text));
                    Toast.makeText(MainActivity.this, "已复制：" + text, Toast.LENGTH_SHORT).show();
                }
            });
        }

        /** 返回 assets 中文件大小（字节），失败 0 */
        @JavascriptInterface
        public int assetSize(String name) {
            try (InputStream is = openAsset(name)) {
                return is.available();
            } catch (Exception e) {
                return 0;
            }
        }

        /** 分块读取 assets 二进制，返回 base64（无换行） */
        @JavascriptInterface
        public String readAsset(String name, int offset, int length) {
            if (offset < 0 || length < 0 || length > 1024 * 1024) return "";
            try (InputStream is = openAsset(name)) {
                long skipped = 0;
                while (skipped < offset) {
                    long n = is.skip(offset - skipped);
                    if (n <= 0) break;
                    skipped += n;
                }
                byte[] buf = new byte[length];
                int read = 0;
                while (read < length) {
                    int n = is.read(buf, read, length - read);
                    if (n < 0) break;
                    read += n;
                }
                return Base64.encodeToString(buf, 0, read, Base64.NO_WRAP);
            } catch (Exception e) {
                return "";
            }
        }

        /** 当前 GeoLite 数据版本与手动检查更新。 */
        @JavascriptInterface
        public String geoDataInfo() {
            return geoUpdateManager.getDataInfoJson();
        }

        @JavascriptInterface
        public void geoUpdateCheck() {
            geoUpdateManager.checkNow();
        }

        /** 网络诊断：mode = ping / pinginf / trace；逐行输出经 evaluateJavascript 回传 JS */
        @JavascriptInterface
        public synchronized void diagStart(final String mode, final String target) {
            if (destroyed || diagRunning) return;
            diagRunning = true;
            diagCanceled = false;
            diagTimedOut = false;
            Thread worker = new Thread(new Runnable() {
                @Override public void run() {
                    int code = -1;
                    try {
                        code = runDiag(mode, target);
                    } catch (Exception e) {
                        if (!diagCanceled) {
                            emitJsLine("ERR|" + (e.getMessage() == null ? e.toString() : e.getMessage()));
                        }
                    } finally {
                        if (diagCanceled) code = -2;
                        diagProc = null;
                        dnsFuture = null;
                        diagThread = null;
                        diagRunning = false;
                        emitJsDone(code);
                    }
                }
            }, "IPCalcDuo-Diagnostics");
            worker.setDaemon(true);
            diagThread = worker;
            worker.start();
        }

        @JavascriptInterface
        public void diagCancel() {
            cancelDiag();
        }
    }

    private InputStream openAsset(String name) throws IOException {
        if (name == null || name.contains("..") || name.contains("\\")
                || !(name.startsWith("geo/") || name.startsWith("oui/"))) {
            throw new IOException("非法资源路径");
        }
        File updated = geoUpdateManager.resolveGeoFile(name);
        if (updated != null) return new FileInputStream(updated);
        return getAssets().open(name);
    }

    /* ---------------- 网络诊断引擎（基于系统独立 ping 二进制） ---------------- */

    private static final Pattern P_FROM = Pattern.compile("From\\s+(\\d{1,3}(?:\\.\\d{1,3}){3})");
    private static final Pattern P_REPLY = Pattern.compile("bytes from\\s+(\\d{1,3}(?:\\.\\d{1,3}){3})[^\\n]*time[=<]\\s*([0-9.]+)\\s*ms");
    private static final Pattern P_TIME = Pattern.compile("time[=<]\\s*([0-9.]+)\\s*ms");

    private int runDiag(String mode, String target) throws Exception {
        if (!("ping".equals(mode) || "pinginf".equals(mode) || "trace".equals(mode))) {
            emitJsLine("ERR|未知诊断模式");
            return -1;
        }
        String tgt = target == null ? "" : target.trim();
        if (tgt.isEmpty()) { emitJsLine("ERR|目标为空"); return -1; }
        /* 仅允许 IP/域名字符；后续以参数数组启动进程，不经过 shell。 */
        if (!tgt.matches("[0-9a-zA-Z.\\-:]+")) { emitJsLine("ERR|目标格式非法"); return -1; }
        final String requestedTarget = tgt;
        String targetIp;
        Future<String> future = dnsExecutor.submit(new Callable<String>() {
            @Override public String call() throws Exception {
                return InetAddress.getByName(requestedTarget).getHostAddress();
            }
        });
        dnsFuture = future;
        try {
            targetIp = future.get(10, TimeUnit.SECONDS);
            emitJsLine("INFO|目标 " + tgt + " → " + targetIp);
        } catch (TimeoutException e) {
            future.cancel(true);
            emitJsLine("ERR|DNS 解析超时（10 秒）");
            return -1;
        } catch (CancellationException e) {
            return -2;
        } catch (Exception e) {
            if (diagCanceled) return -2;
            emitJsLine("ERR|无法解析目标：" + tgt);
            return -1;
        } finally {
            dnsFuture = null;
        }
        if (diagCanceled || destroyed) return -2;
        if ("trace".equals(mode)) return runTrace(targetIp);
        if ("pinginf".equals(mode)) return runPing(targetIp, 0);
        return runPing(targetIp, 4);
    }

    /** 取消 DNS、进程和读取线程；关闭流可主动解除 readLine() 阻塞。 */
    private void cancelDiag() {
        diagCanceled = true;
        Future<String> f = dnsFuture;
        if (f != null) f.cancel(true);
        Process p = diagProc;
        if (p != null) terminateProcess(p);
        Thread t = diagThread;
        if (t != null) t.interrupt();
    }

    private void terminateProcess(Process p) {
        try { p.destroy(); } catch (Exception ignored) {}
        try { p.getInputStream().close(); } catch (Exception ignored) {}
        try {
            if (p.isAlive()) p.destroyForcibly();
        } catch (Exception ignored) {}
    }

    /** 独立看门狗与读取线程并行，确保超时可关闭流并终止进程。 */
    private Process startProcess(ProcessBuilder builder, long timeoutSeconds) throws IOException {
        if (diagCanceled || destroyed) return null;
        diagTimedOut = false;
        final Process p = builder.redirectErrorStream(true).start();
        diagProc = p;
        if (diagCanceled || destroyed) {
            terminateProcess(p);
            return null;
        }
        Thread watchdog = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (!p.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
                        diagTimedOut = true;
                        terminateProcess(p);
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }, "IPCalcDuo-Timeout");
        watchdog.setDaemon(true);
        watchdog.start();
        return p;
    }

    private int finishProcess(Process p) throws InterruptedException {
        if (diagCanceled || destroyed) terminateProcess(p);
        if (!p.waitFor(3, TimeUnit.SECONDS)) {
            terminateProcess(p);
            p.waitFor(3, TimeUnit.SECONDS);
        }
        if (diagCanceled || destroyed) return -2;
        if (diagTimedOut || p.isAlive()) return -9;
        return p.exitValue();
    }

    /** 普通 ping：count>0 固定 30 秒上限；count=0 无限，2 小时兜底上限。 */
    private int runPing(String ip, int count) throws Exception {
        ProcessBuilder builder = count > 0
                ? new ProcessBuilder("/system/bin/ping", "-c", String.valueOf(count), "-W", "1", ip)
                : new ProcessBuilder("/system/bin/ping", "-W", "1", ip);
        Process p = startProcess(builder, count > 0 ? 30 : 7200);
        if (p == null) return -2;
        try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (diagCanceled || destroyed) {
                    terminateProcess(p);
                    break;
                }
                if (!line.trim().isEmpty()) emitJsLine("LINE|" + line);
            }
        } catch (IOException e) {
            if (diagCanceled || destroyed) return -2;
            if (diagTimedOut) return -9;
            throw e;
        }
        return finishProcess(p);
    }

    /** 逐跳 traceroute：用 ping -t TTL 拼装（每跳最多 2 次探测，每次 8 秒上限）。 */
    private int runTrace(String targetIp) throws Exception {
        emitJsLine("TBEGIN|");
        for (int ttl = 1; ttl <= 30; ttl++) {
            if (diagCanceled || destroyed) { emitJsLine("TCANCEL|"); return -2; }
            String hopIp = null, rtt = "";
            boolean reached = false;
            for (int attempt = 0; attempt < 2 && hopIp == null; attempt++) {
                Process p = startProcess(new ProcessBuilder(
                        "/system/bin/ping", "-c", "1", "-W", "2", "-t", String.valueOf(ttl), targetIp), 8);
                if (p == null) { emitJsLine("TCANCEL|"); return -2; }
                StringBuilder sb = new StringBuilder();
                try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        if (diagCanceled || destroyed) {
                            terminateProcess(p);
                            break;
                        }
                        sb.append(line).append('\n');
                    }
                } catch (IOException e) {
                    if (!(diagCanceled || destroyed || diagTimedOut)) throw e;
                }
                finishProcess(p);
                if (diagCanceled || destroyed) { emitJsLine("TCANCEL|"); return -2; }
                String out = sb.toString();
                Matcher rm = P_REPLY.matcher(out);
                Matcher fm = P_FROM.matcher(out);
                if (rm.find()) {
                    hopIp = rm.group(1);
                    rtt = rm.group(2);
                    reached = hopIp.equals(targetIp);
                } else if (fm.find()) {
                    hopIp = fm.group(1);
                    Matcher tm = P_TIME.matcher(out);
                    if (tm.find()) rtt = tm.group(1);
                }
            }
            if (hopIp == null) {
                emitJsLine("JUMP|" + ttl + "|*|");
            } else {
                emitJsLine("JUMP|" + ttl + "|" + hopIp + "|" + rtt + "|" + (reached ? "1" : "0"));
                if (reached) break;
            }
        }
        emitJsLine("TEND|");
        return 0;
    }

    /** 把一行输出回传 WebView（JSON 安全转义） */
    private void emitJsLine(String line) {
        if (destroyed) return;
        final String js = "diagLine(" + JSONObject.quote(line) + ");";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                WebView w = webView;
                if (!destroyed && w != null) w.evaluateJavascript(js, null);
            }
        });
    }

    private void emitJsDone(final int code) {
        if (destroyed) return;
        final String js = "diagDone(" + code + ");";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                WebView w = webView;
                if (!destroyed && w != null) w.evaluateJavascript(js, null);
            }
        });
    }

    private void emitGeoDataInfo() {
        if (destroyed || geoUpdateManager == null) return;
        final String js = "geoUpdateInfo(" + geoUpdateManager.getDataInfoJson() + ");";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                WebView w = webView;
                if (!destroyed && w != null) w.evaluateJavascript(js, null);
            }
        });
    }

    private void emitGeoUpdateResult(boolean updated, String version, String message) {
        if (destroyed) return;
        final String js = "geoUpdateResult(" + updated + "," + JSONObject.quote(version) + ","
                + JSONObject.quote(message) + ");";
        runOnUiThread(new Runnable() {
            @Override public void run() {
                WebView w = webView;
                if (!destroyed && w != null) w.evaluateJavascript(js, null);
            }
        });
    }
}
