package io.github.magicglasschan.ipcalcduo;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/** Downloads hash-verified GeoLite packs; a new generation activates only at process startup. */
final class GeoUpdateManager {
    interface Callback { void onResult(boolean updated, String version, String message); }

    private static final String MANIFEST_URL =
            "https://github.com/MagicGlassChan/ipcalcduo.GeoLite.mmdb/releases/download/data-latest/manifest.json";
    private static final String PACKAGE_URL_PREFIX =
            "https://github.com/MagicGlassChan/ipcalcduo.GeoLite.mmdb/releases/download/data-latest/";
    private static final Set<String> ALLOWED_HOSTS = new HashSet<>(Arrays.asList(
            "github.com", "release-assets.githubusercontent.com", "objects.githubusercontent.com"
    ));
    private static final long AUTO_INTERVAL_MS = 24L * 60L * 60L * 1000L;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final int MAX_PACKAGE_BYTES = 16 * 1024 * 1024;
    private static final int MAX_FILE_BYTES = 8 * 1024 * 1024;
    private static final long DOWNLOAD_DEADLINE_MS = 120000L;
    private static final Object UPDATE_LOCK = new Object();
    private static final List<String> GEO_FILES = Arrays.asList(
            "geo/country.bin", "geo/cn.bin", "geo/asn.bin", "geo/asnorg.bin",
            "geo/dict-country.txt", "geo/dict-cnregion.txt", "geo/dict-cncity.txt", "geo/dict-org.txt"
    );

    private final Context app;
    private final SharedPreferences prefs;
    private final Callback callback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Object connectionLock = new Object();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(new ThreadFactory() {
        @Override public Thread newThread(Runnable r) {
            Thread t = new Thread(r, "IPCalcDuo-GeoUpdate");
            t.setDaemon(true);
            return t;
        }
    });
    private volatile boolean closed;
    private volatile boolean running;
    private HttpURLConnection activeConnection;

    GeoUpdateManager(Context context, Callback callback) {
        this.app = context.getApplicationContext();
        this.prefs = app.getSharedPreferences("geodata", Context.MODE_PRIVATE);
        this.callback = callback;
    }

    synchronized void maybeAutoUpdate() {
        if (closed || running) return;
        if (System.currentTimeMillis() - prefs.getLong("lastCheck", 0L) >= AUTO_INTERVAL_MS) startUpdate();
    }

    synchronized void checkNow() {
        if (!closed && !running) startUpdate();
    }

    private void startUpdate() {
        running = true;
        try {
            executor.execute(new Runnable() {
                @Override public void run() {
                    UpdateResult result;
                    try {
                        synchronized (UPDATE_LOCK) {
                            if (closed) return;
                            prefs.edit().putLong("lastCheck", System.currentTimeMillis()).apply();
                            result = performUpdate();
                        }
                    } catch (Exception e) {
                        if (closed) return;
                        result = new UpdateResult(false, currentVersion(),
                                "更新失败，继续使用离线数据：" + safeMessage(e));
                    } finally {
                        running = false;
                    }
                    if (!closed) postResult(result);
                }
            });
        } catch (RuntimeException e) {
            running = false;
            if (!closed) throw e;
        }
    }

