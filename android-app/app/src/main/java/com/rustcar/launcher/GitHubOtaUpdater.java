package com.rustcar.launcher;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.Uri;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Self-contained GitHub Releases OTA updater for DriveOS Launcher (Android 7.1 -> 16).
 *
 * Server endpoint:
 *   https://github.com/aos2458/launcher-driver-os/releases/latest/download/ota.json
 *   (Zero GitHub REST API rate-limit issues, atomic with GitHub Release APK assets.)
 *
 * Security controls:
 *   - Strict HTTPS only; manual redirects verified against GitHub host allowlist
 *   - Hard response size caps (64 KB manifest, 64 MB APK)
 *   - Monotonic versionCode check (anti-downgrade) + minSdk check
 *   - Mandatory byte-for-byte SHA-256 verification before atomic file promotion & install
 */
public final class GitHubOtaUpdater {

    public static final int STATUS_IDLE = 0;
    public static final int STATUS_CHECKING = 1;
    public static final int STATUS_UP_TO_DATE = 2;
    public static final int STATUS_AVAILABLE = 3;
    public static final int STATUS_DOWNLOADING = 4;
    public static final int STATUS_READY_TO_INSTALL = 5;
    public static final int STATUS_ERROR = 6;

    public static final String MANIFEST_URL =
            "https://github.com/aos2458/launcher-driver-os/releases/latest/download/ota.json";
    private static final String SECTION_KEY = EditionConfig.OTA_SECTION_KEY;
    private static final String PREFS_NAME = "driveos_ota_prefs";
    private static final String KEY_LAST_CHECK_MS = "ota_last_check_ms";
    private static final String KEY_VERIFIED_CODE = "ota_verified_code";
    private static final String KEY_VERIFIED_VER = "ota_verified_ver";
    private static final String KEY_VERIFIED_SHA = "ota_verified_sha";
    private static final String KEY_AVAILABLE_CODE = "ota_available_code";
    private static final String KEY_AVAILABLE_VER = "ota_available_ver";
    private static final String KEY_AVAILABLE_MSG = "ota_available_msg";

    private static final long MIN_AUTO_PROBE_GAP_MS = 12_000L;
    private static final int MAX_REDIRECTS = 5;
    private static final int MAX_MANIFEST_BYTES = 64 * 1024;
    private static final long MAX_APK_BYTES = 64L * 1024L * 1024L;
    private static final int HEAD_TIMEOUT_MS = 10_000;
    private static final int CONNECT_TIMEOUT_MS = 12_000;
    private static final int READ_TIMEOUT_MS = 20_000;

    public interface Listener {
        void onOtaStateChanged(int status, int progress, String currentVersion, String latestVersion, String message);
    }

    private static final class ReleaseInfo {
        final int versionCode;
        final String versionName;
        final int minSdk;
        final String apkUrl;
        final String sha256;
        final long sizeBytes;
        final String changelog;

        ReleaseInfo(int versionCode, String versionName, int minSdk,
                    String apkUrl, String sha256, long sizeBytes, String changelog) {
            this.versionCode = versionCode;
            this.versionName = versionName;
            this.minSdk = minSdk;
            this.apkUrl = apkUrl;
            this.sha256 = sha256;
            this.sizeBytes = sizeBytes;
            this.changelog = changelog;
        }
    }

    private final Context appCtx;
    private final Listener listener;
    private final ExecutorService netExec = Executors.newSingleThreadExecutor();
    private final int currentVersionCode;
    private final String currentVersionDisplay;

    private volatile boolean destroyed = false;
    private volatile int status = STATUS_IDLE;
    private volatile int progress = 0;
    private volatile String latestVersion = "";
    private volatile String statusMessage = "GitHub OTA · Tap to check";
    private volatile ReleaseInfo availableRelease = null;
    private volatile boolean pendingInstallAfterPermission = false;
    private volatile boolean checkedInThisProcess = false;
    private volatile long lastProbeElapsedMs = 0L;
    private volatile String lastCheckedRedirectUrl = "";
    private volatile HttpURLConnection activeConn = null;

