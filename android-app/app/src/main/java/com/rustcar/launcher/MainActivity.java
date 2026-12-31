package com.rustcar.launcher;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.BroadcastReceiver;
import android.content.ComponentCallbacks2;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ultra-lightweight Fullscreen Immersive Car Home Launcher Activity.
 * Zero AndroidX/Compose overhead — delegates all UI math, physics, and state to Rust.
 */
public class MainActivity extends Activity implements SystemBridge.UpdateListener {

    private static final int REQ_PICK_WALLPAPER = 401;
    private static final int REQ_PERMISSIONS = 402;
    private static final int REQ_PICK_LIVE_VIDEO = 403;

    private LauncherView launcherView;
    private RecentAppsOverlay recentAppsOverlay;
    private InlineMapPanel inlineMap;
    private static final String EXTRA_KEEP_PAGE = "com.rustcar.launcher.EXTRA_KEEP_PAGE";
    private boolean mapWindowHintShown;
    /** Package shown in the Page 3 map window, or null while there is none. */
    private String mapWindowPkg;
    private long mapWindowOpenedAt;
    private LiveWallpaperHost liveWallpaperHost;
    private WallpaperProfileManager.Profile wallpaperProfile;
    private int liveWallpaperResPreset = WallpaperProfileManager.RES_AUTO;
    private SystemBridge systemBridge;
    private AlertDialog videoProgressDialog;
    private AlertDialog videoWarningDialog;
    private ProgressBar videoProgressBar;
    private TextView videoProgressText;
    private AtomicBoolean videoOptCancelled;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean receiversRegistered = false;

    private final Runnable clockTicker = new Runnable() {
        @Override
        public void run() {
            if (launcherView != null) {
                launcherView.invalidate();
            }
            // Align next tick to the exact top of the next minute (0% CPU waste!)
            long now = System.currentTimeMillis();
            long delay = 60000L - (now % 60000L) + 50L;
            handler.postDelayed(this, delay);
        }
    };

    private final BroadcastReceiver packageAndBtReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (Intent.ACTION_PACKAGE_ADDED.equals(act)
                    || Intent.ACTION_PACKAGE_REMOVED.equals(act)
                    || Intent.ACTION_PACKAGE_REPLACED.equals(act)
                    || Intent.ACTION_PACKAGE_CHANGED.equals(act)) {
                if (systemBridge != null) {
                    systemBridge.loadInstalledAppsAsync();
                    handler.postDelayed(() -> {
                        if (systemBridge != null) systemBridge.loadInstalledAppsAsync();
                    }, 1200L);
                }
            } else {
                if (systemBridge != null) systemBridge.refreshBluetoothAsync();
            }
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Initialize Rust core with app's private files directory for atomic config persistence
        NativeBridge.nativeInit(getFilesDir().getAbsolutePath());
        NativeBridge.nativeSetDeviceTelemetryMode(!EditionConfig.IS_CAR_STEREO);

        // Auto-detect hardware RAM profile (<= 1200MB Low-RAM vs Standard) before rendering
        wallpaperProfile = WallpaperProfileManager.detect(this);
        NativeBridge.nativeUpdateLiveWallpaperHardware(
                wallpaperProfile.isLowRam,
                wallpaperProfile.shortLabel,
                WallpaperProfileManager.hasOptimizedVideo(this),
                false);

        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        setVolumeControlStream(AudioManager.STREAM_MUSIC);
        applyImmersiveMode();

        systemBridge = new SystemBridge(this, this);
        liveWallpaperHost = new LiveWallpaperHost(this, wallpaperProfile, new LiveWallpaperHost.StateCallback() {
            @Override
            public void onLiveWallpaperVisibilityChanged(boolean liveLayerOpaque) {
                if (launcherView != null) {
                    launcherView.setLiveWallpaperOpaque(liveLayerOpaque);
                }
            }

            @Override
            public void onLowMemoryFallbackTriggered() {
                NativeBridge.nativeUpdateLiveWallpaperHardware(
                        wallpaperProfile.isLowRam,
                        wallpaperProfile.shortLabel,
                        WallpaperProfileManager.hasOptimizedVideo(MainActivity.this),
                        true);
                if (launcherView != null) {
                    launcherView.syncFromRust();
                    launcherView.invalidate();
                }
            }
        });