    private void postResult(final UpdateResult result) {
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (!closed) callback.onResult(result.updated, result.version, result.message);
            }
        });
    }

    private UpdateResult performUpdate() throws Exception {
        String manifestText = new String(downloadBytes(MANIFEST_URL, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8);
        JSONObject remote = validateManifest(new JSONObject(manifestText));
        String remoteVersion = remote.getString("version");
        JSONObject active = readActiveManifest();
        if (active == null) active = readBundledManifest();
        if (active != null) {
            if (remoteVersion.equals(active.optString("version"))) {
                return new UpdateResult(false, remoteVersion, "GeoLite 已是最新");
            }
            if (latestEpoch(remote) < latestEpoch(active)) throw new IOException("拒绝回退到较旧的数据版本");
        }
        JSONObject pkg = remote.getJSONObject("package");
        File zipFile = new File(app.getCacheDir(), "geodata-download.zip");
        try {
            downloadFile(pkg.getString("url"), zipFile, pkg.getInt("size"), pkg.getString("sha256"));
            if (closed) return new UpdateResult(false, currentVersion(), "更新已取消");
            installPending(remote, manifestText, zipFile);
        } finally {
            zipFile.delete();
        }
        return new UpdateResult(true, remoteVersion, "GeoLite 数据包已下载，下次启动生效");
    }

    private HttpURLConnection openConnection(String startUrl) throws IOException {
        URL url = new URL(startUrl);
        for (int redirects = 0; redirects <= 5; redirects++) {
            if (closed) throw new IOException("应用正在退出");
            if (!"https".equalsIgnoreCase(url.getProtocol()) || !ALLOWED_HOSTS.contains(url.getHost())) {
                throw new IOException("下载地址或重定向主机不受信任");
            }
            HttpURLConnection connection = (HttpURLConnection) url.openConnection();
            synchronized (connectionLock) {
                if (closed) {
                    connection.disconnect();
                    throw new IOException("应用正在退出");
                }
                activeConnection = connection;
            }
            try {
                connection.setConnectTimeout(15000);
                connection.setReadTimeout(30000);
                connection.setInstanceFollowRedirects(false);
                connection.setRequestProperty("User-Agent", "IPCalcDuo/1.9");
                connection.setRequestProperty("Accept", "application/json, application/zip, application/octet-stream");
                int status = connection.getResponseCode();
                if (status == 200) return connection;
                if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                    String location = connection.getHeaderField("Location");
                    if (location == null) throw new IOException("重定向缺少 Location");
                    URL next = new URL(url, location);
                    clearConnection(connection);
                    url = next;
                    continue;
                }
                throw new IOException("HTTP " + status);
            } catch (IOException e) {
                clearConnection(connection);
                throw e;
            }
        }
        throw new IOException("重定向次数过多");
    }

    private void clearConnection(HttpURLConnection connection) {
        synchronized (connectionLock) {
            if (activeConnection == connection) activeConnection = null;
        }
        connection.disconnect();
    }

    private byte[] downloadBytes(String url, int limit) throws IOException {
        long deadline = System.currentTimeMillis() + 60000L;
        HttpURLConnection connection = openConnection(url);
        try (InputStream input = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0, n;
            while ((n = input.read(buffer)) >= 0) {
                if (System.currentTimeMillis() > deadline) throw new IOException("下载总超时");
                total += n;
                if (total > limit) throw new IOException("清单超过大小限制");
                out.write(buffer, 0, n);
            }
            return out.toByteArray();
        } finally {
            clearConnection(connection);
        }
    }

    private void downloadFile(String url, File target, int expectedSize, String expectedHash) throws Exception {
        long deadline = System.currentTimeMillis() + DOWNLOAD_DEADLINE_MS;
        HttpURLConnection connection = openConnection(url);
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int total = 0;
        try (InputStream input = connection.getInputStream(); FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = input.read(buffer)) >= 0) {
                if (closed) throw new IOException("应用正在退出");
                if (System.currentTimeMillis() > deadline) throw new IOException("下载总超时");
                total += n;
                if (total > MAX_PACKAGE_BYTES) throw new IOException("数据包超过大小限制");
                output.write(buffer, 0, n);
                digest.update(buffer, 0, n);
            }
        } finally {
            clearConnection(connection);
        }
        if (total != expectedSize || !hex(digest.digest()).equals(expectedHash)) {
            throw new IOException("数据包大小或 SHA-256 校验失败");
        }
    }

    private static JSONObject validateManifest(JSONObject manifest) throws Exception {
        if (manifest.getInt("schemaVersion") != 1) throw new IOException("不支持的数据格式版本");
        if (!manifest.getString("version").matches("[0-9A-Za-z._-]{1,64}")) throw new IOException("数据版本格式无效");
        JSONObject pkg = manifest.getJSONObject("package");
        String url = pkg.getString("url");
        if (!url.startsWith(PACKAGE_URL_PREFIX)) throw new IOException("数据包下载地址不受信任");
        if (!pkg.getString("file").equals(url.substring(PACKAGE_URL_PREFIX.length()))
                || !pkg.getString("file").matches("data-[0-9A-Za-z._-]+\\.zip")) {
            throw new IOException("数据包文件名或地址无效");
        }
        if (pkg.getInt("size") <= 0 || pkg.getInt("size") > MAX_PACKAGE_BYTES
                || !pkg.getString("sha256").matches("[0-9a-f]{64}")) throw new IOException("数据包大小或哈希无效");
        JSONArray files = manifest.getJSONArray("files");
        Set<String> seen = new HashSet<>();
        if (files.length() != GEO_FILES.size()) throw new IOException("数据文件数量不完整");
        for (int i = 0; i < files.length(); i++) {
            JSONObject file = files.getJSONObject(i);
            String path = file.getString("path");
            if (!GEO_FILES.contains(path) || !seen.add(path)) throw new IOException("未知或重复的数据文件");
            if (file.getInt("size") <= 0 || file.getInt("size") > MAX_FILE_BYTES
                    || !file.getString("sha256").matches("[0-9a-f]{64}")) throw new IOException("文件大小或哈希无效");
        }
        if (!seen.equals(new HashSet<>(GEO_FILES)) || latestEpoch(manifest) <= 0L) {
            throw new IOException("文件清单或上游构建时间不完整");
        }
        return manifest;
    }

    private void installPending(JSONObject manifest, String manifestText, File zipFile) throws Exception {
        File root = new File(app.getFilesDir(), "geodata");
        File staging = new File(root, "pending-staging");
        File pending = new File(root, "pending");
        deleteRecursively(staging);
        if (!staging.mkdirs()) throw new IOException("无法创建待更新目录");
        try {
            extractZip(manifest, zipFile, staging);
            writeText(new File(staging, "manifest.json"), manifestText);
            if (!validateGeneration(staging)) throw new IOException("待更新数据完整性验证失败");
            deleteRecursively(pending);
            if (!staging.renameTo(pending)) throw new IOException("无法保存待更新数据");
        } finally {
            if (staging.exists()) deleteRecursively(staging);
        }
    }

    private static void extractZip(JSONObject manifest, File zipFile, File staging) throws Exception {
        Set<String> seen = new HashSet<>();
        try (ZipInputStream zip = new ZipInputStream(new FileInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                String path = entry.getName();
                if (!GEO_FILES.contains(path) || !seen.add(path) || entry.isDirectory()) {
                    throw new IOException("非法、未知或重复 ZIP 条目");
                }
                JSONObject item = findFileSpec(manifest, path);
                int size = item.getInt("size");
                if (entry.getSize() >= 0 && entry.getSize() != size) throw new IOException("ZIP 条目大小不符");
                File target = new File(staging, path.substring(4));
                String actual = copyEntry(zip, target, size);
                if (!actual.equals(item.getString("sha256"))) throw new IOException("逐文件校验失败：" + path);
                zip.closeEntry();
            }
        }
        if (!seen.equals(new HashSet<>(GEO_FILES))) throw new IOException("ZIP 文件清单不完整");
    }

    private static JSONObject findFileSpec(JSONObject manifest, String path) throws Exception {
        JSONArray files = manifest.getJSONArray("files");
        for (int i = 0; i < files.length(); i++) {
            JSONObject item = files.getJSONObject(i);
            if (path.equals(item.getString("path"))) return item;
        }
        throw new IOException("缺少文件清单：" + path);
    }

    private static String copyEntry(InputStream input, File target, int expectedSize) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        int total = 0;
        try (FileOutputStream output = new FileOutputStream(target)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = input.read(buffer)) >= 0) {
                total += n;
                if (total > expectedSize || total > MAX_FILE_BYTES) throw new IOException("解压文件超过大小限制");
                output.write(buffer, 0, n);
                digest.update(buffer, 0, n);
            }
        }
        if (total != expectedSize) throw new IOException("解压文件大小不符");
        return hex(digest.digest());
    }

    private static boolean validateGeneration(File directory) {
        if (!hasAllFiles(directory)) return false;
        try {
            JSONObject manifest = validateManifest(new JSONObject(readText(new File(directory, "manifest.json"))));
            JSONArray files = manifest.getJSONArray("files");
            for (int i = 0; i < files.length(); i++) {
                JSONObject item = files.getJSONObject(i);
                File file = new File(directory, item.getString("path").substring(4));
                if (file.length() != item.getInt("size") || !sha256File(file).equals(item.getString("sha256"))) {
                    return false;
                }
            }
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private static String sha256File(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream input = new FileInputStream(file)) {
            byte[] buffer = new byte[16384];
            int n;
            while ((n = input.read(buffer)) >= 0) digest.update(buffer, 0, n);
        }
        return hex(digest.digest());
    }

    private static void writeText(File file, String text) throws IOException {
        try (FileOutputStream output = new FileOutputStream(file)) {
            output.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    /** Called from Application.onCreate, before any WebView reader exists. */
    static void activatePending(Context context) {
        synchronized (UPDATE_LOCK) {
            File root = new File(context.getFilesDir(), "geodata");
            File pending = new File(root, "pending");
            File current = new File(root, "current");
            File previous = new File(root, "previous");
            File staging = new File(root, "pending-staging");
            try {
                deleteRecursively(staging);
                if (pending.exists()) {
                    if (!validateGeneration(pending)) {
                        deleteRecursively(pending);
                    } else {
                        deleteRecursively(previous);
                        boolean hasPrevious = validateGeneration(current);
                        if (current.exists() && !hasPrevious) deleteRecursively(current);
                        if (hasPrevious && !current.renameTo(previous)) throw new IOException("无法备份现有数据");
                        if (!pending.renameTo(current)) {
                            if (hasPrevious && !previous.renameTo(current)) {
                                Log.w("IPCalcDuo", "GeoLite rollback failed; bundled data remains available");
                            }
                            throw new IOException("无法启用待更新数据");
                        }
                        deleteRecursively(previous);
                    }
                }
                if (!validateGeneration(current)) {
                    deleteRecursively(current);
                    if (validateGeneration(previous) && !previous.renameTo(current)) {
                        Log.w("IPCalcDuo", "GeoLite previous-generation recovery failed; using bundled data");
                    }
                }
            } catch (Exception e) {
                Log.w("IPCalcDuo", "GeoLite activation failed; using bundled data", e);
            }
        }
    }

    private static long latestEpoch(JSONObject manifest) {
        JSONObject sources = manifest.optJSONObject("sources");
        if (sources == null) return 0L;
        JSONObject city = sources.optJSONObject("city");
        JSONObject asn = sources.optJSONObject("asn");
        return Math.max(city == null ? 0L : city.optLong("buildEpoch"), asn == null ? 0L : asn.optLong("buildEpoch"));
    }

    private String safeMessage(Exception e) {
        String text = e.getMessage();
        return text == null || text.trim().isEmpty() ? e.getClass().getSimpleName() : text;
    }

    private String currentVersion() {
        JSONObject manifest = readActiveManifest();
        if (manifest == null) manifest = readBundledManifest();
        return manifest == null ? "unknown" : manifest.optString("version", "unknown");
    }

    String getDataInfoJson() {
        JSONObject active = readActiveManifest();
        boolean updated = active != null;
        if (active == null) active = readBundledManifest();
        JSONObject out = new JSONObject();
        try {
            out.put("updated", updated);
            out.put("version", active == null ? "unknown" : active.optString("version", "unknown"));
            JSONObject sources = active == null ? null : active.optJSONObject("sources");
            JSONObject city = sources == null ? null : sources.optJSONObject("city");
            JSONObject asn = sources == null ? null : sources.optJSONObject("asn");
            out.put("cityBuild", city == null ? "" : city.optString("buildUtc", ""));
            out.put("asnBuild", asn == null ? "" : asn.optString("buildUtc", ""));
        } catch (Exception ignored) {}
        return out.toString();
    }

    File resolveGeoFile(String assetName) {
        if (!GEO_FILES.contains(assetName) && !"geo/manifest.json".equals(assetName)) return null;
        File current = new File(app.getFilesDir(), "geodata/current");
        if (!hasAllFiles(current)) return null;
        String child = "geo/manifest.json".equals(assetName) ? "manifest.json" : assetName.substring(4);
        File file = new File(current, child);
        return file.isFile() ? file : null;
    }

    private static boolean hasAllFiles(File directory) {
        if (!new File(directory, "manifest.json").isFile()) return false;
        for (String path : GEO_FILES) if (!new File(directory, path.substring(4)).isFile()) return false;
        return true;
    }

    private JSONObject readActiveManifest() {
        File current = new File(app.getFilesDir(), "geodata/current");
        if (!hasAllFiles(current)) return null;
        try { return new JSONObject(readText(new File(current, "manifest.json"))); }
        catch (Exception e) { return null; }
    }

    private JSONObject readBundledManifest() {
        try (InputStream input = app.getAssets().open("geo/manifest.json")) {
            return new JSONObject(new String(readAll(input, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8));
        } catch (Exception e) { return null; }
    }

    private static String readText(File file) throws IOException {
        try (InputStream input = new FileInputStream(file)) {
            return new String(readAll(input, MAX_MANIFEST_BYTES), StandardCharsets.UTF_8);
        }
    }

    private static byte[] readAll(InputStream input, int limit) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0, n;
        while ((n = input.read(buffer)) >= 0) {
            total += n;
            if (total > limit) throw new IOException("文件超过大小限制");
            out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static String hex(byte[] digest) {
        StringBuilder out = new StringBuilder(64);
        for (byte b : digest) out.append(String.format("%02x", b & 0xff));
        return out.toString();
    }

    private static void deleteRecursively(File file) {
        if (!file.exists()) return;
        File[] children = file.listFiles();
        if (children != null) for (File child : children) deleteRecursively(child);
        file.delete();
    }

    void close() {
        closed = true;
        executor.shutdownNow();
        synchronized (connectionLock) {
            if (activeConnection != null) activeConnection.disconnect();
        }
    }

    private static final class UpdateResult {
        final boolean updated;
        final String version;
        final String message;
        UpdateResult(boolean updated, String version, String message) {
            this.updated = updated;
            this.version = version;
            this.message = message;
        }
    }
}