    public GitHubOtaUpdater(Context context, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.listener = listener;
        int code = 1;
        String verName = "1.3.H16";
        try {
            PackageInfo pi = appCtx.getPackageManager().getPackageInfo(appCtx.getPackageName(), 0);
            if (pi != null) {
                code = readVersionCode(pi);
                if (pi.versionName != null && !pi.versionName.trim().isEmpty()) {
                    verName = formatShortVersion(pi.versionName);
                }
            }
        } catch (Throwable ignored) {}
        this.currentVersionCode = code;
        this.currentVersionDisplay = verName;
        cleanupOrRestoreCachedApk();
    }

    public String getCurrentVersionDisplay() {
        return currentVersionDisplay;
    }

    public void pushCurrentState() {
        notifyListener();
    }

    public boolean isUpdateAlreadyDetected() {
        return status == STATUS_READY_TO_INSTALL
                || (status == STATUS_AVAILABLE && availableRelease != null);
    }

    public void checkQuietlyIfDue() {
        checkQuietlyIfDue(false);
    }

    public void checkQuietlyIfDue(boolean bypassGap) {
        if (destroyed || status == STATUS_CHECKING || status == STATUS_DOWNLOADING
                || isUpdateAlreadyDetected()) {
            return;
        }
        if (!isNetworkConnected()) return;
        long nowElapsed = SystemClock.elapsedRealtime();
        if (!bypassGap && lastProbeElapsedMs > 0L && (nowElapsed - lastProbeElapsedMs) < MIN_AUTO_PROBE_GAP_MS) {
            return;
        }
        lastProbeElapsedMs = nowElapsed;
        checkQuietlyViaHeadProbeAsync();
    }

    public void onUserTrigger(Activity activity) {
        if (destroyed) return;
        if (status == STATUS_CHECKING || status == STATUS_DOWNLOADING) {
            return;
        }
        if (status == STATUS_READY_TO_INSTALL && isCachedApkValid()) {
            launchInstaller(activity);
            return;
        }
        if (status == STATUS_AVAILABLE) {
            if (availableRelease != null) {
                downloadAndVerifyAsync(activity, availableRelease);
                return;
            }
            // Restored persisted AVAILABLE indicator before live manifest fetch -> fetch fresh manifest now
            lastCheckedRedirectUrl = "";
            checkForUpdatesAsync(true);
            return;
        }
        lastCheckedRedirectUrl = "";
        checkForUpdatesAsync(true);
    }

    public void onActivityResumed(Activity activity) {
        if (destroyed || activity == null || !pendingInstallAfterPermission) return;
        pendingInstallAfterPermission = false;
        if (status == STATUS_READY_TO_INSTALL && isCachedApkValid() && canInstallPackages()) {
            launchInstaller(activity);
        }
    }

    public void destroy() {
        destroyed = true;
        HttpURLConnection conn = activeConn;
        activeConn = null;
        if (conn != null) {
            try { conn.disconnect(); } catch (Throwable ignored) {}
        }
        netExec.shutdownNow();
    }