        launcherView = new LauncherView(this, systemBridge, this::dispatchRustAction);
        launcherView.setBackgroundColor(Color.TRANSPARENT);

        recentAppsOverlay = new RecentAppsOverlay(this, systemBridge, new RecentAppsOverlay.HostCallback() {
            @Override
            public void onSwitchToApp(String packageName) {
                if (systemBridge != null) {
                    systemBridge.switchToRecentApp(packageName);
                }
            }

            @Override
            public void onCloseApp(String packageName) {
                if (systemBridge != null) {
                    systemBridge.closeRecentApp(packageName);
                }
            }

            @Override
            public void onClearAllApps(List<String> packageNames) {
                if (systemBridge != null) {
                    systemBridge.clearAllRecentApps(packageNames);
                }
            }

            @Override
            public void onOpenAppDrawer() {
                NativeBridge.nativeOpenAppDrawer();
                if (launcherView != null) {
                    launcherView.syncFromRust();
                    launcherView.invalidate();
                }
            }

            @Override
            public void onOpenAccessibilitySettings() {
                if (systemBridge != null) {
                    systemBridge.openAccessibilitySettings();
                }
            }

            @Override
            public void onDismissed() {
                if (launcherView != null) {
                    launcherView.invalidate();
                }
            }
        });

        // Zero-waste layered root: bottom-most LiveWallpaperHost behind transparent LauncherView + RecentAppsOverlay
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        root.addView(liveWallpaperHost, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        root.addView(launcherView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        inlineMap = new InlineMapPanel(this, new InlineMapPanel.Host() {
            @Override
            public void openMapApp(android.net.Uri uri) {
                systemBridge.openGoogleMaps(uri);
            }

            @Override
            public void showMapWindow() {
                if (mapWindowPkg != null) openMapWindow(mapWindowPkg);
            }

            @Override
            public void onMapWindowClosed() {
                hideMapWindow();
                mapWindowPkg = null;
            }
        });
        root.addView(inlineMap, new FrameLayout.LayoutParams(0, 0));
        launcherView.setInlineMap(inlineMap, this::onMapPageVisible);
        root.addView(recentAppsOverlay, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);

        registerSystemReceivers();
        systemBridge.start();
        if (EditionConfig.IS_CAR_STEREO
                && (SystemClock.elapsedRealtime() < 90000L
                || (getIntent() != null && getIntent().getBooleanExtra(CarBootWakeReceiver.EXTRA_ACC_WAKE, false)))) {
            systemBridge.armAccWakeHomeGuard();
        }
        if (EditionConfig.IS_CAR_STEREO && getIntent() != null
                && getIntent().getBooleanExtra(CarBootWakeReceiver.EXTRA_BT_BG_WARMUP, false)) {
            BtAudioKeepAliveService.onExternalAccOrScreenOn(this);
        }
        requestOptionalPermissionsIfNeeded();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent != null && intent.getBooleanExtra(EXTRA_KEEP_PAGE, false)) return; // our own hideMapWindow()
        setIntent(intent);
        if (EditionConfig.IS_CAR_STEREO && systemBridge != null && intent != null
                && intent.getBooleanExtra(CarBootWakeReceiver.EXTRA_ACC_WAKE, false)) {
            systemBridge.armAccWakeHomeGuard();
        }
        if (EditionConfig.IS_CAR_STEREO && intent != null
                && intent.getBooleanExtra(CarBootWakeReceiver.EXTRA_BT_BG_WARMUP, false)) {
            BtAudioKeepAliveService.onExternalAccOrScreenOn(this);
        }
        if (recentAppsOverlay != null && recentAppsOverlay.isOpen()) {
            recentAppsOverlay.hide(false);
        }
        // Pressing hardware Home button or waking from ACC returns smoothly to Page 1!
        NativeBridge.nativeOnHomePressed();
        if (launcherView != null) {
            launcherView.syncFromRust();
            launcherView.kickAnimation();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        NativeBridge.nativeWakeScreen();
        applyDisplayBlackout(false);
        if (launcherView != null) {
            launcherView.drainRustActions();
        }
        if (liveWallpaperHost != null) {
            liveWallpaperHost.onHostResume();
        }
        if (inlineMap != null) inlineMap.onHostResume();
        if (systemBridge != null) {
            systemBridge.resume();
            systemBridge.onActivityResumedOta(this);
        }
        handler.removeCallbacks(clockTicker);
        handler.post(clockTicker);
        if (launcherView != null) {
            launcherView.drainRustActions();
            launcherView.syncFromRust();
            launcherView.invalidate();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (inlineMap != null) inlineMap.onHostPause();
        handler.removeCallbacks(clockTicker);
        if (liveWallpaperHost != null) {
            liveWallpaperHost.onHostPause();
        }
        if (systemBridge != null) {
            systemBridge.pause();
        }
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (mapWindowPkg != null && SystemClock.uptimeMillis() - mapWindowOpenedAt < 5000L) {
            // Covered right after opening: Android reused a full-screen map that was already running
            mapWindowPkg = null;
            if (inlineMap != null) inlineMap.close();
            Toast.makeText(this, "The map was already open full screen. Force stop it in Settings > Apps, then "
                    + "press Launch Map again", Toast.LENGTH_LONG).show();
        }
        if (liveWallpaperHost != null) {
            liveWallpaperHost.onHostStop();
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        if (inlineMap != null && level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            inlineMap.onLowMemory();
        }
        if (liveWallpaperHost != null
                && (level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
                || level >= ComponentCallbacks2.TRIM_MEMORY_COMPLETE)) {
            liveWallpaperHost.enterLowMemoryFallback();
        }
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacksAndMessages(null);
        if (videoOptCancelled != null) {
            videoOptCancelled.set(true);
        }
        dismissVideoProgressDialog();
        dismissVideoWarningDialog();
        unregisterSystemReceivers();
        if (liveWallpaperHost != null) {
            liveWallpaperHost.onHostDestroy();
        }
        if (inlineMap != null) inlineMap.onHostDestroy();
        if (systemBridge != null) {
            systemBridge.destroy();
        }
        if (launcherView != null) {
            launcherView.releaseBitmaps();
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (systemBridge != null) {
            systemBridge.onActivityWindowFocusChanged(hasFocus);
        }
        if (hasFocus) {
            applyImmersiveMode();
        }
    }

    @Override
    public void onBackPressed() {
        if (recentAppsOverlay != null && recentAppsOverlay.isOpen()) {
            recentAppsOverlay.hide(true);
            return;
        }
        if (inlineMap != null && inlineMap.handleBack()) return;
        // Handled by Rust: closes overlays / edit mode / returns to Page 1
        NativeBridge.nativeOnBackPressed();
        if (launcherView != null) {
            launcherView.syncFromRust();
            launcherView.kickAnimation();
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        if (!EditionConfig.IS_CAR_STEREO && systemBridge != null
                && !systemBridge.isJancarHardwareVolumeActive()
                && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            systemBridge.adjustVolume(keyCode == KeyEvent.KEYCODE_VOLUME_UP);
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        if (!EditionConfig.IS_CAR_STEREO
                && (systemBridge == null || !systemBridge.isJancarHardwareVolumeActive())
                && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return true;
        }
        return super.onKeyUp(keyCode, event);
    }

    private void applyImmersiveMode() {
        View decor = getWindow().getDecorView();
        decor.setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
    }

    private void registerSystemReceivers() {
        if (receiversRegistered) return;
        try {
            IntentFilter pkgFilter = new IntentFilter();
            pkgFilter.addAction(Intent.ACTION_PACKAGE_ADDED);
            pkgFilter.addAction(Intent.ACTION_PACKAGE_REMOVED);
            pkgFilter.addAction(Intent.ACTION_PACKAGE_REPLACED);
            pkgFilter.addAction(Intent.ACTION_PACKAGE_CHANGED);
            pkgFilter.addDataScheme("package");
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(packageAndBtReceiver, pkgFilter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(packageAndBtReceiver, pkgFilter);
            }

            IntentFilter btFilter = new IntentFilter();
            btFilter.addAction("android.bluetooth.adapter.action.STATE_CHANGED");
            btFilter.addAction("android.bluetooth.device.action.ACL_CONNECTED");
            btFilter.addAction("android.bluetooth.device.action.ACL_DISCONNECTED");
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(packageAndBtReceiver, btFilter, Context.RECEIVER_EXPORTED);
            } else {
                registerReceiver(packageAndBtReceiver, btFilter);
            }
            receiversRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterSystemReceivers() {
        if (!receiversRegistered) return;
        try {
            unregisterReceiver(packageAndBtReceiver);
        } catch (Throwable ignored) {}
        receiversRegistered = false;
    }

    private void requestOptionalPermissionsIfNeeded() {
        List<String> needed = new ArrayList<>();
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (Build.VERSION.SDK_INT >= 31
                && checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.BLUETOOTH_CONNECT);
        }
        if (checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            needed.add(Manifest.permission.READ_CALL_LOG);
        }
        if (!EditionConfig.IS_CAR_STEREO) {
            if (checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_PHONE_STATE);
            }
            if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
                needed.add(Manifest.permission.READ_CONTACTS);
            }
        }
        if (!needed.isEmpty()) {
            try {
                requestPermissions(needed.toArray(new String[0]), REQ_PERMISSIONS);
            } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_PERMISSIONS && systemBridge != null) {
            systemBridge.startLocationUpdates();
            systemBridge.refreshLocalTelemetryNow();
            systemBridge.refreshBluetoothAsync();
            systemBridge.refreshLastCallAsync();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK_WALLPAPER && resultCode == RESULT_OK && data != null) {
            final Uri uri = data.getData();
            if (uri != null && systemBridge != null && launcherView != null) {
                final int w = Math.max(launcherView.getWidth(), 1024);
                final int h = Math.max(launcherView.getHeight(), 600);
                new Thread(() -> {
                    String savedPath = systemBridge.importWallpaperUri(uri, w, h);
                    if (savedPath != null) {
                        handler.post(() -> {
                            NativeBridge.nativeSetCustomBgImage(savedPath);
                            launcherView.drainRustActions();
                            launcherView.syncFromRust();
                            launcherView.invalidate();
                        });
                    } else {
                        handler.post(() -> {
                            try {
                                Toast.makeText(MainActivity.this,
                                        "Failed to load image", Toast.LENGTH_SHORT).show();
                            } catch (Throwable ignored) {}
                        });
                    }
                }).start();
            }
        } else if (requestCode == REQ_PICK_LIVE_VIDEO && resultCode == RESULT_OK && data != null) {
            final Uri uri = data.getData();
            if (uri != null) {
                startVideoWallpaperOptimization(uri);
            }
        }
    }

    private void openLiveVideoPicker() {
        if (systemBridge != null) systemBridge.clearAccWakeGuard();
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("video/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, REQ_PICK_LIVE_VIDEO);
        } catch (Throwable e1) {
            try {
                Intent pick = new Intent(Intent.ACTION_PICK, android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI);
                pick.setType("video/*");
                pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(pick, REQ_PICK_LIVE_VIDEO);
            } catch (Throwable e2) {
                try {
                    Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                    fallback.setType("video/*");
                    fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(fallback, REQ_PICK_LIVE_VIDEO);
                } catch (Throwable ignored) {}
            }
        }
    }

    private void startVideoWallpaperOptimization(final Uri uri) {
        // First inspect source resolution & codec against MediaCodecList HW decode limits + RAM profile
        VideoWallpaperOptimizer.inspectAsync(
                this,
                uri,
                wallpaperProfile,
                liveWallpaperResPreset,
                new VideoWallpaperOptimizer.InspectCallback() {
                    @Override
                    public void onInspected(final VideoWallpaperOptimizer.VideoInspection insp) {
                        handler.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            if (insp.needsSafetyWarning()) {
                                showHardwareVideoWarningDialog(uri, insp);
                            } else {
                                runVideoOptimizationPipeline(uri, false);
                            }
                        });
                    }

                    @Override
                    public void onError(final String message) {
                        handler.post(() -> {
                            if (isFinishing() || isDestroyed()) return;
                            try {
                                Toast.makeText(MainActivity.this,
                                        "Video check failed: " + message,
                                        Toast.LENGTH_LONG).show();
                            } catch (Throwable ignored) {}
                        });
                    }
                });
    }

    private void showHardwareVideoWarningDialog(
            final Uri uri, final VideoWallpaperOptimizer.VideoInspection insp) {
        dismissVideoWarningDialog();
        try {
            StringBuilder msg = new StringBuilder();
            msg.append("Selected video target (").append(insp.effW).append("x").append(insp.effH).append(") ");
            if (insp.exceedsHwDecode && insp.lowRamRisk) {
                msg.append("exceeds this device's hardware decoder limit (Max HW Decode: ")
                        .append(wallpaperProfile.maxHwDecodeLabel)
                        .append(") and Low-RAM budget.");
            } else if (insp.exceedsHwDecode) {
                msg.append("exceeds this device's hardware video decoder limit (Max HW Decode: ")
                        .append(wallpaperProfile.maxHwDecodeLabel).append(").");
            } else {
                msg.append("may cause stutter or out-of-memory crashes on a Low-RAM (<= 1GB) head unit.");
            }
            msg.append("\n\nAuto-downscale to ").append(insp.safeDownscaleLabel)
                    .append(" (Recommended) for smooth playback, or proceed at your own risk?");

            AlertDialog.Builder b = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
            b.setTitle("High-Resolution Video Warning");
            b.setMessage(msg.toString());
            b.setCancelable(true);
            b.setPositiveButton("Auto-Downscale (" + insp.safeDownscaleLabel + ")", (dlg, w) -> {
                dlg.dismiss();
                runVideoOptimizationPipeline(uri, true);
            });
            b.setNeutralButton("Proceed Anyway", (dlg, w) -> {
                dlg.dismiss();
                runVideoOptimizationPipeline(uri, false);
            });
            b.setNegativeButton("Cancel", (dlg, w) -> dlg.dismiss());
            videoWarningDialog = b.create();
            videoWarningDialog.show();
        } catch (Throwable ignored) {
            runVideoOptimizationPipeline(uri, true);
        }
    }

    private void dismissVideoWarningDialog() {
        AlertDialog dlg = videoWarningDialog;
        videoWarningDialog = null;
        if (dlg != null) {
            try { dlg.dismiss(); } catch (Throwable ignored) {}
        }
    }

    private void runVideoOptimizationPipeline(final Uri uri, final boolean forceSafeDownscale) {
        if (videoOptCancelled != null) {
            videoOptCancelled.set(true);
        }
        final AtomicBoolean cancelFlag = new AtomicBoolean(false);
        videoOptCancelled = cancelFlag;
        showVideoProgressDialog(cancelFlag);

        VideoWallpaperOptimizer.optimizeAsync(
                this,
                uri,
                wallpaperProfile,
                liveWallpaperResPreset,
                forceSafeDownscale,
                cancelFlag,
                new VideoWallpaperOptimizer.ProgressCallback() {
                    @Override
                    public void onProgress(final int percent, final String statusText) {
                        handler.post(() -> {
                            if (videoProgressBar != null) {
                                videoProgressBar.setProgress(Math.max(0, Math.min(100, percent)));
                            }
                            if (videoProgressText != null && statusText != null) {
                                videoProgressText.setText(statusText + " (" + percent + "%)");
                            }
                        });
                    }

                    @Override
                    public void onCompleted(
                            final boolean trimmedTo30s,
                            final boolean usedFastPath,
                            final String resultLabel) {
                        handler.post(() -> {
                            dismissVideoProgressDialog();
                            if (isFinishing() || isDestroyed()) return;
                            if (liveWallpaperHost != null) {
                                liveWallpaperHost.onOptimizedVideoUpdated();
                            }
                            NativeBridge.nativeUpdateLiveWallpaperHardware(
                                    wallpaperProfile.isLowRam,
                                    wallpaperProfile.shortLabel,
                                    WallpaperProfileManager.hasOptimizedVideo(MainActivity.this),
                                    false);
                            NativeBridge.nativeOnLiveVideoReady(true);
                            if (launcherView != null) {
                                launcherView.drainRustActions();
                                launcherView.syncFromRust();
                                launcherView.invalidate();
                            }
                            try {
                                String note = "Video ready: " + resultLabel
                                        + (usedFastPath ? " · Fast-Path" : "")
                                        + (trimmedTo30s ? " (trimmed to 30s)" : "");
                                Toast.makeText(MainActivity.this, note, Toast.LENGTH_LONG).show();
                            } catch (Throwable ignored) {}
                        });
                    }

                    @Override
                    public void onError(final String message) {
                        handler.post(() -> {
                            dismissVideoProgressDialog();
                            if (isFinishing() || isDestroyed()) return;
                            try {
                                Toast.makeText(MainActivity.this,
                                        "Video optimization failed: " + message,
                                        Toast.LENGTH_LONG).show();
                            } catch (Throwable ignored) {}
                        });
                    }
                });
    }

    private void showVideoProgressDialog(final AtomicBoolean cancelFlag) {
        dismissVideoProgressDialog();
        try {
            float d = getResources().getDisplayMetrics().density;
            int pad = Math.round(20f * d);
            LinearLayout box = new LinearLayout(this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(pad, Math.round(14f * d), pad, Math.round(10f * d));

            videoProgressText = new TextView(this);
            videoProgressText.setText("Optimizing video (" + wallpaperProfile.shortLabel + ")...");
            videoProgressText.setTextSize(14f);
            videoProgressText.setPadding(0, 0, 0, Math.round(10f * d));
            box.addView(videoProgressText);

            videoProgressBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
            videoProgressBar.setIndeterminate(false);
            videoProgressBar.setMax(100);
            videoProgressBar.setProgress(2);
            box.addView(videoProgressBar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
            builder.setTitle("Optimizing Video Wallpaper");
            builder.setView(box);
            builder.setCancelable(false);
            builder.setNegativeButton("Cancel", (dlg, which) -> {
                cancelFlag.set(true);
                dlg.dismiss();
            });
            videoProgressDialog = builder.create();
            videoProgressDialog.show();
        } catch (Throwable ignored) {}
    }

    private void dismissVideoProgressDialog() {
        AlertDialog dlg = videoProgressDialog;
        videoProgressDialog = null;
        videoProgressBar = null;
        videoProgressText = null;
        if (dlg != null) {
            try { dlg.dismiss(); } catch (Throwable ignored) {}
        }
    }

    private void openWallpaperPicker() {
        if (systemBridge != null) systemBridge.clearAccWakeGuard();
        try {
            Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            intent.addCategory(Intent.CATEGORY_OPENABLE);
            intent.setType("image/*");
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivityForResult(intent, REQ_PICK_WALLPAPER);
        } catch (Throwable e1) {
            try {
                Intent pick = new Intent(Intent.ACTION_PICK, android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI);
                pick.setType("image/*");
                pick.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                startActivityForResult(pick, REQ_PICK_WALLPAPER);
            } catch (Throwable e2) {
                try {
                    Intent fallback = new Intent(Intent.ACTION_GET_CONTENT);
                    fallback.setType("image/*");
                    fallback.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivityForResult(fallback, REQ_PICK_WALLPAPER);
                } catch (Throwable ignored) {}
            }
        }
    }

    private boolean openMapWindow(String pkg) {
        if (!systemBridge.openMapWindow(pkg, launcherView.mapWindowBounds())) return false;
        mapWindowPkg = pkg;
        mapWindowOpenedAt = SystemClock.uptimeMillis();
        return true;
    }

    /** The map window floats over the whole launcher, so it is put behind it whenever Page 3 is not showing. */
    private void onMapPageVisible(boolean visible) {
        if (mapWindowPkg == null) return;
        if (visible) {
            openMapWindow(mapWindowPkg);
        } else {
            hideMapWindow();
        }
    }

    private void hideMapWindow() {
        if (mapWindowPkg == null) return;
        try {
            // Only a home launch hides a floating window; moveTaskToFront leaves it on screen (Android 11)
            startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                    .setComponent(getComponentName()).putExtra(EXTRA_KEEP_PAGE, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION));
        } catch (Throwable ignored) {}
    }

    private void dispatchRustAction(int kind, String arg) {
        if (systemBridge == null) return;
        switch (kind) {
            case NativeBridge.ACTION_LAUNCH_PACKAGE:
                systemBridge.launchPackage(arg);
                break;
            case NativeBridge.ACTION_LAUNCH_DSP:
                systemBridge.launchDspApp(arg);
                break;
            case NativeBridge.ACTION_LAUNCH_MAP:
                // The real app in a window on Page 3 where Android allows it, as only the app can navigate.
                // Otherwise Google Maps falls back to its website there, and other map apps open full screen.
                if (openMapWindow(arg)) {
                    if (inlineMap != null) inlineMap.showBehindWindow();
                } else {
                    if (!mapWindowHintShown && !systemBridge.canOpenAppWindow()) {
                        mapWindowHintShown = true;
                        Toast.makeText(this, "To navigate here: Developer options > Enable freeform windows, then "
                                + "restart the screen", Toast.LENGTH_LONG).show();
                    }
                    if (!(arg.isEmpty() || InlineMapPanel.GOOGLE_MAPS_PKG.equals(arg))
                            || inlineMap == null || !systemBridge.openInlineMap(inlineMap)) {
                        systemBridge.launchMapApp(arg);
                    }
                }
                break;
            case NativeBridge.ACTION_LAUNCH_VOICE:
                systemBridge.launchVoice(arg);
                break;
            case NativeBridge.ACTION_LAUNCH_PHONE:
                systemBridge.launchPhone(arg);
                break;
            case NativeBridge.ACTION_VOLUME_UP:
                systemBridge.adjustVolume(true);
                break;
            case NativeBridge.ACTION_VOLUME_DOWN:
                systemBridge.adjustVolume(false);
                break;
            case NativeBridge.ACTION_MEDIA_PREV:
            case NativeBridge.ACTION_MEDIA_PLAY_PAUSE:
            case NativeBridge.ACTION_MEDIA_NEXT:
                systemBridge.mediaControl(kind);
                break;
            case NativeBridge.ACTION_OPEN_MEDIA_APP:
                systemBridge.openMediaApp(arg);
                break;
            case NativeBridge.ACTION_OPEN_BLUETOOTH:
                systemBridge.openBluetoothAppOrSettings(arg);
                break;
            case NativeBridge.ACTION_REFRESH_WEATHER:
                systemBridge.refreshWeatherAsync(true);
                break;
            case NativeBridge.ACTION_PICK_GALLERY_IMAGE:
                openWallpaperPicker();
                break;
            case NativeBridge.ACTION_OPEN_HOME_SETTINGS:
                systemBridge.openHomeSettings();
                break;
            case NativeBridge.ACTION_OPEN_NOTIFICATION_ACCESS:
                systemBridge.openNotificationAccessSettings();
                break;
            case NativeBridge.ACTION_REQUEST_PERMISSIONS:
                requestOptionalPermissionsIfNeeded();
                break;
            case NativeBridge.ACTION_APPLY_EQ:
                systemBridge.applyEqParams(arg);
                break;
            case NativeBridge.ACTION_REBUILD_BG:
                if (launcherView != null) {
                    launcherView.rebuildBackgroundBitmap();
                }
                break;
            case NativeBridge.ACTION_OPEN_SYSTEM_SETTINGS:
                systemBridge.openSystemSettings();
                break;
            case NativeBridge.ACTION_SET_SCREEN_OFF:
                if ("1".equals(arg) && recentAppsOverlay != null && recentAppsOverlay.isOpen()) {
                    recentAppsOverlay.hide(false);
                }
                applyDisplayBlackout("1".equals(arg));
                break;
            case NativeBridge.ACTION_MEDIA_SEEK:
                try {
                    systemBridge.mediaSeekTo(Long.parseLong(arg));
                } catch (Throwable ignored) {}
                break;
            case NativeBridge.ACTION_OPEN_RECENTS:
                if (recentAppsOverlay != null && recentAppsOverlay.isOpen()) {
                    recentAppsOverlay.hide(true);
                } else {
                    systemBridge.openRecentApps();
                }
                break;
            case NativeBridge.ACTION_OPEN_WIFI:
                systemBridge.openWifiSettings();
                break;
            case NativeBridge.ACTION_OTA_ACTION:
                systemBridge.triggerOtaAction(this);
                break;
            case NativeBridge.ACTION_SET_OVER_VOLUME_MAX:
                try {
                    systemBridge.setOverVolumeMaxPct(Integer.parseInt(arg));
                } catch (Throwable ignored) {}
                break;
            case NativeBridge.ACTION_SET_AUTO_OTA:
                systemBridge.setAutoCheckOtaEnabled("1".equals(arg));
                break;
            case NativeBridge.ACTION_SET_LIVE_WALLPAPER:
                applyLiveWallpaperAction(arg);
                break;
            case NativeBridge.ACTION_PICK_LIVE_VIDEO:
                openLiveVideoPicker();
                break;
            case NativeBridge.ACTION_SET_KEEP_BT_AUDIO_BG:
                systemBridge.setKeepBtAudioBgEnabled("1".equals(arg));
                break;
            default:
                break;
        }
    }

    private void applyLiveWallpaperAction(String arg) {
        if (liveWallpaperHost == null || arg == null) return;
        try {
            String[] parts = arg.split("\\|");
            boolean en = parts.length > 0 && "1".equals(parts[0]);
            int src = parts.length > 1 ? Integer.parseInt(parts[1]) : WallpaperProfileManager.SOURCE_SHADER;
            int fps = parts.length > 2 ? Integer.parseInt(parts[2]) : wallpaperProfile.defaultFps;
            int res = parts.length > 3 ? Integer.parseInt(parts[3]) : WallpaperProfileManager.RES_AUTO;
            liveWallpaperResPreset = Math.max(WallpaperProfileManager.RES_AUTO,
                    Math.min(WallpaperProfileManager.RES_4K, res));
            liveWallpaperHost.applyConfig(en, src, fps, liveWallpaperResPreset);
            if (launcherView != null) {
                launcherView.setLiveWallpaperOpaque(liveWallpaperHost.isLiveSurfaceVisible());
                launcherView.invalidate();
            }
        } catch (Throwable ignored) {}
    }

    private void applyDisplayBlackout(boolean off) {
        try {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            if (off) {
                lp.screenBrightness = 0.005f;
                getWindow().setAttributes(lp);
                getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            } else {
                lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
                getWindow().setAttributes(lp);
                getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            }
            applyImmersiveMode();
        } catch (Throwable ignored) {}
        if (liveWallpaperHost != null) {
            liveWallpaperHost.onDisplayBlackoutChanged(off);
        }
        if (systemBridge != null) {
            systemBridge.onDisplayBlackoutChanged(off);
        }
        if (launcherView != null) {
            launcherView.syncFromRust();
            launcherView.invalidate();
        }
        if (recentAppsOverlay != null && recentAppsOverlay.isOpen()) {
            recentAppsOverlay.invalidate();
        }
    }

    // -------------------------------------------------------------------------
    // SystemBridge.UpdateListener
    // -------------------------------------------------------------------------

    @Override
    public void onSystemStateUpdated() {
        if (launcherView != null) {
            launcherView.syncFromRust();
            launcherView.invalidate();
        }
        if (recentAppsOverlay != null && recentAppsOverlay.isOpen()) {
            recentAppsOverlay.invalidate();
        }
    }

    @Override
    public void onAlbumArtUpdated(Bitmap art) {
        if (launcherView != null) {
            launcherView.setAlbumArt(art);
        }
    }

    @Override
    public void onAppsLoaded() {
        if (launcherView != null) {
            launcherView.syncFromRust();
            launcherView.drainRustActions();
            launcherView.invalidate();
        }
    }

    @Override
    public void onPowerStateChanged(boolean powerOn) {
        if (liveWallpaperHost == null) return;
        if (powerOn) {
            liveWallpaperHost.onHostResume();
        } else {
            liveWallpaperHost.onHostPause();
        }
    }

    @Override
    public void onOpenBuiltInRecentsRequested() {
        if (isFinishing() || isDestroyed()) return;
        if (recentAppsOverlay != null) {
            hideMapWindow();
            recentAppsOverlay.show();
        }
    }
}