    /**
     * Ultra-low-resource automatic update check (~350 bytes total, ZERO response body):
     * Sends a single no-redirect HTTPS HEAD probe to GitHub's /releases/latest/download/ota.json.
     * GitHub returns HTTP 302 with Location: .../releases/download/<tag>/ota.json.
     * - Same release tag as our last successful check -> STOP immediately (0 JSON bytes, < 0.01% CPU).
     * - New release tag (or first probe in this process) -> fetch ota.json directly from Location!
     */
    private void checkQuietlyViaHeadProbeAsync() {
        netExec.execute(() -> {
            if (destroyed || status == STATUS_CHECKING || status == STATUS_DOWNLOADING
                    || isUpdateAlreadyDetected()) {
                return;
            }
            if (!isNetworkConnected()) return;
            HttpURLConnection headConn = null;
            String resolvedTargetUrl = "";
            try {
                URL manifestUrl = validateAllowedGitHubUrl(MANIFEST_URL);
                headConn = (HttpURLConnection) manifestUrl.openConnection();
                activeConn = headConn;
                headConn.setRequestMethod("HEAD");
                headConn.setUseCaches(false);
                headConn.setInstanceFollowRedirects(false);
                headConn.setConnectTimeout(HEAD_TIMEOUT_MS);
                headConn.setReadTimeout(HEAD_TIMEOUT_MS);
                headConn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0");
                headConn.setRequestProperty("Pragma", "no-cache");
                headConn.setRequestProperty("User-Agent", EditionConfig.OTA_USER_AGENT);
                headConn.setRequestProperty("Accept", "application/json");
                int code = headConn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307
                        || code == 308) {
                    String loc = headConn.getHeaderField("Location");
                    if (loc != null && !loc.trim().isEmpty()) {
                        URL resolved = new URL(manifestUrl, loc.trim());
                        validateAllowedGitHubUrl(resolved.toString());
                        resolvedTargetUrl = resolved.toString();
                    }
                } else if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_BAD_METHOD) {
                    return;
                }
            } catch (Throwable ignored) {
                return;
            } finally {
                if (headConn != null) {
                    try { headConn.disconnect(); } catch (Throwable ignored) {}
                }
                if (activeConn == headConn) {
                    activeConn = null;
                }
            }

            if (destroyed) return;
            if (checkedInThisProcess
                    && !resolvedTargetUrl.isEmpty()
                    && resolvedTargetUrl.equals(lastCheckedRedirectUrl)) {
                return;
            }

            String fetchUrl = !resolvedTargetUrl.isEmpty() ? resolvedTargetUrl : MANIFEST_URL;
            fetchAndProcessManifestSync(fetchUrl, resolvedTargetUrl, false);
        });
    }

    private void checkForUpdatesAsync(final boolean userInitiated) {
        if (userInitiated) {
            setState(STATUS_CHECKING, 0, latestVersion, "Checking GitHub Releases...");
        }
        netExec.execute(() -> {
            if (destroyed) return;
            if (!isNetworkConnected()) {
                if (userInitiated) {
                    setState(STATUS_ERROR, 0, latestVersion, "No internet connection");
                }
                return;
            }
            fetchAndProcessManifestSync(MANIFEST_URL, "", userInitiated);
        });
    }

    private void fetchAndProcessManifestSync(String fetchUrl, String redirectTagUrl, boolean userInitiated) {
        try {
            byte[] raw = fetchBytesVerified(fetchUrl, MAX_MANIFEST_BYTES);
            String jsonStr = new String(raw, StandardCharsets.UTF_8);
            ReleaseInfo info = parseManifest(jsonStr, SECTION_KEY);
            checkedInThisProcess = true;
            if (redirectTagUrl != null && !redirectTagUrl.isEmpty()) {
                lastCheckedRedirectUrl = redirectTagUrl;
            }
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                    .edit()
                    .putLong(KEY_LAST_CHECK_MS, System.currentTimeMillis())
                    .apply();

            if (info == null) {
                if (userInitiated) {
                    setState(STATUS_ERROR, 0, "", "Invalid OTA manifest");
                }
                return;
            }
            String shortLatest = formatShortVersion(info.versionName);
            if (Build.VERSION.SDK_INT < info.minSdk) {
                clearPersistedAvailable();
                setState(STATUS_UP_TO_DATE, 0, shortLatest,
                        "v" + currentVersionDisplay + " · Requires Android API " + info.minSdk);
                return;
            }
            if (info.versionCode <= currentVersionCode) {
                availableRelease = null;
                clearCachedApk();
                clearPersistedAvailable();
                setState(STATUS_UP_TO_DATE, 0, shortLatest,
                        "v" + currentVersionDisplay + " · Up to date");
                return;
            }
            availableRelease = info;
            if (isCachedApkMatching(info.versionCode, info.sha256)) {
                clearPersistedAvailable();
                setState(STATUS_READY_TO_INSTALL, 100, shortLatest,
                        "v" + shortLatest + " ready · Tap to install");
            } else {
                String note = info.changelog.isEmpty()
                        ? ("v" + shortLatest + " available · Tap to download")
                        : ("v" + shortLatest + " · " + info.changelog);
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putInt(KEY_AVAILABLE_CODE, info.versionCode)
                        .putString(KEY_AVAILABLE_VER, shortLatest)
                        .putString(KEY_AVAILABLE_MSG, note)
                        .apply();
                setState(STATUS_AVAILABLE, 0, shortLatest, note);
            }
        } catch (Throwable e) {
            if (userInitiated) {
                setState(STATUS_ERROR, 0, latestVersion, "GitHub check failed · Tap to retry");
            }
        }
    }

    private void downloadAndVerifyAsync(final Activity activity, final ReleaseInfo info) {
        final String shortLatest = formatShortVersion(info.versionName);
        setState(STATUS_DOWNLOADING, 0, shortLatest, "Downloading v" + shortLatest + "...");
        netExec.execute(() -> {
            if (destroyed) return;
            File otaDir = new File(appCtx.getCacheDir(), "ota");
            if (!otaDir.exists() && !otaDir.mkdirs()) {
                setState(STATUS_ERROR, 0, shortLatest, "Cache storage unavailable");
                return;
            }
            File partFile = new File(otaDir, "update.apk.part");
            File finalFile = OtaApkProvider.getUpdateApkFile(appCtx);
            HttpURLConnection conn = null;
            InputStream in = null;
            FileOutputStream out = null;
            try {
                if (partFile.exists()) partFile.delete();
                conn = openGitHubHttpsConnection(info.apkUrl);
                activeConn = conn;
                long contentLen = conn.getContentLengthLong();
                if (contentLen <= 0L) contentLen = info.sizeBytes;
                if (contentLen > MAX_APK_BYTES) {
                    throw new IOException("APK exceeds safety size limit");
                }

                in = conn.getInputStream();
                out = new FileOutputStream(partFile);
                MessageDigest sha = MessageDigest.getInstance("SHA-256");
                byte[] buf = new byte[16 * 1024];
                long total = 0L;
                int lastPct = -1;
                int n;
                while ((n = in.read(buf)) != -1) {
                    if (destroyed) throw new IOException("Cancelled");
                    total += n;
                    if (total > MAX_APK_BYTES) {
                        throw new IOException("APK download exceeded limit");
                    }
                    out.write(buf, 0, n);
                    sha.update(buf, 0, n);
                    if (contentLen > 0L) {
                        int pct = (int) Math.min(99L, (total * 100L) / contentLen);
                        if (pct >= lastPct + 2 || lastPct < 0) {
                            lastPct = pct;
                            setState(STATUS_DOWNLOADING, pct, shortLatest,
                                    "Downloading v" + shortLatest + " · " + pct + "%");
                        }
                    }
                }
                out.flush();
                out.close();
                out = null;
                in.close();
                in = null;

                if (info.sizeBytes > 0L && total != info.sizeBytes) {
                    throw new IOException("APK size mismatch");
                }
                String actualSha = bytesToHex(sha.digest());
                if (!actualSha.equalsIgnoreCase(info.sha256)) {
                    throw new IOException("SHA-256 verification failed");
                }

                if (finalFile.exists() && !finalFile.delete()) {
                    throw new IOException("Cannot replace cached APK");
                }
                if (!partFile.renameTo(finalFile)) {
                    throw new IOException("Failed to finalize OTA APK");
                }
                appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .edit()
                        .putInt(KEY_VERIFIED_CODE, info.versionCode)
                        .putString(KEY_VERIFIED_VER, shortLatest)
                        .putString(KEY_VERIFIED_SHA, actualSha)
                        .apply();

                setState(STATUS_READY_TO_INSTALL, 100, shortLatest,
                        "Verified SHA-256 · Opening installer...");
                launchInstaller(activity);
            } catch (Throwable e) {
                if (partFile.exists()) partFile.delete();
                if (!destroyed) {
                    String err = (e.getMessage() != null && e.getMessage().contains("SHA-256"))
                            ? "Checksum mismatch · Tap to retry"
                            : "Download failed · Tap to retry";
                    setState(STATUS_ERROR, 0, shortLatest, err);
                }
            } finally {
                if (out != null) {
                    try { out.close(); } catch (Throwable ignored) {}
                }
                if (in != null) {
                    try { in.close(); } catch (Throwable ignored) {}
                }
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
                if (activeConn == conn) {
                    activeConn = null;
                }
            }
        });
    }

    private void launchInstaller(Activity activity) {
        if (!isCachedApkValid()) {
            setState(STATUS_ERROR, 0, latestVersion, "APK missing · Tap to re-download");
            return;
        }
        if (!canInstallPackages()) {
            pendingInstallAfterPermission = true;
            setState(STATUS_READY_TO_INSTALL, 100, latestVersion,
                    "Allow 'Install unknown apps' to update");
            if (Build.VERSION.SDK_INT >= 26) {
                try {
                    Intent permIntent = new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + appCtx.getPackageName()));
                    permIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    (activity != null ? activity : appCtx).startActivity(permIntent);
                } catch (Throwable ignored) {}
            }
            return;
        }
        try {
            Uri apkUri = OtaApkProvider.getUpdateApkUri();
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(apkUri, OtaApkProvider.APK_MIME);
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            install.putExtra(Intent.EXTRA_NOT_UNKNOWN_SOURCE, true);
            install.putExtra(Intent.EXTRA_RETURN_RESULT, false);
            (activity != null ? activity : appCtx).startActivity(install);
            setState(STATUS_READY_TO_INSTALL, 100, latestVersion,
                    "v" + latestVersion + " ready · Tap to install");
        } catch (Throwable e) {
            setState(STATUS_ERROR, 0, latestVersion, "Installer launch failed");
        }
    }

    private boolean canInstallPackages() {
        if (Build.VERSION.SDK_INT < 26) return true;
        try {
            return appCtx.getPackageManager().canRequestPackageInstalls();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void cleanupOrRestoreCachedApk() {
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int cachedCode = prefs.getInt(KEY_VERIFIED_CODE, 0);
        String cachedVer = prefs.getString(KEY_VERIFIED_VER, "");
        File apk = OtaApkProvider.getUpdateApkFile(appCtx);
        if (cachedCode > currentVersionCode && apk.isFile()) {
            if (cachedVer != null && !cachedVer.isEmpty()) {
                latestVersion = cachedVer;
                status = STATUS_READY_TO_INSTALL;
                progress = 100;
                statusMessage = "v" + cachedVer + " ready · Tap to install";
                return;
            }
        } else {
            clearCachedApk();
        }
        // Restore pending AVAILABLE update indicator across restarts until installed or superseded
        int availCode = prefs.getInt(KEY_AVAILABLE_CODE, 0);
        String availVer = prefs.getString(KEY_AVAILABLE_VER, "");
        String availMsg = prefs.getString(KEY_AVAILABLE_MSG, "");
        if (availCode > currentVersionCode && availVer != null && !availVer.isEmpty()) {
            latestVersion = availVer;
            status = STATUS_AVAILABLE;
            progress = 0;
            statusMessage = (availMsg != null && !availMsg.isEmpty())
                    ? availMsg
                    : ("v" + availVer + " available · Tap to download");
        } else if (availCode > 0) {
            clearPersistedAvailable();
        }
    }

    private void clearPersistedAvailable() {
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_AVAILABLE_CODE)
                .remove(KEY_AVAILABLE_VER)
                .remove(KEY_AVAILABLE_MSG)
                .apply();
    }

    private boolean isCachedApkValid() {
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int cachedCode = prefs.getInt(KEY_VERIFIED_CODE, 0);
        File apk = OtaApkProvider.getUpdateApkFile(appCtx);
        return cachedCode > currentVersionCode && apk.isFile() && apk.length() > 10_000L;
    }

    private boolean isCachedApkMatching(int targetCode, String targetSha) {
        SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
        int cachedCode = prefs.getInt(KEY_VERIFIED_CODE, 0);
        String cachedSha = prefs.getString(KEY_VERIFIED_SHA, "");
        File apk = OtaApkProvider.getUpdateApkFile(appCtx);
        return cachedCode == targetCode
                && targetSha.equalsIgnoreCase(cachedSha)
                && apk.isFile()
                && apk.length() > 10_000L;
    }

    private void clearCachedApk() {
        try {
            File apk = OtaApkProvider.getUpdateApkFile(appCtx);
            if (apk.exists()) apk.delete();
            File part = new File(new File(appCtx.getCacheDir(), "ota"), "update.apk.part");
            if (part.exists()) part.delete();
        } catch (Throwable ignored) {}
        appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .remove(KEY_VERIFIED_CODE)
                .remove(KEY_VERIFIED_VER)
                .remove(KEY_VERIFIED_SHA)
                .apply();
    }

    private void setState(int st, int prog, String latest, String msg) {
        this.status = st;
        this.progress = Math.max(0, Math.min(100, prog));
        this.latestVersion = (latest == null) ? "" : latest;
        this.statusMessage = (msg == null) ? "" : msg;
        notifyListener();
    }

    private void notifyListener() {
        if (listener != null) {
            listener.onOtaStateChanged(status, progress, currentVersionDisplay, latestVersion, statusMessage);
        }
    }

    @SuppressWarnings("deprecation")
    private boolean isNetworkConnected() {
        try {
            ConnectivityManager cm = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            try {
                Network active = cm.getActiveNetwork();
                if (active != null) {
                    NetworkCapabilities caps = cm.getNetworkCapabilities(active);
                    if (caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                        return true;
                    }
                }
            } catch (Throwable ignored) {}
            NetworkInfo ni = cm.getActiveNetworkInfo();
            return ni != null && ni.isConnected();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private byte[] fetchBytesVerified(String urlStr, int maxBytes) throws IOException {
        HttpURLConnection conn = null;
        InputStream in = null;
        try {
            conn = openGitHubHttpsConnection(urlStr);
            activeConn = conn;
            in = conn.getInputStream();
            ByteArrayOutputStream out = new ByteArrayOutputStream(2048);
            byte[] buf = new byte[4096];
            int total = 0;
            int n;
            while ((n = in.read(buf)) != -1) {
                total += n;
                if (total > maxBytes) {
                    throw new IOException("Manifest exceeds size limit");
                }
                out.write(buf, 0, n);
            }
            return out.toByteArray();
        } finally {
            if (in != null) {
                try { in.close(); } catch (Throwable ignored) {}
            }
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
            if (activeConn == conn) {
                activeConn = null;
            }
        }
    }

    private static HttpURLConnection openGitHubHttpsConnection(String startUrl) throws IOException {
        String current = startUrl;
        for (int hop = 0; hop <= MAX_REDIRECTS; hop++) {
            URL url = validateAllowedGitHubUrl(current);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setUseCaches(false);
            conn.setInstanceFollowRedirects(false);
            conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
            conn.setReadTimeout(READ_TIMEOUT_MS);
            conn.setRequestProperty("Cache-Control", "no-cache, no-store, max-age=0");
            conn.setRequestProperty("Pragma", "no-cache");
            conn.setRequestProperty("User-Agent", EditionConfig.OTA_USER_AGENT);
            conn.setRequestProperty("Accept", "application/json, application/octet-stream");
            int code = conn.getResponseCode();
            if (code == HttpURLConnection.HTTP_OK) {
                return conn;
            }
            if (code == HttpURLConnection.HTTP_MOVED_PERM
                    || code == HttpURLConnection.HTTP_MOVED_TEMP
                    || code == HttpURLConnection.HTTP_SEE_OTHER
                    || code == 307
                    || code == 308) {
                String loc = conn.getHeaderField("Location");
                conn.disconnect();
                if (loc == null || loc.trim().isEmpty()) {
                    throw new IOException("Empty redirect location");
                }
                URL resolved = new URL(url, loc.trim());
                current = resolved.toString();
                continue;
            }
            conn.disconnect();
            throw new IOException("HTTP " + code);
        }
        throw new IOException("Too many redirects");
    }

    static URL validateAllowedGitHubUrl(String rawUrl) throws IOException {
        if (rawUrl == null || rawUrl.trim().isEmpty()) {
            throw new IOException("Empty URL");
        }
        URL url = new URL(rawUrl.trim());
        if (!"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IOException("Non-HTTPS OTA URL rejected");
        }
        if (url.getUserInfo() != null && !url.getUserInfo().isEmpty()) {
            throw new IOException("URL userinfo rejected");
        }
        String host = url.getHost();
        if (host == null) throw new IOException("Missing host");
        String low = host.toLowerCase(Locale.US);
        boolean allowed = "github.com".equals(low)
                || "objects.githubusercontent.com".equals(low)
                || "release-assets.githubusercontent.com".equals(low)
                || "raw.githubusercontent.com".equals(low)
                || low.endsWith(".githubusercontent.com");
        if (!allowed) {
            throw new IOException("Disallowed OTA host: " + low);
        }
        return url;
    }

    private static ReleaseInfo parseManifest(String jsonStr, String sectionKey) {
        try {
            JSONObject root = new JSONObject(jsonStr);
            if (root.optInt("schema", 0) != 1) return null;
            JSONObject app = root.optJSONObject(sectionKey);
            if (app == null) return null;

            int vCode = app.optInt("versionCode", 0);
            String vName = app.optString("versionName", "").trim();
            int minSdk = app.optInt("minSdk", 25);
            String apkUrl = app.optString("apkUrl", "").trim();
            String sha256 = app.optString("sha256", "").trim().toLowerCase(Locale.US);
            long sizeBytes = app.optLong("sizeBytes", 0L);
            String changelog = app.optString("changelog", "").trim();

            if (vCode <= 0 || vName.isEmpty() || !isValidSha256Hex(sha256)) {
                return null;
            }
            validateAllowedGitHubUrl(apkUrl);
            if (sizeBytes < 0L || sizeBytes > MAX_APK_BYTES) {
                return null;
            }
            return new ReleaseInfo(vCode, vName, minSdk, apkUrl, sha256, sizeBytes, changelog);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isValidSha256Hex(String s) {
        if (s == null || s.length() != 64) return false;
        for (int i = 0; i < 64; i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    private static String bytesToHex(byte[] bytes) {
        char[] hex = "0123456789abcdef".toCharArray();
        char[] out = new char[bytes.length * 2];
        for (int i = 0; i < bytes.length; i++) {
            int v = bytes[i] & 0xFF;
            out[i * 2] = hex[v >>> 4];
            out[i * 2 + 1] = hex[v & 0x0F];
        }
        return new String(out);
    }

    @SuppressWarnings("deprecation")
    private static int readVersionCode(PackageInfo pi) {
        if (Build.VERSION.SDK_INT >= 28) {
            return (int) pi.getLongVersionCode();
        }
        return pi.versionCode;
    }

    private static String formatShortVersion(String raw) {
        if (raw == null) return "1.3.0";
        String s = raw.trim();
        int dash = s.indexOf('-');
        if (dash > 0) s = s.substring(0, dash);
        if (s.startsWith("v") || s.startsWith("V")) s = s.substring(1);
        return s.isEmpty() ? "1.3.0" : s;
    }
}
