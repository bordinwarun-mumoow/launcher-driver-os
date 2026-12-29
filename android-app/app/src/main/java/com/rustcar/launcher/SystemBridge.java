package com.rustcar.launcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothHeadset;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.LauncherActivityInfo;
import android.content.pm.LauncherApps;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.location.Address;
import android.location.Geocoder;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.Virtualizer;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkInfo;
import android.net.NetworkRequest;
import android.net.Uri;
import android.net.wifi.SupplicantState;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.os.UserHandle;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.util.LruCache;
import android.view.KeyEvent;
import android.widget.Toast;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.URL;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import javax.net.ssl.SSLException;

/**
 * Android 7.1 (API 25) – Android 16 (API 36) Hardware & OS Bridge.
 * Zero external libraries; uses a single background executor and strict LRU bitmap caching
 * to keep RAM usage minimal on older 1GB RAM car head units.
 */
public final class SystemBridge {

    public static final class AppEntry {
        public final String packageName;
        public final String label;
        public final boolean isSystem;

        public AppEntry(String packageName, String label, boolean isSystem) {
            this.packageName = packageName;
            this.label = label;
            this.isSystem = isSystem;
        }
    }

    public interface UpdateListener {
        void onSystemStateUpdated();
        void onAlbumArtUpdated(Bitmap art);
        void onAppsLoaded();
    }

    private final Context appCtx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor();
    private final ExecutorService iconExec = Executors.newFixedThreadPool(2);
    private final UpdateListener listener;

    private final AudioManager audioManager;
    private final CarStereoBridge carStereoBridge;
    private final LocalDeviceTelemetry localTelemetry;
    private final OverVolumeController overVolume;
    private final GitHubOtaUpdater otaUpdater;
    private final Runnable otaAutoCheckRunnable = new Runnable() {
        @Override
        public void run() {
            if (isResumed && !displayBlackout && isDeviceScreenInteractive()) {
                otaUpdater.checkQuietlyIfDue();
            }
        }
    };
    private final LauncherApps launcherApps;
    private boolean launcherAppsCallbackRegistered = false;
    private volatile String lastAppsSerialized = "";
    private volatile List<AppEntry> installedApps = new ArrayList<>();
    private final HashMap<String, AppEntry> appMap = new HashMap<>();

    private final Runnable delayedAppsRefreshRunnable = this::loadInstalledAppsAsync;

    private final LauncherApps.Callback launcherAppsCallback = new LauncherApps.Callback() {
        private void onPackagesMutated(String pkg) {
            if (pkg != null && !pkg.isEmpty()) {
                iconCache.remove(pkg);
            }
            loadInstalledAppsAsync();
            // Secondary scan after PackageManager finishes flushing newly installed launcher activities
            mainHandler.removeCallbacks(delayedAppsRefreshRunnable);
            mainHandler.postDelayed(delayedAppsRefreshRunnable, 1200L);
        }

        @Override public void onPackageRemoved(String packageName, UserHandle user) { onPackagesMutated(packageName); }
        @Override public void onPackageAdded(String packageName, UserHandle user) { onPackagesMutated(packageName); }
        @Override public void onPackageChanged(String packageName, UserHandle user) { onPackagesMutated(packageName); }
        @Override public void onPackagesAvailable(String[] packageNames, UserHandle user, boolean replacing) {
            if (packageNames != null) {
                for (String p : packageNames) {
                    if (p != null) iconCache.remove(p);
                }
            }
            onPackagesMutated(null);
        }
        @Override public void onPackagesUnavailable(String[] packageNames, UserHandle user, boolean replacing) {
            onPackagesMutated(null);
        }
    };

    // Strictly bounded LRU icon cache (~1.8 MB max RAM even with 100+ apps installed!)
    private final LruCache<String, Bitmap> iconCache = new LruCache<String, Bitmap>(48) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return 1;
        }
    };
    private final Set<String> iconLoading = Collections.synchronizedSet(new HashSet<String>());

    // AudioEffect real-time 13-band EQ (Android 9+ DynamicsProcessing, Android 7.1-8.1 Equalizer fallback)
    private static final float[] EQ13_CENTERS_HZ = {
            50f, 80f, 125f, 200f, 315f, 630f, 1000f,
            1600f, 2500f, 4000f, 6300f, 10000f, 16000f
    };
    private Object eq13Engine; // Api28EqHelper on API 28+, kept as Object for API 25-27 ART safety
    private Equalizer equalizer;
    private BassBoost bassBoost;
    private Virtualizer virtualizer;

    // Universal MediaSession observer (tracks ALL active app sessions simultaneously!)
    private MediaSessionManager mediaSessionManager;
    private boolean sessionsListenerRegistered = false;
    private boolean mediaBroadcastRegistered = false;
    private boolean isResumed = false;
    private MediaController activeMediaController;
    private final List<MediaController> trackedControllers = new ArrayList<>();
    private final HashMap<MediaController, MediaController.Callback> controllerCallbacks = new HashMap<>();

    // Bounded cover-art LRU cache (8 recent songs max, ~3MB ceiling, zero flicker)
    private final LruCache<String, Bitmap> albumArtCache = new LruCache<String, Bitmap>(8) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return 1;
        }
    };
    private volatile String currentArtKey = "";
    private volatile long currentArtRequestId = 0L;

    // Fallback metadata from legacy/OEM music broadcasts (works even before Notification Access)
    private String bcTitle = "";
    private String bcArtist = "";
    private String bcAlbum = "";
    private String bcPackage = "";
    private boolean bcPlaying = false;
    private long bcDurationMs = 0L;
    private long bcPositionMs = 0L;
    private long bcUpdateElapsedMs = 0L;

    private final MediaSessionManager.OnActiveSessionsChangedListener sessionsChangedListener =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> controllers) {
                    applyActiveSessions(controllers);
                }
            };

    private final BroadcastReceiver mediaBroadcastReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String track = safeStr(intent.getStringExtra("track"));
            if (track.isEmpty()) track = safeStr(intent.getStringExtra("title"));
            String artist = safeStr(intent.getStringExtra("artist"));
            String album = safeStr(intent.getStringExtra("album"));
            if (!track.isEmpty()) bcTitle = track;
            if (!artist.isEmpty()) bcArtist = artist;
            if (!album.isEmpty()) bcAlbum = album;
            if (intent.hasExtra("playing")) {
                bcPlaying = intent.getBooleanExtra("playing", bcPlaying);
            } else if (intent.getAction().endsWith("playbackcomplete")) {
                bcPlaying = false;
            }
            long dur = intent.getLongExtra("duration", 0L);
            if (dur <= 0L) dur = intent.getIntExtra("duration", 0);
            if (dur > 0L) bcDurationMs = dur;
            long pos = intent.getLongExtra("position", -1L);
            if (pos >= 0L) {
                bcPositionMs = pos;
                bcUpdateElapsedMs = SystemClock.elapsedRealtime();
            }
            if (intent.getAction().startsWith("com.spotify.")) {
                bcPackage = "com.spotify.music";
            }
            if (activeMediaController == null) {
                pushCurrentMediaState();
            }
        }
    };

    // Lightweight 1-second progress ticker active ONLY while a track is playing on foreground screen
    private final Runnable mediaProgressTicker = new Runnable() {
        @Override
        public void run() {
            if (!isResumed) return;
            if (pushProgressOnlyIfPlaying()) {
                mainHandler.postDelayed(this, 1000L);
            }
        }
    };

    // GPS & Automotive Power-Aware Weather Sync
    // Syncs on startup / ACC ON / Screen ON + every 50 minutes (within 45-60 min target),
    // and STOPS immediately on ACC OFF / Screen OFF / Shutdown / Display Blackout.
    private static final long WEATHER_SYNC_INTERVAL_MS = 50L * 60L * 1000L;
    private static final long WEATHER_WAKE_DEBOUNCE_MS = 60L * 1000L;
    private static final long WEATHER_RETRY_COOLDOWN_MS = 60L * 1000L;
    private LocationManager locationManager;
    private double lastLat = 13.7563; // Default Bangkok fallback if GPS + IP-Geo both unavailable
    private double lastLon = 100.5018;
    private volatile boolean hasGpsCoords = false;
    private volatile boolean hasIpGeoCoords = false;
    private volatile String ipGeoCity = "";
    private volatile boolean weatherSyncedOnce = false;
    private volatile boolean weatherOfflineToastShown = false;
    private volatile boolean weatherFetchedWithRealGps = false;
    private volatile boolean weatherSyncAllowed = true;
    private volatile boolean displayBlackout = false;
    private volatile boolean powerReceiverRegistered = false;
    private static final long ACC_WAKE_GUARD_WINDOW_MS = 16_000L;
    private static final long ACC_WAKE_GUARD_TICK_MS = 700L;
    private static final int ACC_WAKE_MAX_ATTEMPTS = 12;
    private volatile boolean wasAccOrScreenOff = false;
    private volatile long accWakeGuardUntilMs = 0L;
    private volatile long lastAccWakeElapsedMs = 0L;
    private volatile long lastObservedDeepSleepMs = -1L;
    private volatile int accWakeReturnAttempts = 0;
    private volatile HttpURLConnection activeWeatherConn;
    private volatile long lastWeatherFetchMs = 0L;
    private volatile long lastWeatherAttemptMs = 0L;

    private final Runnable returnToHomeIfGuardedRunnable = new Runnable() {
        @Override
        public void run() {
            if (displayBlackout) return;
            long now = SystemClock.elapsedRealtime();
            if (now >= accWakeGuardUntilMs || accWakeReturnAttempts >= ACC_WAKE_MAX_ATTEMPTS) {
                return;
            }
            if (!isResumed) {
                accWakeReturnAttempts++;
                bringLauncherHome();
            }
            if (now + ACC_WAKE_GUARD_TICK_MS < accWakeGuardUntilMs
                    && accWakeReturnAttempts < ACC_WAKE_MAX_ATTEMPTS) {
                mainHandler.postDelayed(this, ACC_WAKE_GUARD_TICK_MS);
            }
        }
    };

    private final Runnable weatherSyncRunnable = new Runnable() {
        @Override
        public void run() {
            if (!weatherSyncAllowed || displayBlackout || !isDeviceScreenInteractive()) {
                stopWeatherSync();
                return;
            }
            refreshWeatherAsync(false);
            scheduleNextWeatherSync();
        }
    };

    private final BroadcastReceiver powerAndAccReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            String low = act.toLowerCase(Locale.US);

            if (CarBootWakeReceiver.ACTION_NWD_MCU_STATE.equals(act)) {
                int st = CarBootWakeReceiver.readNwdMcuState(intent);
                if (st < 0) return;
                SharedPreferences prefs = appCtx.getSharedPreferences(CarBootWakeReceiver.PREFS, Context.MODE_PRIVATE);
                int prev = prefs.getInt(CarBootWakeReceiver.KEY_MCU_STATE, 1);
                prefs.edit().putInt(CarBootWakeReceiver.KEY_MCU_STATE, st).apply();
                // NWD K2401/K2501/K4811 MCU states: 0 = ACC off (power down), 3 = ACC off (standby/sleep), 1 = ACC on!
                if (st == 0 || st == 3) {
                    wasAccOrScreenOff = true;
                    onPowerOrScreenOff();
                } else if (st == 1) {
                    boolean fromOff = wasAccOrScreenOff || prev == 0 || prev == 3 || checkDeepSleepWakeDelta();
                    wasAccOrScreenOff = false;
                    onPowerOrScreenOn();
                    if (fromOff) {
                        armAccWakeHomeGuard();
                    }
                }
                return;
            }

            if (CarBootWakeReceiver.ACTION_NWD_AUTO_WAKE_STATE.equals(act)
                    || CarBootWakeReceiver.ACTION_NWD_SYS_AUTO_WAKEUP.equals(act)
                    || CarBootWakeReceiver.ACTION_NWD_OS_WAKE_UP.equals(act)
                    || CarBootWakeReceiver.ACTION_NWD_INIT_FINISH.equals(act)) {
                wasAccOrScreenOff = false;
                appCtx.getSharedPreferences(CarBootWakeReceiver.PREFS, Context.MODE_PRIVATE)
                        .edit().putInt(CarBootWakeReceiver.KEY_MCU_STATE, 1).apply();
                onPowerOrScreenOn();
                armAccWakeHomeGuard();
                return;
            }

            if (CarBootWakeReceiver.ACTION_NWD_BG_MEDIA.equals(act)) {
                // NWD KernelService auto-resuming BT Music (15) / MP3 (2) / Radio (8) after wake/boot
                long now = SystemClock.elapsedRealtime();
                if (isResumed || wasAccOrScreenOff || now < 120_000L
                        || (lastAccWakeElapsedMs > 0L && (now - lastAccWakeElapsedMs) < 45_000L)) {
                    extendAccWakeHomeGuard(8_000L);
                }
                return;
            }

            if ("com.nwd.action.ACTION_APP_IN_OUT".equals(act)) {
                // During the post-ACC-wake window, if stock BT Music (app_id=15) steals focus, snap back fast!
                long now = SystemClock.elapsedRealtime();
                int appId = CarBootWakeReceiver.readNumberExtra(intent.getExtras(), "extra_app_id", -1);
                if (appId == 15 && now < accWakeGuardUntilMs) {
                    mainHandler.removeCallbacks(returnToHomeIfGuardedRunnable);
                    mainHandler.postDelayed(returnToHomeIfGuardedRunnable, 200L);
                }
                return;
            }

            if ("com.nwd.ACTION_OS_SLEEP".equals(act)
                    || "com.nwd.action.ACTION_MCU_POWER_OFF".equals(act)
                    || Intent.ACTION_SCREEN_OFF.equals(act)
                    || Intent.ACTION_SHUTDOWN.equals(act)
                    || act.endsWith("QUICKBOOT_POWEROFF")
                    || low.contains("acc_off")
                    || low.contains("acc.off")
                    || low.endsWith(".accoff")) {
                wasAccOrScreenOff = true;
                onPowerOrScreenOff();
            } else if (Intent.ACTION_SCREEN_ON.equals(act)
                    || Intent.ACTION_USER_PRESENT.equals(act)
                    || "android.intent.action.QUICKBOOT_POWERON".equals(act)
                    || "com.htc.intent.action.QUICKBOOT_POWERON".equals(act)
                    || "android.intent.action.ACTION_BOOT_IPO".equals(act)
                    || "autochips.intent.action.QB_POWERON".equals(act)
                    || low.contains("acc_on")
                    || low.contains("acc.on")
                    || low.endsWith(".accon")) {
                boolean explicitAccOn = !Intent.ACTION_SCREEN_ON.equals(act) && !Intent.ACTION_USER_PRESENT.equals(act);
                boolean fromOff = wasAccOrScreenOff || explicitAccOn || checkDeepSleepWakeDelta();
                wasAccOrScreenOff = false;
                onPowerOrScreenOn();
                if (fromOff) {
                    armAccWakeHomeGuard();
                }
            }
        }
    };

    private final LocationListener locationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            if (loc == null) return;
            lastLat = loc.getLatitude();
            lastLon = loc.getLongitude();
            hasGpsCoords = true;
            float speedKmh = loc.hasSpeed() ? (loc.getSpeed() * 3.6f) : 0f;
            if (speedKmh < 1.2f) speedKmh = 0f; // Filter GPS drift when parked
            float bearing = loc.hasBearing() ? loc.getBearing() : 0f;
            String coords = String.format(Locale.US, "%.4f, %.4f", lastLat, lastLon);
            NativeBridge.nativeUpdateGps(speedKmh, bearing, true, coords);
            listener.onSystemStateUpdated();
            if (weatherSyncAllowed && !displayBlackout && isDeviceScreenInteractive()) {
                long elapsed = System.currentTimeMillis() - lastWeatherFetchMs;
                if (!weatherFetchedWithRealGps || elapsed >= WEATHER_SYNC_INTERVAL_MS) {
                    boolean upgradeGpsOnce = weatherSyncedOnce && !weatherFetchedWithRealGps;
                    refreshWeatherAsync(upgradeGpsOnce, false);
                    scheduleNextWeatherSync();
                }
            }
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    // Real Bluetooth Connected Device Telemetry (Battery % + HFP Cellular / BLE RSSI Signal)
    private static final String ACTION_BT_BATTERY_CHANGED = "android.bluetooth.device.action.BATTERY_LEVEL_CHANGED";
    private static final String EXTRA_BT_BATTERY_LEVEL = "android.bluetooth.device.extra.BATTERY_LEVEL";
    private static final String ACTION_HFP_CLIENT_AG_EVENT = "android.bluetooth.headsetclient.profile.action.AG_EVENT";
    private static final String ACTION_HFP_CLIENT_CONN_CHANGED = "android.bluetooth.headsetclient.profile.action.CONNECTION_STATE_CHANGED";
    private static final String EXTRA_HFP_CLIENT_BATTERY = "android.bluetooth.headsetclient.extra.BATTERY_LEVEL";
    private static final String EXTRA_HFP_CLIENT_SIGNAL = "android.bluetooth.headsetclient.extra.NETWORK_SIGNAL_STRENGTH";
    private static final String EXTRA_HFP_CLIENT_NET_STATUS = "android.bluetooth.headsetclient.extra.NETWORK_STATUS";
    private static final UUID UUID_BATTERY_SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_BATTERY_LEVEL_CHAR = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");

    private final ConcurrentHashMap<String, Integer> btBatteryByAddr = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> btHfpSignalByAddr = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> btRssiSignalByAddr = new ConcurrentHashMap<>();
    private static final long BT_CONNECTED_BANNER_MS = 1500L;
    private volatile boolean btTelemetryReceiverRegistered = false;
    private volatile boolean lastBtConnected = false;
    private volatile long btConnectedBannerUntilMs = 0L;
    private final Runnable btBannerEndRunnable = this::refreshBluetoothAsync;
    private volatile BluetoothProfile btHeadsetProxy;
    private volatile BluetoothProfile btA2dpProxy;
    private volatile BluetoothProfile btLeAudioProxy;
    private volatile BluetoothDevice lastStandardBtDevice;
    private volatile String lastStandardBtName = "";
    private volatile BluetoothGatt activeBtGatt;
    private volatile String lastGattProbeAddr = "";
    private volatile long lastGattProbeMs = 0L;
    private final Runnable closeBtGattTimeoutRunnable = this::closeActiveBtGatt;

    private final BluetoothProfile.ServiceListener btProfileListener = new BluetoothProfile.ServiceListener() {
        @Override
        public void onServiceConnected(int profile, BluetoothProfile proxy) {
            if (profile == BluetoothProfile.HEADSET) {
                btHeadsetProxy = proxy;
            } else if (profile == BluetoothProfile.A2DP) {
                btA2dpProxy = proxy;
            } else if (profile == 22) { // BluetoothProfile.LE_AUDIO (API 31+)
                btLeAudioProxy = proxy;
            }
            refreshBluetoothAsync();
        }

        @Override
        public void onServiceDisconnected(int profile) {
            if (profile == BluetoothProfile.HEADSET) {
                btHeadsetProxy = null;
            } else if (profile == BluetoothProfile.A2DP) {
                btA2dpProxy = null;
            } else if (profile == 22) {
                btLeAudioProxy = null;
            }
        }
    };

    private final BroadcastReceiver btTelemetryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            BluetoothDevice dev = null;
            try {
                dev = intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
            } catch (Throwable ignored) {}
            String addr = (dev != null) ? CarStereoBridge.normalizeMac(dev.getAddress()) : "";

            if (ACTION_BT_BATTERY_CHANGED.equals(act)) {
                int lvl = intent.getIntExtra(EXTRA_BT_BATTERY_LEVEL, -1);
                if (!addr.isEmpty()) {
                    if (lvl >= 0 && lvl <= 100) btBatteryByAddr.put(addr, lvl);
                    else btBatteryByAddr.remove(addr);
                }
                refreshBluetoothAsync();
            } else if (BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT.equals(act)) {
                boolean updated = false;
                int parsedBat = parseVendorHeadsetBattery(intent);
                if (parsedBat >= 0 && !addr.isEmpty()) {
                    btBatteryByAddr.put(addr, parsedBat);
                    updated = true;
                }
                int parsedSig = parseVendorHeadsetSignal(intent);
                if (parsedSig >= 0 && !addr.isEmpty()) {
                    btHfpSignalByAddr.put(addr, parsedSig);
                    updated = true;
                }
                if (updated) {
                    refreshBluetoothAsync();
                }
            } else if (ACTION_HFP_CLIENT_AG_EVENT.equals(act)) {
                boolean updated = false;
                if (intent.hasExtra(EXTRA_HFP_CLIENT_BATTERY)) {
                    int bLvl = intent.getIntExtra(EXTRA_HFP_CLIENT_BATTERY, -1);
                    if (bLvl >= 0 && bLvl <= 5 && !addr.isEmpty()) {
                        btBatteryByAddr.put(addr, bLvl * 20);
                        updated = true;
                    } else if (bLvl > 5 && bLvl <= 100 && !addr.isEmpty()) {
                        btBatteryByAddr.put(addr, bLvl);
                        updated = true;
                    }
                }
                if (intent.hasExtra(EXTRA_HFP_CLIENT_NET_STATUS)) {
                    int netSt = intent.getIntExtra(EXTRA_HFP_CLIENT_NET_STATUS, -1);
                    if (netSt == 0 && !addr.isEmpty()) {
                        btHfpSignalByAddr.put(addr, 0);
                        updated = true;
                    }
                }
                if (intent.hasExtra(EXTRA_HFP_CLIENT_SIGNAL)) {
                    int sLvl = intent.getIntExtra(EXTRA_HFP_CLIENT_SIGNAL, -1);
                    if (sLvl >= 0 && !addr.isEmpty()) {
                        btHfpSignalByAddr.put(addr, mapHfpSignalToBars(sLvl));
                        updated = true;
                    }
                }
                if (updated) {
                    refreshBluetoothAsync();
                }
            } else if (BluetoothAdapter.ACTION_STATE_CHANGED.equals(act)) {
                int btSt = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
                if (btSt == BluetoothAdapter.STATE_OFF || btSt == BluetoothAdapter.STATE_TURNING_OFF) {
                    lastStandardBtDevice = null;
                    lastStandardBtName = "";
                }
                refreshBluetoothAsync();
            } else if (BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED.equals(act)) {
                int connSt = intent.getIntExtra(BluetoothAdapter.EXTRA_CONNECTION_STATE, -1);
                if (connSt == BluetoothAdapter.STATE_CONNECTED && dev != null) {
                    rememberStandardBtDevice(dev);
                } else if (connSt == BluetoothAdapter.STATE_DISCONNECTED) {
                    if (dev == null || isSameBtDevice(lastStandardBtDevice, dev)) {
                        lastStandardBtDevice = null;
                        lastStandardBtName = "";
                    }
                }
                refreshBluetoothAsync();
            } else if (BluetoothDevice.ACTION_NAME_CHANGED.equals(act)) {
                if (dev != null && isSameBtDevice(lastStandardBtDevice, dev)) {
                    rememberStandardBtDevice(dev);
                }
                refreshBluetoothAsync();
            } else if (BluetoothDevice.ACTION_ACL_DISCONNECTED.equals(act)) {
                if (dev == null || isSameBtDevice(lastStandardBtDevice, dev)) {
                    lastStandardBtDevice = null;
                    lastStandardBtName = "";
                }
                if (!addr.isEmpty()) {
                    btBatteryByAddr.remove(addr);
                    btHfpSignalByAddr.remove(addr);
                    btRssiSignalByAddr.remove(addr);
                    if (addr.equals(lastGattProbeAddr)) {
                        lastGattProbeAddr = "";
                        lastGattProbeMs = 0L;
                    }
                }
                closeActiveBtGatt();
                refreshBluetoothAsync();
            } else if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(act)
                    || BluetoothDevice.ACTION_FOUND.equals(act)
                    || ACTION_HFP_CLIENT_CONN_CHANGED.equals(act)
                    || BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED.equals(act)
                    || BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(act)) {
                if (intent.hasExtra(BluetoothDevice.EXTRA_RSSI) && !addr.isEmpty()) {
                    short rssi = intent.getShortExtra(BluetoothDevice.EXTRA_RSSI, Short.MIN_VALUE);
                    if (rssi > Short.MIN_VALUE && rssi < 0) {
                        btRssiSignalByAddr.put(addr, mapRssiToBars(rssi));
                    }
                }
                int profState = intent.getIntExtra(BluetoothProfile.EXTRA_STATE, -1);
                if (BluetoothDevice.ACTION_ACL_CONNECTED.equals(act) && dev != null) {
                    rememberStandardBtDevice(dev);
                } else if (profState == BluetoothProfile.STATE_CONNECTED && dev != null) {
                    rememberStandardBtDevice(dev);
                } else if (profState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (dev == null || isSameBtDevice(lastStandardBtDevice, dev)) {
                        lastStandardBtDevice = null;
                        lastStandardBtName = "";
                    }
                    if (!addr.isEmpty()) {
                        btBatteryByAddr.remove(addr);
                        btHfpSignalByAddr.remove(addr);
                        btRssiSignalByAddr.remove(addr);
                    }
                }
                refreshBluetoothAsync();
            }
        }
    };

    // Real head-unit Wi-Fi signal tracker (Android 7.1 API 25 -> Android 16 API 36)
    private final WifiManager wifiManager;
    private final ConnectivityManager connectivityManager;
    private volatile boolean wifiReceiverRegistered = false;
    private volatile boolean wifiCallbackRegistered = false;
    private volatile boolean internetCallbackRegistered = false;
    private volatile boolean wifiCallbackConnected = false;
    private volatile int wifiCallbackRssi = Integer.MIN_VALUE;

    private final ConnectivityManager.NetworkCallback internetNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    if (weatherSyncAllowed && !displayBlackout && isDeviceScreenInteractive()) {
                        long elapsed = System.currentTimeMillis() - lastWeatherFetchMs;
                        if (!weatherSyncedOnce || lastWeatherFetchMs == 0L || elapsed >= WEATHER_SYNC_INTERVAL_MS) {
                            refreshWeatherAsync(false);
                        }
                    }
                }
            };

    private final BroadcastReceiver wifiStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (WifiManager.RSSI_CHANGED_ACTION.equals(act)) {
                int newRssi = intent.getIntExtra(WifiManager.EXTRA_NEW_RSSI, Integer.MIN_VALUE);
                if (newRssi > -127 && newRssi < 0) {
                    wifiCallbackRssi = newRssi;
                }
            }
            refreshWifiAsync();
        }
    };

    private final ConnectivityManager.NetworkCallback wifiNetworkCallback =
            new ConnectivityManager.NetworkCallback() {
                @Override
                public void onAvailable(Network network) {
                    wifiCallbackConnected = true;
                    carStereoBridge.onWifiConnected();
                    refreshWifiAsync();
                }

                @Override
                public void onCapabilitiesChanged(Network network, NetworkCapabilities caps) {
                    wifiCallbackConnected = true;
                    if (caps != null && Build.VERSION.SDK_INT >= 29) {
                        int sig = caps.getSignalStrength();
                        if (sig > -127 && sig < 0) {
                            wifiCallbackRssi = sig;
                        } else {
                            Object ti = caps.getTransportInfo();
                            if (ti instanceof WifiInfo) {
                                int rssi = ((WifiInfo) ti).getRssi();
                                if (rssi > -127 && rssi < 0) {
                                    wifiCallbackRssi = rssi;
                                }
                            }
                        }
                    }
                    refreshWifiAsync();
                }

                @Override
                public void onLost(Network network) {
                    wifiCallbackConnected = false;
                    wifiCallbackRssi = Integer.MIN_VALUE;
                    refreshWifiAsync();
                }
            };

    public SystemBridge(Context context, UpdateListener listener) {
        this.appCtx = context.getApplicationContext();
        this.listener = listener;
        this.audioManager = (AudioManager) appCtx.getSystemService(Context.AUDIO_SERVICE);
        this.launcherApps = (LauncherApps) appCtx.getSystemService(Context.LAUNCHER_APPS_SERVICE);
        this.locationManager = (LocationManager) appCtx.getSystemService(Context.LOCATION_SERVICE);
        this.wifiManager = (WifiManager) appCtx.getSystemService(Context.WIFI_SERVICE);
        this.connectivityManager = (ConnectivityManager) appCtx.getSystemService(Context.CONNECTIVITY_SERVICE);
        this.carStereoBridge = new CarStereoBridge(
                this.appCtx,
                this.audioManager,
                this.bgExec,
                this.mainHandler,
                new CarStereoBridge.Callback() {
                    @Override
                    public void onCarVolumeChanged(int volumePct) {
                        mainHandler.post(() -> {
                            NativeBridge.nativeUpdateVolume(volumePct);
                            listener.onSystemStateUpdated();
                        });
                    }

                    @Override
                    public void onCarBtTelemetryUpdated() {
                        refreshBluetoothAsync();
                    }

                    @Override
                    public void onCarOemMediaUpdated(
                            String title,
                            String artist,
                            String album,
                            String pkg,
                            boolean playing,
                            long positionMs,
                            long durationMs) {
                        mainHandler.post(() -> {
                            if ((title == null || title.isEmpty()) && !playing) {
                                bcTitle = "";
                                bcArtist = "";
                                bcAlbum = "";
                                bcPackage = "";
                                bcPlaying = false;
                                bcDurationMs = 0L;
                                bcPositionMs = 0L;
                            } else {
                                if (title != null && !title.isEmpty()) bcTitle = title;
                                if (artist != null) bcArtist = artist;
                                if (album != null) bcAlbum = album;
                                if (pkg != null && !pkg.isEmpty()) bcPackage = pkg;
                                bcPlaying = playing;
                                if (durationMs > 0L) bcDurationMs = durationMs;
                                if (positionMs >= 0L) {
                                    bcPositionMs = positionMs;
                                    bcUpdateElapsedMs = SystemClock.elapsedRealtime();
                                }
                            }
                            if (activeMediaController == null
                                    || (playing && !isStatePlaying(activeMediaController.getPlaybackState()))) {
                                pushCurrentMediaState();
                            }
                        });
                    }

                    @Override
                    public void onCarOemCallUpdated(String display, String dateStr, int callType) {
                        mainHandler.post(() -> {
                            if (display == null || display.trim().isEmpty()) {
                                NativeBridge.nativeUpdateLastCall("", "", 0);
                                listener.onSystemStateUpdated();
                                return;
                            }
                            if (!lastBtConnected
                                    || (callType != 1 && callType != 2)
                                    || !CarStereoBridge.isValidCallDisplay(display)) {
                                return;
                            }
                            // Prefer fresher Phone Bridge live CallLog over untimestamped OEM PBAP rows
                            PhoneBridgeReceiver.Snapshot br = carStereoBridge.getPhoneBridgeSnapshot();
                            if (br.fresh && CarStereoBridge.isValidCallDisplay(br.callDisplay)
                                    && (dateStr == null || dateStr.trim().isEmpty())) {
                                return;
                            }
                            NativeBridge.nativeUpdateLastCall(display, dateStr == null ? "" : dateStr, callType);
                            listener.onSystemStateUpdated();
                        });
                    }
                });

        CarNotificationListener.setCallback(() -> mainHandler.post(() -> {
            refreshMediaController();
            refreshBluetoothAsync();
        }));

        this.otaUpdater = new GitHubOtaUpdater(this.appCtx, (st, prog, curVer, latVer, msg) ->
                mainHandler.post(() -> {
                    NativeBridge.nativeUpdateOta(st, prog, curVer, latVer, msg);
                    listener.onSystemStateUpdated();
                }));

        this.localTelemetry = EditionConfig.IS_CAR_STEREO
                ? null
                : new LocalDeviceTelemetry(this.appCtx, this::refreshBluetoothAsync);

        this.overVolume = EditionConfig.IS_CAR_STEREO
                ? null
                : new OverVolumeController(this.appCtx, this.audioManager, normalPct ->
                        mainHandler.post(() -> {
                            NativeBridge.nativeUpdateVolume(normalPct);
                            listener.onSystemStateUpdated();
                        }));
    }

    public void setKnownBtPackages(String btPhonePkg, String btMusicPkg) {
        carStereoBridge.setKnownBtPackages(btPhonePkg, btMusicPkg);
    }

    public List<AppEntry> getInstalledApps() {
        return installedApps;
    }

    public void start() {
        isResumed = true;
        displayBlackout = false;
        registerLauncherAppsCallback();
        loadInstalledAppsAsync();
        initAudioEffects();
        if (overVolume != null) {
            overVolume.start(eq13Engine);
            NativeBridge.nativeSetDetectedOverVolumeMax(overVolume.getDetectedMaxPct());
        }
        registerPowerAndAccReceiver();
        registerMediaBroadcastReceiver();
        registerBluetoothTelemetryReceiver();
        registerWifiTrackers();
        initBluetoothProfiles();
        if (EditionConfig.IS_CAR_STEREO) {
            carStereoBridge.start();
        } else if (localTelemetry != null) {
            localTelemetry.start(bgExec);
        }
        ensureSessionsListenerRegistered();
        refreshMediaController();
        refreshBluetoothAsync();
        refreshWifiAsync();
        refreshLastCallAsync();
        startLocationUpdates();
        startWeatherSync(true);
        syncVolumeToRust(false);
        otaUpdater.pushCurrentState();
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        mainHandler.postDelayed(otaAutoCheckRunnable, 12_000L);
    }

    public void resume() {
        isResumed = true;
        displayBlackout = false;
        if (EditionConfig.IS_CAR_STEREO) {
            if (checkDeepSleepWakeDelta() || wasAccOrScreenOff) {
                wasAccOrScreenOff = false;
                armAccWakeHomeGuard();
            }
        }
        loadInstalledAppsAsync();
        if (EditionConfig.IS_CAR_STEREO) {
            carStereoBridge.onLauncherResume();
            carStereoBridge.initCarSinkProfiles();
            carStereoBridge.refreshNwdStateAsync();
        } else if (localTelemetry != null) {
            bgExec.execute(localTelemetry::refreshNow);
        }
        ensureSessionsListenerRegistered();
        refreshMediaController();
        refreshBluetoothAsync();
        refreshWifiAsync();
        refreshLastCallAsync();
        if (isDeviceScreenInteractive()) {
            weatherSyncAllowed = true;
            startLocationUpdates();
            scheduleNextWeatherSync();
            if (!weatherSyncedOnce
                    || lastWeatherFetchMs == 0L
                    || (System.currentTimeMillis() - lastWeatherFetchMs) >= WEATHER_SYNC_INTERVAL_MS) {
                refreshWeatherAsync(false);
            }
            mainHandler.removeCallbacks(otaAutoCheckRunnable);
            mainHandler.postDelayed(otaAutoCheckRunnable, 12_000L);
        }
    }

    public void triggerOtaAction(android.app.Activity activity) {
        clearAccWakeGuard();
        otaUpdater.onUserTrigger(activity);
    }

    public void onActivityResumedOta(android.app.Activity activity) {
        otaUpdater.onActivityResumed(activity);
    }

    public void refreshLocalTelemetryNow() {
        if (localTelemetry != null) {
            bgExec.execute(() -> {
                localTelemetry.refreshNow();
                refreshBluetoothAsync();
            });
        }
    }

    public void pause() {
        isResumed = false;
        mainHandler.removeCallbacks(mediaProgressTicker);
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        closeActiveBtGatt();
        if (!isDeviceScreenInteractive()) {
            wasAccOrScreenOff = true;
            if (EditionConfig.IS_CAR_STEREO) {
                carStereoBridge.onLauncherPause();
            }
            onPowerOrScreenOff();
            return;
        }
        if (!EditionConfig.IS_CAR_STEREO) {
            return;
        }
        if (checkDeepSleepWakeDelta() || wasAccOrScreenOff) {
            // Head unit just woke from ACC OFF / deep sleep and immediately pushed BT Music on top of DriveOS!
            wasAccOrScreenOff = false;
            armAccWakeHomeGuard();
            return;
        }
        if (SystemClock.elapsedRealtime() < accWakeGuardUntilMs && accWakeReturnAttempts < ACC_WAKE_MAX_ATTEMPTS) {
            // An OEM app (such as com.nwd.bt.music) stole focus right after ACC ON -> snap back fast!
            mainHandler.removeCallbacks(returnToHomeIfGuardedRunnable);
            mainHandler.postDelayed(returnToHomeIfGuardedRunnable, 200L);
        }
    }

    /**
     * Detects Linux/Android deep sleep (ACC OFF standby) via elapsedRealtime() - uptimeMillis() jump,
     * catching wakes even on OEM head units that drop or rename ACC broadcasts.
     */
    private boolean checkDeepSleepWakeDelta() {
        long sleepNow = Math.max(0L, SystemClock.elapsedRealtime() - SystemClock.uptimeMillis());
        long prev = lastObservedDeepSleepMs;
        lastObservedDeepSleepMs = sleepNow;
        return prev >= 0L && (sleepNow - prev) >= 3_000L;
    }

    public void armAccWakeHomeGuard() {
        if (!EditionConfig.IS_CAR_STEREO) return;
        long now = SystemClock.elapsedRealtime();
        lastObservedDeepSleepMs = Math.max(0L, now - SystemClock.uptimeMillis());
        lastAccWakeElapsedMs = now;
        accWakeGuardUntilMs = Math.max(accWakeGuardUntilMs, now + ACC_WAKE_GUARD_WINDOW_MS);
        accWakeReturnAttempts = 0;
        mainHandler.removeCallbacks(returnToHomeIfGuardedRunnable);
        mainHandler.postDelayed(returnToHomeIfGuardedRunnable, isResumed ? 450L : 200L);
    }

    private void extendAccWakeHomeGuard(long extraMs) {
        long now = SystemClock.elapsedRealtime();
        lastAccWakeElapsedMs = now;
        accWakeGuardUntilMs = Math.max(accWakeGuardUntilMs, now + extraMs);
        accWakeReturnAttempts = Math.min(accWakeReturnAttempts, ACC_WAKE_MAX_ATTEMPTS - 4);
        mainHandler.removeCallbacks(returnToHomeIfGuardedRunnable);
        mainHandler.postDelayed(returnToHomeIfGuardedRunnable, isResumed ? 400L : 200L);
    }

    public void clearAccWakeGuard() {
        accWakeGuardUntilMs = 0L;
        wasAccOrScreenOff = false;
        lastObservedDeepSleepMs = Math.max(0L, SystemClock.elapsedRealtime() - SystemClock.uptimeMillis());
        mainHandler.removeCallbacks(returnToHomeIfGuardedRunnable);
    }

    private void bringLauncherHome() {
        CarBootWakeReceiver.bringDriveOsHome(appCtx, carStereoBridge.isNwdPlatform());
    }

    public void onDisplayBlackoutChanged(boolean blackout) {
        displayBlackout = blackout;
        if (blackout) {
            mainHandler.removeCallbacks(mediaProgressTicker);
            closeActiveBtGatt();
            if (EditionConfig.IS_CAR_STEREO) {
                carStereoBridge.onLauncherPause();
            }
            stopWeatherSync();
            pauseLocationUpdates();
        } else if (isDeviceScreenInteractive()) {
            if (EditionConfig.IS_CAR_STEREO) {
                carStereoBridge.onLauncherResume();
            }
            weatherSyncAllowed = true;
            startLocationUpdates();
            scheduleNextWeatherSync();
            if (!weatherSyncedOnce
                    || lastWeatherFetchMs == 0L
                    || (System.currentTimeMillis() - lastWeatherFetchMs) >= WEATHER_SYNC_INTERVAL_MS) {
                refreshWeatherAsync(false);
            }
            pushCurrentMediaState();
            refreshBluetoothAsync();
            refreshWifiAsync();
        }
    }

    public void destroy() {
        isResumed = false;
        accWakeGuardUntilMs = 0L;
        mainHandler.removeCallbacks(mediaProgressTicker);
        mainHandler.removeCallbacks(delayedAppsRefreshRunnable);
        mainHandler.removeCallbacks(returnToHomeIfGuardedRunnable);
        mainHandler.removeCallbacks(btBannerEndRunnable);
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        otaUpdater.destroy();
        if (localTelemetry != null) {
            localTelemetry.stop();
        }
        if (overVolume != null) {
            overVolume.release();
        }
        closeActiveBtGatt();
        stopWeatherSync();
        pauseLocationUpdates();
        carStereoBridge.destroy();
        unregisterLauncherAppsCallback();
        unregisterPowerAndAccReceiver();
        unregisterMediaBroadcastReceiver();
        unregisterBluetoothTelemetryReceiver();
        unregisterWifiTrackers();
        closeBluetoothProfiles();
        unregisterSessionsListener();
        detachAllMediaControllers();
        releaseAudioEffects();
        bgExec.shutdownNow();
        iconExec.shutdownNow();
    }

    // -------------------------------------------------------------------------
    // App Discovery & Bounded LRU Icon Cache
    // -------------------------------------------------------------------------

    private void registerLauncherAppsCallback() {
        if (launcherAppsCallbackRegistered || launcherApps == null) return;
        try {
            launcherApps.registerCallback(launcherAppsCallback, mainHandler);
            launcherAppsCallbackRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterLauncherAppsCallback() {
        if (!launcherAppsCallbackRegistered || launcherApps == null) return;
        try {
            launcherApps.unregisterCallback(launcherAppsCallback);
        } catch (Throwable ignored) {}
        launcherAppsCallbackRegistered = false;
    }

    /**
     * Adds every launcher icon of one package. The activity that a plain package launch opens keeps the bare
     * package name as its id (so saved slots stay valid); any further icon gets a "package/activity" id.
     * Head units often ship one APK with several icons, e.g. CarPlay, Android Auto and AirPlay on iMotor.
     */
    private static void addLauncherEntries(
            PackageManager pm, String pkg, List<LauncherActivityInfo> infos, HashMap<String, AppEntry> found) {
        ComponentName main = null;
        if (infos.size() > 1) {
            try {
                Intent li = pm.getLaunchIntentForPackage(pkg);
                if (li != null) main = li.getComponent();
            } catch (Throwable ignored) {}
        }
        LauncherActivityInfo first = infos.get(0);
        for (LauncherActivityInfo info : infos) {
            if (info.getComponentName().equals(main)) {
                first = info;
                break;
            }
        }
        HashSet<String> labels = new HashSet<>();
        String lbl = launcherLabel(first.getLabel(), pkg);
        labels.add(lbl);
        boolean isSys = (first.getApplicationInfo().flags & ApplicationInfo.FLAG_SYSTEM) != 0;
        found.put(pkg, new AppEntry(pkg, lbl, isSys));
        for (LauncherActivityInfo info : infos) {
            if (info == first) continue;
            String extraLbl = launcherLabel(info.getLabel(), pkg);
            if (!labels.add(extraLbl)) continue; // alias of an icon already listed
            String id = pkg + "/" + info.getComponentName().getClassName();
            found.put(id, new AppEntry(id, extraLbl, isSys));
        }
    }

    private static String launcherLabel(CharSequence label, String fallback) {
        String s = label != null ? label.toString().trim() : "";
        return s.isEmpty() ? fallback : s;
    }

    /** Returns the activity of a "package/activity" app id, or null for a plain package name. */
    private static ComponentName componentOf(String appId) {
        int slash = appId.indexOf('/');
        if (slash <= 0 || slash == appId.length() - 1) return null;
        return new ComponentName(appId.substring(0, slash), appId.substring(slash + 1));
    }

    public void loadInstalledAppsAsync() {
        bgExec.execute(() -> {
            PackageManager pm = appCtx.getPackageManager();
            String selfPkg = appCtx.getPackageName();
            HashMap<String, AppEntry> found = new HashMap<>();

            // 1. Official Android LauncherApps API (discovers newly installed apps reliably across Android 7.1-16)
            if (launcherApps != null) {
                try {
                    List<LauncherActivityInfo> laList = launcherApps.getActivityList(null, Process.myUserHandle());
                    if (laList != null) {
                        HashMap<String, List<LauncherActivityInfo>> byPkg = new HashMap<>();
                        for (LauncherActivityInfo info : laList) {
                            if (info == null || info.getApplicationInfo() == null) continue;
                            String pkg = info.getApplicationInfo().packageName;
                            if (pkg == null || pkg.equals(selfPkg)) continue;
                            List<LauncherActivityInfo> group = byPkg.get(pkg);
                            if (group == null) {
                                group = new ArrayList<>();
                                byPkg.put(pkg, group);
                            }
                            group.add(info);
                        }
                        for (Map.Entry<String, List<LauncherActivityInfo>> e : byPkg.entrySet()) {
                            addLauncherEntries(pm, e.getKey(), e.getValue(), found);
                        }
                    }
                } catch (Throwable ignored) {}
            }

            // 2. Standard CATEGORY_LAUNCHER apps (MATCH_ALL ensures freshly installed APKs are never hidden)
            try {
                Intent mainIntent = new Intent(Intent.ACTION_MAIN, null);
                mainIntent.addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> list = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_ALL);
                if (list != null) {
                    for (ResolveInfo ri : list) {
                        if (ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (pkg == null || pkg.equals(selfPkg) || found.containsKey(pkg)) continue;
                        CharSequence lblCs = ri.loadLabel(pm);
                        String lbl = lblCs != null ? lblCs.toString().trim() : pkg;
                        if (lbl.isEmpty()) lbl = pkg;
                        boolean isSys = (ri.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                        found.put(pkg, new AppEntry(pkg, lbl, isSys));
                    }
                }
            } catch (Throwable ignored) {}

            // 3. Also discover Android TV / Car Leanback launcher apps installed on head units
            try {
                Intent leanbackIntent = new Intent(Intent.ACTION_MAIN, null);
                leanbackIntent.addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER);
                List<ResolveInfo> lbList = pm.queryIntentActivities(leanbackIntent, PackageManager.MATCH_ALL);
                if (lbList != null) {
                    for (ResolveInfo ri : lbList) {
                        if (ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (pkg == null || pkg.equals(selfPkg) || found.containsKey(pkg)) continue;
                        CharSequence lblCs = ri.loadLabel(pm);
                        String lbl = lblCs != null ? lblCs.toString().trim() : pkg;
                        if (lbl.isEmpty()) lbl = pkg;
                        boolean isSys = (ri.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                        found.put(pkg, new AppEntry(pkg, lbl, isSys));
                    }
                }
            } catch (Throwable ignored) {}

            // 4. Also discover hidden OEM DSP / Equalizer Control Panels!
            try {
                Intent eqIntent = new Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL);
                List<ResolveInfo> eqList = pm.queryIntentActivities(eqIntent, 0);
                if (eqList != null) {
                    for (ResolveInfo ri : eqList) {
                        if (ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (pkg == null || pkg.equals(selfPkg) || found.containsKey(pkg)) continue;
                        CharSequence lblCs = ri.loadLabel(pm);
                        String lbl = lblCs != null ? lblCs.toString().trim() : "System EQ";
                        found.put(pkg, new AppEntry(pkg, lbl, true));
                    }
                }
            } catch (Throwable ignored) {}

            List<AppEntry> sorted = new ArrayList<>(found.values());
            Collections.sort(sorted, new Comparator<AppEntry>() {
                @Override
                public int compare(AppEntry a, AppEntry b) {
                    return a.label.compareToIgnoreCase(b.label);
                }
            });

            StringBuilder sb = new StringBuilder(sorted.size() * 40);
            for (AppEntry e : sorted) {
                sb.append(e.packageName.replace('\t', ' ').replace('\n', ' '))
                  .append('\t')
                  .append(e.label.replace('\t', ' ').replace('\n', ' '))
                  .append('\t')
                  .append(e.isSystem ? '1' : '0')
                  .append('\n');
            }
            String serialized = sb.toString();
            if (serialized.equals(lastAppsSerialized) && !installedApps.isEmpty()) {
                return;
            }
            lastAppsSerialized = serialized;

            synchronized (appMap) {
                appMap.clear();
                for (AppEntry e : sorted) appMap.put(e.packageName, e);
            }
            installedApps = sorted;
            NativeBridge.nativeSetInstalledApps(serialized);

            mainHandler.post(listener::onAppsLoaded);
        });
    }

    /**
     * Non-blocking icon getter: returns cached downsampled Bitmap immediately if present,
     * or schedules background decode and triggers a redraw once ready.
     */
    public void prewarmIcons(String[] pkgs) {
        if (pkgs == null) return;
        for (String pkg : pkgs) {
            if (pkg != null && !pkg.isEmpty() && !pkg.startsWith("internal://")) {
                getAppIcon(pkg);
            }
        }
    }

    public Bitmap getAppIcon(final String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.startsWith("internal://")) {
            return null;
        }
        Bitmap cached = iconCache.get(pkg);
        if (cached != null) return cached;

        if (iconLoading.add(pkg)) {
            iconExec.execute(() -> {
                try {
                    PackageManager pm = appCtx.getPackageManager();
                    Drawable d = null;
                    ComponentName comp = componentOf(pkg);
                    try {
                        if (comp != null) {
                            d = pm.getActivityIcon(comp);
                        } else {
                            Intent li = pm.getLaunchIntentForPackage(pkg);
                            if (li != null && li.getComponent() != null) {
                                d = pm.getActivityIcon(li.getComponent());
                            }
                        }
                    } catch (Throwable ignored) {}
                    if (d == null) {
                        d = pm.getApplicationIcon(comp != null ? comp.getPackageName() : pkg);
                    }
                    Bitmap bmp = drawableToSmallBitmap(d, 192);
                    if (bmp != null) {
                        iconCache.put(pkg, bmp);
                        mainHandler.post(listener::onSystemStateUpdated);
                    }
                } catch (Throwable ignored) {
                } finally {
                    iconLoading.remove(pkg);
                }
            });
        }
        return null;
    }

    private static Bitmap drawableToSmallBitmap(Drawable d, int sizePx) {
        if (d == null) return null;
        if (d instanceof BitmapDrawable) {
            Bitmap src = ((BitmapDrawable) d).getBitmap();
            if (src != null && !src.isRecycled()) {
                if (src.getWidth() <= sizePx && src.getHeight() <= sizePx) {
                    return src;
                }
                return Bitmap.createScaledBitmap(src, sizePx, sizePx, true);
            }
        }
        Bitmap bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        d.setBounds(0, 0, sizePx, sizePx);
        d.draw(c);
        return bmp;
    }

    // -------------------------------------------------------------------------
    // App / DSP / Map / Phone / Voice Launching
    // -------------------------------------------------------------------------

    public boolean launchPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        clearAccWakeGuard();
        ComponentName comp = componentOf(pkg);
        if (comp != null) {
            try {
                Intent i = Intent.makeMainActivity(comp);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                appCtx.startActivity(i);
                return true;
            } catch (Throwable ignored) {}
            pkg = comp.getPackageName(); // activity gone after a firmware update: open the app itself
        }
        try {
            PackageManager pm = appCtx.getPackageManager();
            Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) {
                i = pm.getLeanbackLaunchIntentForPackage(pkg);
            }
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(i);
                return true;
            }
        } catch (Throwable ignored) {}
        if (launcherApps != null) {
            try {
                List<LauncherActivityInfo> list = launcherApps.getActivityList(pkg, Process.myUserHandle());
                if (list != null && !list.isEmpty()) {
                    launcherApps.startMainActivity(
                            list.get(0).getComponentName(),
                            Process.myUserHandle(),
                            null,
                            null);
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    /**
     * Launches the Android Head Unit's native DSP / Equalizer app!
     * Tries: (1) Configured/auto-detected package launcher intent,
     *        (2) Configured package via DISPLAY_AUDIO_EFFECT_CONTROL_PANEL,
     *        (3) Generic Android DISPLAY_AUDIO_EFFECT_CONTROL_PANEL,
     *        (4) Android Sound Settings fallback.
     */
    public boolean launchDspApp(String dspPkg) {
        clearAccWakeGuard();
        if (dspPkg != null && !dspPkg.isEmpty()) {
            if (launchPackage(dspPkg)) {
                return true;
            }
            try {
                Intent eq = new Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL);
                eq.setPackage(dspPkg);
                eq.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, appCtx.getPackageName());
                eq.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
                eq.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
                eq.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(eq);
                return true;
            } catch (Throwable ignored) {}
        }

        // Generic Android DSP/EQ Control Panel intent (opens MusicFX / SoundAlive / Dolby / OEM EQ)
        try {
            Intent eq = new Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL);
            eq.putExtra(AudioEffect.EXTRA_PACKAGE_NAME, appCtx.getPackageName());
            eq.putExtra(AudioEffect.EXTRA_AUDIO_SESSION, 0);
            eq.putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC);
            eq.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(eq);
            return true;
        } catch (Throwable ignored) {}

        return false;
    }

    public boolean launchMapApp(String mapPkg) {
        clearAccWakeGuard();
        if (mapPkg != null && !mapPkg.isEmpty() && launchPackage(mapPkg)) {
            return true;
        }
        try {
            Intent geo = new Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q="));
            geo.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(geo);
            return true;
        } catch (Throwable ignored) {}
        return false;
    }

    public void launchVoice(String voicePkg) {
        clearAccWakeGuard();
        try {
            Intent i = new Intent(Intent.ACTION_VOICE_COMMAND);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
            return;
        } catch (Throwable ignored) {}
        try {
            Intent i = new Intent(Intent.ACTION_ASSIST);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
            return;
        } catch (Throwable ignored) {}
        if (voicePkg != null && !voicePkg.isEmpty()) {
            launchPackage(voicePkg);
        }
    }

    public void launchPhone(String phonePkg) {
        clearAccWakeGuard();
        if (phonePkg != null && !phonePkg.isEmpty() && launchPackage(phonePkg)) {
            return;
        }
        String carBtPkg = carStereoBridge.getActiveBtPhonePackage();
        if (carBtPkg != null && !carBtPkg.isEmpty() && launchPackage(carBtPkg)) {
            return;
        }
        try {
            Intent i = new Intent(Intent.ACTION_DIAL);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    public void openBluetoothAppOrSettings(String btPhonePkg) {
        clearAccWakeGuard();
        if (!EditionConfig.IS_CAR_STEREO) {
            openBluetoothSettings();
            return;
        }
        if (btPhonePkg != null && !btPhonePkg.isEmpty() && launchPackage(btPhonePkg)) {
            return;
        }
        String carBtPkg = carStereoBridge.getActiveBtPhonePackage();
        if (carBtPkg != null && !carBtPkg.isEmpty() && launchPackage(carBtPkg)) {
            return;
        }
        openBluetoothSettings();
    }

    public void openBluetoothSettings() {
        clearAccWakeGuard();
        try {
            Intent i = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    public void openWifiSettings() {
        clearAccWakeGuard();
        try {
            Intent i = new Intent(Settings.ACTION_WIFI_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {
            openSystemSettings();
        }
    }

    public void openHomeSettings() {
        clearAccWakeGuard();
        try {
            Intent i = new Intent(Settings.ACTION_HOME_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {
            openSystemSettings();
        }
    }

    public void openNotificationAccessSettings() {
        clearAccWakeGuard();
        try {
            Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {
            openSystemSettings();
        }
    }

    public void openSystemSettings() {
        clearAccWakeGuard();
        try {
            Intent i = new Intent(Settings.ACTION_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    public void openAccessibilitySettings() {
        clearAccWakeGuard();
        try {
            Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {
            openSystemSettings();
        }
    }

    public void openRecentApps() {
        clearAccWakeGuard();
        if (CarAccessibilityService.openRecents()) {
            return;
        }
        mainHandler.post(() -> {
            try {
                Toast.makeText(
                        appCtx,
                        "Enable 'DriveOS Recent Apps' in Accessibility",
                        Toast.LENGTH_LONG).show();
            } catch (Throwable ignored) {}
        });
        openAccessibilitySettings();
    }

    // -------------------------------------------------------------------------
    // Volume & Hardware Equalizer (Page 2)
    // -------------------------------------------------------------------------

    public void adjustVolume(boolean up) {
        try {
            if (!EditionConfig.IS_CAR_STEREO && overVolume != null) {
                int pct = overVolume.adjustVolume(up, eq13Engine);
                if (pct >= 0) {
                    NativeBridge.nativeUpdateVolume(pct);
                    listener.onSystemStateUpdated();
                }
                return;
            }
            if (!EditionConfig.IS_CAR_STEREO && audioManager != null) {
                int dir = up ? AudioManager.ADJUST_RAISE : AudioManager.ADJUST_LOWER;
                // Flag 0 hides Android's System UI volume popup; DriveOS renders its own clean top-center VOL OSD
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, dir, 0);
                int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                NativeBridge.nativeUpdateVolume(Math.round((cur * 100f) / max));
                listener.onSystemStateUpdated();
                return;
            }
            int pct = carStereoBridge.adjustVolume(up);
            if (pct >= 0) {
                NativeBridge.nativeUpdateVolume(pct);
                listener.onSystemStateUpdated();
            } else {
                syncVolumeToRust(true);
            }
        } catch (Throwable ignored) {}
    }

    public void setOverVolumeMaxPct(int maxPct) {
        if (overVolume != null) {
            overVolume.setEffectiveMaxPct(maxPct, eq13Engine);
        }
    }

    private void syncVolumeToRust(boolean notify) {
        try {
            int pct = carStereoBridge.getCurrentVolumePct();
            if (pct >= 0 && notify) {
                NativeBridge.nativeUpdateVolume(pct);
                listener.onSystemStateUpdated();
            }
        } catch (Throwable ignored) {}
    }

    private void initAudioEffects() {
        if (Build.VERSION.SDK_INT >= 28) {
            eq13Engine = Api28EqHelper.tryCreate();
        }
        if (eq13Engine == null) {
            try {
                equalizer = new Equalizer(0, 0);
                equalizer.setEnabled(true);
            } catch (Throwable ignored) {
                equalizer = null;
            }
        }
        try {
            bassBoost = new BassBoost(0, 0);
            bassBoost.setEnabled(true);
        } catch (Throwable ignored) {
            bassBoost = null;
        }
        try {
            virtualizer = new Virtualizer(0, 0);
            virtualizer.setEnabled(true);
        } catch (Throwable ignored) {
            virtualizer = null;
        }
    }

    public void applyEqParams(String csv) {
        if (csv == null || csv.isEmpty()) return;
        String[] parts = csv.split(",");
        if (parts.length < 7) return;
        try {
            float[] gainsDb = new float[13];
            int bassIdx;
            int virtIdx;
            if (parts.length >= 15) {
                for (int i = 0; i < 13; i++) {
                    int val = Math.max(-100, Math.min(100, Integer.parseInt(parts[i].trim())));
                    gainsDb[i] = val * 0.12f; // -12dB .. +12dB
                }
                bassIdx = 13;
                virtIdx = 14;
            } else {
                // Legacy 5-band fallback
                float[] old = new float[5];
                for (int i = 0; i < 5; i++) {
                    int val = Math.max(-100, Math.min(100, Integer.parseInt(parts[i].trim())));
                    old[i] = val * 0.12f;
                }
                for (int i = 0; i < 13; i++) {
                    float pos = i * 4f / 12f;
                    int lo = Math.min(4, (int) Math.floor(pos));
                    int hi = Math.min(4, lo + 1);
                    float frac = pos - lo;
                    gainsDb[i] = old[lo] + (old[hi] - old[lo]) * frac;
                }
                bassIdx = 5;
                virtIdx = 6;
            }

            if (eq13Engine != null && Build.VERSION.SDK_INT >= 28) {
                ((Api28EqHelper) eq13Engine).applyGainsDb(gainsDb);
            } else if (equalizer != null) {
                short bands = equalizer.getNumberOfBands();
                short[] range = equalizer.getBandLevelRange();
                short minLvl = range[0];
                short maxLvl = range[1];
                for (short b = 0; b < bands; b++) {
                    float freqHz = Math.max(20f, equalizer.getCenterFreq(b) / 1000f);
                    float db = sampleEq13AtFreqHz(gainsDb, freqHz);
                    float norm = Math.max(0f, Math.min(1f, (db + 12f) / 24f));
                    short target = (short) (minLvl + Math.round(norm * (maxLvl - minLvl)));
                    equalizer.setBandLevel(b, target);
                }
            }

            if (bassBoost != null && bassBoost.getStrengthSupported()) {
                int bass = Integer.parseInt(parts[bassIdx].trim()); // 0..100
                bassBoost.setStrength((short) Math.max(0, Math.min(1000, bass * 10)));
            }
            if (virtualizer != null && virtualizer.getStrengthSupported()) {
                int virt = Integer.parseInt(parts[virtIdx].trim()); // 0..100
                virtualizer.setStrength((short) Math.max(0, Math.min(1000, virt * 10)));
            }
        } catch (Throwable ignored) {}
    }

    private static float sampleEq13AtFreqHz(float[] gainsDb, float freqHz) {
        if (freqHz <= EQ13_CENTERS_HZ[0]) return gainsDb[0];
        int last = EQ13_CENTERS_HZ.length - 1;
        if (freqHz >= EQ13_CENTERS_HZ[last]) return gainsDb[last];
        double logF = Math.log(freqHz);
        for (int i = 0; i < last; i++) {
            if (freqHz <= EQ13_CENTERS_HZ[i + 1]) {
                double l0 = Math.log(EQ13_CENTERS_HZ[i]);
                double l1 = Math.log(EQ13_CENTERS_HZ[i + 1]);
                float t = (float) ((logF - l0) / Math.max(1e-6, l1 - l0));
                return gainsDb[i] + (gainsDb[i + 1] - gainsDb[i]) * t;
            }
        }
        return gainsDb[last];
    }

    private void releaseAudioEffects() {
        if (eq13Engine != null && Build.VERSION.SDK_INT >= 28) {
            try { ((Api28EqHelper) eq13Engine).release(); } catch (Throwable ignored) {}
            eq13Engine = null;
        }
        try { if (equalizer != null) equalizer.release(); } catch (Throwable ignored) {}
        try { if (bassBoost != null) bassBoost.release(); } catch (Throwable ignored) {}
        try { if (virtualizer != null) virtualizer.release(); } catch (Throwable ignored) {}
        equalizer = null;
        bassBoost = null;
        virtualizer = null;
    }

    // -------------------------------------------------------------------------
    // Universal Media Now Playing (ALL Apps: MediaSession + Notification + Broadcast)
    // -------------------------------------------------------------------------

    public boolean isNotificationAccessEnabled() {
        if (CarNotificationListener.isConnected()) return true;
        try {
            String flat = Settings.Secure.getString(appCtx.getContentResolver(), "enabled_notification_listeners");
            return flat != null && flat.contains(appCtx.getPackageName());
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void registerMediaBroadcastReceiver() {
        if (mediaBroadcastRegistered) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction("com.android.music.metachanged");
            f.addAction("com.android.music.playstatechanged");
            f.addAction("com.android.music.playbackcomplete");
            f.addAction("com.spotify.music.metadatachanged");
            f.addAction("com.spotify.music.playbackstatechanged");
            f.addAction("com.htc.music.metachanged");
            f.addAction("com.miui.player.metachanged");
            f.addAction("com.sec.android.app.music.metachanged");
            f.addAction("com.amazon.mp3.metachanged");
            f.addAction("com.andrew.apollo.metachanged");
            f.addAction("fm.last.android.metachanged");
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(mediaBroadcastReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(mediaBroadcastReceiver, f);
            }
            mediaBroadcastRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterMediaBroadcastReceiver() {
        if (!mediaBroadcastRegistered) return;
        try {
            appCtx.unregisterReceiver(mediaBroadcastReceiver);
        } catch (Throwable ignored) {}
        mediaBroadcastRegistered = false;
    }

    private void ensureSessionsListenerRegistered() {
        if (sessionsListenerRegistered) return;
        try {
            if (mediaSessionManager == null) {
                mediaSessionManager = (MediaSessionManager) appCtx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            }
            if (mediaSessionManager == null) return;
            ComponentName cn = new ComponentName(appCtx, CarNotificationListener.class);
            mediaSessionManager.addOnActiveSessionsChangedListener(sessionsChangedListener, cn, mainHandler);
            sessionsListenerRegistered = true;
        } catch (SecurityException ignored) {
            // Notification access not yet granted
        } catch (Throwable ignored) {}
    }

    private void unregisterSessionsListener() {
        if (!sessionsListenerRegistered || mediaSessionManager == null) return;
        try {
            mediaSessionManager.removeOnActiveSessionsChangedListener(sessionsChangedListener);
        } catch (Throwable ignored) {}
        sessionsListenerRegistered = false;
    }

    public void refreshMediaController() {
        ensureSessionsListenerRegistered();
        try {
            if (mediaSessionManager == null) {
                mediaSessionManager = (MediaSessionManager) appCtx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            }
            if (mediaSessionManager != null) {
                ComponentName cn = new ComponentName(appCtx, CarNotificationListener.class);
                List<MediaController> list = mediaSessionManager.getActiveSessions(cn);
                applyActiveSessions(list);
                return;
            }
        } catch (SecurityException ignored) {
            // Notification access not yet granted; fall through to broadcast / access prompt
        } catch (Throwable ignored) {}
        pushCurrentMediaState();
    }

    private void applyActiveSessions(List<MediaController> list) {
        detachAllMediaControllers();
        if (list != null) {
            for (final MediaController mc : list) {
                if (mc == null) continue;
                MediaController.Callback cb = new MediaController.Callback() {
                    @Override
                    public void onMetadataChanged(MediaMetadata metadata) {
                        reselectBestControllerAndPush();
                    }

                    @Override
                    public void onPlaybackStateChanged(PlaybackState state) {
                        reselectBestControllerAndPush();
                    }

                    @Override
                    public void onSessionDestroyed() {
                        mainHandler.post(SystemBridge.this::refreshMediaController);
                    }
                };
                try {
                    mc.registerCallback(cb, mainHandler);
                    trackedControllers.add(mc);
                    controllerCallbacks.put(mc, cb);
                } catch (Throwable ignored) {}
            }
        }
        reselectBestControllerAndPush();
    }

    private void detachAllMediaControllers() {
        for (MediaController mc : trackedControllers) {
            MediaController.Callback cb = controllerCallbacks.get(mc);
            if (cb != null) {
                try {
                    mc.unregisterCallback(cb);
                } catch (Throwable ignored) {}
            }
        }
        trackedControllers.clear();
        controllerCallbacks.clear();
        activeMediaController = null;
    }

    private void reselectBestControllerAndPush() {
        activeMediaController = pickBestController(trackedControllers);
        pushCurrentMediaState();
    }

    private MediaController pickBestController(List<MediaController> list) {
        if (list == null || list.isEmpty()) return null;
        MediaController best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < list.size(); i++) {
            MediaController mc = list.get(i);
            if (mc == null) continue;
            PlaybackState ps = mc.getPlaybackState();
            MediaMetadata meta = mc.getMetadata();
            int state = ps != null ? ps.getState() : PlaybackState.STATE_NONE;

            int score = 0;
            if (state == PlaybackState.STATE_PLAYING) score += 1000;
            else if (state == PlaybackState.STATE_BUFFERING
                    || state == PlaybackState.STATE_CONNECTING
                    || state == PlaybackState.STATE_FAST_FORWARDING
                    || state == PlaybackState.STATE_REWINDING) score += 700;
            else if (state == PlaybackState.STATE_PAUSED) score += 300;
            else if (state == PlaybackState.STATE_STOPPED) score += 50;

            boolean hasTitle = meta != null && !extractMetaTitle(meta).isEmpty();
            boolean hasArt = meta != null && hasAnyArtwork(meta);
            if (hasTitle) score += 150;
            if (hasArt) score += 60;
            if (i == 0) score += 10; // slight preference for Android's top-ranked active session

            if (score > bestScore && (score >= 150 || state == PlaybackState.STATE_PLAYING || state == PlaybackState.STATE_PAUSED)) {
                bestScore = score;
                best = mc;
            }
        }
        return best;
    }

    private void pushCurrentMediaState() {
        mainHandler.removeCallbacks(mediaProgressTicker);

        MediaController mc = activeMediaController;
        CarStereoBridge.BtAudioSnapshot btAudio = carStereoBridge.getBtAudioSnapshot();
        boolean btPlaying = btAudio.available && btAudio.playing;
        boolean oemBroadcastActive = (!bcTitle.isEmpty() && bcPlaying) || btPlaying;

        // If Car Stereo Bluetooth Audio (or OEM BT Music) is actively playing while a local MediaSession
        // is paused, prefer the live Bluetooth Audio playback immediately.
        if (mc != null && oemBroadcastActive && !isStatePlaying(mc.getPlaybackState())) {
            mc = null;
        }

        // Tier 2 check: if no MediaSession controller is active, inspect active media notifications
        CarNotificationListener.MediaNotificationInfo notifInfo = null;
        if (mc == null && !oemBroadcastActive) {
            notifInfo = CarNotificationListener.findActiveMediaNotification(appCtx);
            if (notifInfo != null && notifInfo.sessionToken != null) {
                try {
                    mc = new MediaController(appCtx, notifInfo.sessionToken);
                    activeMediaController = mc;
                } catch (Throwable ignored) {}
            }
        }

        if (mc != null) {
            MediaMetadata meta = mc.getMetadata();
            PlaybackState ps = mc.getPlaybackState();
            String pkg = safeStr(mc.getPackageName());
            String appLbl = getAppLabel(pkg);

            String title = meta != null ? extractMetaTitle(meta) : "";
            String artist = meta != null ? extractMetaArtist(meta) : "";
            String album = meta != null ? extractMetaAlbum(meta) : "";
            long duration = meta != null ? Math.max(0L, meta.getLong(MediaMetadata.METADATA_KEY_DURATION)) : 0L;

            // Fill any missing text fields from active notification if available
            if (title.isEmpty() || artist.isEmpty()) {
                CarNotificationListener.MediaNotificationInfo ni = notifInfo != null
                        ? notifInfo
                        : CarNotificationListener.findActiveMediaNotification(appCtx);
                if (ni != null && (pkg.isEmpty() || pkg.equals(ni.packageName))) {
                    if (title.isEmpty()) title = ni.title;
                    if (artist.isEmpty()) artist = ni.artist;
                    if (album.isEmpty()) album = ni.album;
                }
            }
            if (title.isEmpty()) title = appLbl.isEmpty() ? "Media Playing" : appLbl;
            if (album.isEmpty() && !appLbl.isEmpty() && !appLbl.equalsIgnoreCase(title) && !appLbl.equalsIgnoreCase(artist)) {
                album = appLbl;
            }

            boolean playing = isStatePlaying(ps);
            long livePosMs = computeLivePositionMs(ps, duration);
            float progress = duration > 0L
                    ? Math.max(0f, Math.min(1f, (float) livePosMs / (float) duration))
                    : 0f;

            NativeBridge.nativeUpdateMedia(title, artist, album, pkg, playing, progress, livePosMs, duration);
            resolveAlbumArtAsync(pkg, title, meta, notifInfo != null ? notifInfo.artwork : null);
            listener.onSystemStateUpdated();

            if (isResumed && playing && duration > 0L) {
                mainHandler.postDelayed(mediaProgressTicker, 1000L);
            }
            return;
        }

        // Pure Notification fallback (for players with MediaStyle notification but no token)
        if (notifInfo != null && !notifInfo.title.isEmpty()) {
            boolean musicActive = audioManager != null && audioManager.isMusicActive();
            String appLbl = getAppLabel(notifInfo.packageName);
            String album = !notifInfo.album.isEmpty() ? notifInfo.album : appLbl;
            NativeBridge.nativeUpdateMedia(
                    notifInfo.title,
                    notifInfo.artist,
                    album,
                    safeStr(notifInfo.packageName),
                    musicActive,
                    0f,
                    0L,
                    0L);
            resolveAlbumArtAsync(notifInfo.packageName, notifInfo.title, null, notifInfo.artwork);
            listener.onSystemStateUpdated();
            return;
        }

        // Tier 3A: Car Stereo Native Bluetooth Audio (NWD BTFeature / A2DP Sink / OEM BT Music)
        if (btAudio.available) {
            boolean playing = btAudio.playing;
            long pos = Math.max(0L, btAudio.positionMs);
            if (playing && btAudio.updateElapsedMs > 0L) {
                pos += (SystemClock.elapsedRealtime() - btAudio.updateElapsedMs);
            }
            if (btAudio.durationMs > 0L) pos = Math.min(pos, btAudio.durationMs);
            float progress = btAudio.durationMs > 0L
                    ? Math.max(0f, Math.min(1f, (float) pos / (float) btAudio.durationMs))
                    : 0f;
            NativeBridge.nativeUpdateMedia(
                    btAudio.title,
                    btAudio.artist,
                    btAudio.album,
                    btAudio.packageName,
                    playing,
                    progress,
                    pos,
                    btAudio.durationMs);
            resolveAlbumArtAsync(btAudio.packageName, btAudio.title, null, null);
            listener.onSystemStateUpdated();
            if (isResumed && playing && btAudio.durationMs > 0L) {
                mainHandler.postDelayed(mediaProgressTicker, 1000L);
            }
            return;
        }

        // Tier 3B: Legacy/OEM Broadcast metadata fallback (works even before Notification Access!)
        if (!bcTitle.isEmpty()) {
            boolean playing = bcPlaying || (audioManager != null && audioManager.isMusicActive());
            long pos = Math.max(0L, bcPositionMs);
            if (playing && bcUpdateElapsedMs > 0L) {
                pos += (SystemClock.elapsedRealtime() - bcUpdateElapsedMs);
            }
            if (bcDurationMs > 0L) pos = Math.min(pos, bcDurationMs);
            float progress = bcDurationMs > 0L
                    ? Math.max(0f, Math.min(1f, (float) pos / (float) bcDurationMs))
                    : 0f;
            NativeBridge.nativeUpdateMedia(bcTitle, bcArtist, bcAlbum, bcPackage, playing, progress, pos, bcDurationMs);
            resolveAlbumArtAsync(bcPackage, bcTitle, null, null);
            listener.onSystemStateUpdated();
            if (isResumed && playing && bcDurationMs > 0L) {
                mainHandler.postDelayed(mediaProgressTicker, 1000L);
            }
            return;
        }

        // Idle / Permission guidance state
        boolean musicActive = audioManager != null && audioManager.isMusicActive();
        boolean hasAccess = isNotificationAccessEnabled();
        currentArtKey = "";
        currentArtRequestId++;
        listener.onAlbumArtUpdated(null);

        if (!hasAccess) {
            NativeBridge.nativeUpdateMedia(
                    musicActive ? "Audio Playing" : "Enable Media Access",
                    "Tap album art to allow song & cover",
                    "Supports Spotify, YouTube, all apps",
                    "",
                    musicActive,
                    0f,
                    0L,
                    0L);
        } else {
            NativeBridge.nativeUpdateMedia(
                    musicActive ? "Audio Playing" : "No Media Playing",
                    musicActive ? "Active audio stream" : "Tap album art to open player",
                    "",
                    "",
                    musicActive,
                    0f,
                    0L,
                    0L);
        }
        listener.onSystemStateUpdated();
    }

    private boolean pushProgressOnlyIfPlaying() {
        MediaController mc = activeMediaController;
        if (mc != null) {
            PlaybackState ps = mc.getPlaybackState();
            MediaMetadata meta = mc.getMetadata();
            if (isStatePlaying(ps) && meta != null) {
                long duration = Math.max(0L, meta.getLong(MediaMetadata.METADATA_KEY_DURATION));
                if (duration <= 0L) return false;

                String pkg = safeStr(mc.getPackageName());
                String appLbl = getAppLabel(pkg);
                String title = extractMetaTitle(meta);
                String artist = extractMetaArtist(meta);
                String album = extractMetaAlbum(meta);
                if (title.isEmpty()) title = appLbl.isEmpty() ? "Media Playing" : appLbl;
                if (album.isEmpty() && !appLbl.isEmpty() && !appLbl.equalsIgnoreCase(title) && !appLbl.equalsIgnoreCase(artist)) {
                    album = appLbl;
                }
                long livePosMs = computeLivePositionMs(ps, duration);
                float progress = Math.max(0f, Math.min(1f, (float) livePosMs / (float) duration));
                NativeBridge.nativeUpdateMedia(title, artist, album, pkg, true, progress, livePosMs, duration);
                listener.onSystemStateUpdated();
                return true;
            }
        }
        CarStereoBridge.BtAudioSnapshot btAudio = carStereoBridge.getBtAudioSnapshot();
        if (btAudio.available && btAudio.playing && btAudio.durationMs > 0L) {
            long pos = Math.max(0L, btAudio.positionMs);
            if (btAudio.updateElapsedMs > 0L) {
                pos += (SystemClock.elapsedRealtime() - btAudio.updateElapsedMs);
            }
            pos = Math.min(pos, btAudio.durationMs);
            float progress = Math.max(0f, Math.min(1f, (float) pos / (float) btAudio.durationMs));
            NativeBridge.nativeUpdateMedia(
                    btAudio.title,
                    btAudio.artist,
                    btAudio.album,
                    btAudio.packageName,
                    true,
                    progress,
                    pos,
                    btAudio.durationMs);
            listener.onSystemStateUpdated();
            return true;
        }
        if (!bcTitle.isEmpty() && bcPlaying && bcDurationMs > 0L) {
            long pos = Math.max(0L, bcPositionMs);
            if (bcUpdateElapsedMs > 0L) {
                pos += (SystemClock.elapsedRealtime() - bcUpdateElapsedMs);
            }
            pos = Math.min(pos, bcDurationMs);
            float progress = Math.max(0f, Math.min(1f, (float) pos / (float) bcDurationMs));
            NativeBridge.nativeUpdateMedia(bcTitle, bcArtist, bcAlbum, bcPackage, true, progress, pos, bcDurationMs);
            listener.onSystemStateUpdated();
            return true;
        }
        return false;
    }

    private void resolveAlbumArtAsync(final String pkg, final String title, MediaMetadata meta, final Bitmap notifArt) {
        Bitmap directBmp = null;
        String artUri = "";
        if (meta != null) {
            directBmp = meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
            if (directBmp == null) directBmp = meta.getBitmap(MediaMetadata.METADATA_KEY_ART);
            if (directBmp == null) directBmp = meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
            artUri = firstNonEmpty(
                    meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
                    meta.getString(MediaMetadata.METADATA_KEY_ART_URI),
                    meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI));
        }

        final String key = safeStr(pkg) + "|" + safeStr(title) + "|" + artUri;
        if (directBmp != null && !directBmp.isRecycled()) {
            Bitmap sq = cropSquareBitmap(directBmp, 320);
            if (sq != null) {
                currentArtKey = key;
                albumArtCache.put(key, sq);
                listener.onAlbumArtUpdated(sq);
                return;
            }
        }

        Bitmap cached = albumArtCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            currentArtKey = key;
            listener.onAlbumArtUpdated(cached);
            return;
        }

        if (notifArt != null && !notifArt.isRecycled() && artUri.isEmpty()) {
            Bitmap sq = cropSquareBitmap(notifArt, 320);
            if (sq != null) {
                currentArtKey = key;
                albumArtCache.put(key, sq);
                listener.onAlbumArtUpdated(sq);
                return;
            }
        }

        if (key.equals(currentArtKey)) {
            return;
        }
        currentArtKey = key;
        final long reqId = ++currentArtRequestId;
        final String finalArtUri = artUri;

        bgExec.execute(() -> {
            Bitmap loaded = null;
            if (!finalArtUri.isEmpty()) {
                loaded = loadArtworkFromUri(finalArtUri, 320);
            }
            if (loaded == null && notifArt != null && !notifArt.isRecycled()) {
                loaded = cropSquareBitmap(notifArt, 320);
            }
            if (loaded == null && pkg != null && !pkg.isEmpty()) {
                Bitmap nArt = CarNotificationListener.findNotificationArtwork(appCtx, pkg);
                if (nArt != null && !nArt.isRecycled()) {
                    loaded = cropSquareBitmap(nArt, 320);
                }
            }
            final Bitmap finalBmp = loaded;
            mainHandler.post(() -> {
                if (reqId != currentArtRequestId) return;
                if (finalBmp != null && !finalBmp.isRecycled()) {
                    albumArtCache.put(key, finalBmp);
                    listener.onAlbumArtUpdated(finalBmp);
                } else {
                    listener.onAlbumArtUpdated(null);
                }
            });
        });
    }

    private Bitmap loadArtworkFromUri(String uriStr, int targetSize) {
        if (uriStr == null || uriStr.isEmpty()) return null;
        try {
            if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
                HttpURLConnection conn = null;
                try {
                    conn = (HttpURLConnection) new URL(uriStr).openConnection();
                    conn.setConnectTimeout(4500);
                    conn.setReadTimeout(4500);
                    conn.setInstanceFollowRedirects(true);
                    if (conn.getResponseCode() == 200) {
                        try (InputStream is = conn.getInputStream()) {
                            Bitmap raw = BitmapFactory.decodeStream(is);
                            return cropSquareBitmap(raw, targetSize);
                        }
                    }
                } finally {
                    if (conn != null) conn.disconnect();
                }
            } else {
                Uri uri = Uri.parse(uriStr);
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
                    if (is == null) return null;
                    BitmapFactory.decodeStream(is, null, bounds);
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
                int sample = 1;
                while ((bounds.outWidth / (sample * 2)) >= targetSize && (bounds.outHeight / (sample * 2)) >= targetSize) {
                    sample *= 2;
                }
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = sample;
                try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
                    if (is == null) return null;
                    Bitmap raw = BitmapFactory.decodeStream(is, null, opts);
                    return cropSquareBitmap(raw, targetSize);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Bitmap cropSquareBitmap(Bitmap src, int sizePx) {
        if (src == null || src.isRecycled()) return null;
        int w = src.getWidth();
        int h = src.getHeight();
        if (w <= 0 || h <= 0) return null;
        int side = Math.min(w, h);
        int x0 = (w - side) / 2;
        int y0 = (h - side) / 2;
        Bitmap cropped = (w == h) ? src : Bitmap.createBitmap(src, x0, y0, side, side);
        if (side <= sizePx) {
            return cropped == src ? src.copy(Bitmap.Config.ARGB_8888, false) : cropped;
        }
        Bitmap scaled = Bitmap.createScaledBitmap(cropped, sizePx, sizePx, true);
        if (cropped != src && cropped != scaled) {
            cropped.recycle();
        }
        return scaled;
    }

    private static boolean isStatePlaying(PlaybackState ps) {
        if (ps == null) return false;
        int st = ps.getState();
        return st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING;
    }

    private static long computeLivePositionMs(PlaybackState ps, long duration) {
        if (ps == null) return 0L;
        long pos = Math.max(0L, ps.getPosition());
        if (ps.getState() == PlaybackState.STATE_PLAYING && ps.getLastPositionUpdateTime() > 0L) {
            long elapsed = Math.max(0L, SystemClock.elapsedRealtime() - ps.getLastPositionUpdateTime());
            float speed = ps.getPlaybackSpeed();
            if (speed <= 0f) speed = 1f;
            pos += Math.round(elapsed * speed);
        }
        if (duration > 0L) {
            pos = Math.min(pos, duration);
        }
        return pos;
    }

    private static String extractMetaTitle(MediaMetadata meta) {
        return firstNonEmpty(
                meta.getString(MediaMetadata.METADATA_KEY_TITLE),
                meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE));
    }

    private static String extractMetaArtist(MediaMetadata meta) {
        return firstNonEmpty(
                meta.getString(MediaMetadata.METADATA_KEY_ARTIST),
                meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
                meta.getString(MediaMetadata.METADATA_KEY_AUTHOR),
                meta.getString(MediaMetadata.METADATA_KEY_WRITER));
    }

    private static String extractMetaAlbum(MediaMetadata meta) {
        return firstNonEmpty(
                meta.getString(MediaMetadata.METADATA_KEY_ALBUM),
                meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION));
    }

    private static boolean hasAnyArtwork(MediaMetadata meta) {
        if (meta.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART) != null) return true;
        if (meta.getBitmap(MediaMetadata.METADATA_KEY_ART) != null) return true;
        if (meta.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON) != null) return true;
        return !firstNonEmpty(
                meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI),
                meta.getString(MediaMetadata.METADATA_KEY_ART_URI),
                meta.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)).isEmpty();
    }

    private static String firstNonEmpty(String... vals) {
        if (vals == null) return "";
        for (String v : vals) {
            if (v != null) {
                String t = v.trim();
                if (!t.isEmpty()) return t;
            }
        }
        return "";
    }

    private String getAppLabel(String pkg) {
        if (pkg == null || pkg.isEmpty()) return "";
        synchronized (appMap) {
            AppEntry e = appMap.get(pkg);
            if (e != null && e.label != null && !e.label.isEmpty()) return e.label;
        }
        try {
            PackageManager pm = appCtx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(ai);
            if (cs != null) return cs.toString().trim();
        } catch (Throwable ignored) {}
        return "";
    }

    public void mediaSeekTo(long positionMs) {
        long target = Math.max(0L, positionMs);
        if (activeMediaController != null) {
            try {
                MediaController.TransportControls tc = activeMediaController.getTransportControls();
                tc.seekTo(target);
                PlaybackState ps = activeMediaController.getPlaybackState();
                // If track had ended/stopped and user seeks back to replay, resume playback automatically
                if (ps != null && (ps.getState() == PlaybackState.STATE_STOPPED
                        || ps.getState() == PlaybackState.STATE_NONE)) {
                    tc.play();
                }
                mainHandler.postDelayed(this::pushCurrentMediaState, 220);
                return;
            } catch (Throwable ignored) {}
        }
        // Fallback when only broadcast metadata exists
        bcPositionMs = target;
        bcUpdateElapsedMs = SystemClock.elapsedRealtime();
        pushCurrentMediaState();
    }

    public void mediaControl(int action) {
        boolean mcPlaying = activeMediaController != null
                && isStatePlaying(activeMediaController.getPlaybackState());
        boolean btAvailable = carStereoBridge.isBtAudioAvailable();

        // 1. Actively playing local MediaSession (Spotify / YouTube Music / etc.) always gets control first
        if (mcPlaying) {
            try {
                MediaController.TransportControls tc = activeMediaController.getTransportControls();
                if (action == NativeBridge.ACTION_MEDIA_PREV) {
                    tc.skipToPrevious();
                    return;
                } else if (action == NativeBridge.ACTION_MEDIA_NEXT) {
                    tc.skipToNext();
                    return;
                } else if (action == NativeBridge.ACTION_MEDIA_PLAY_PAUSE) {
                    tc.pause();
                    return;
                }
            } catch (Throwable ignored) {}
        }

        // 2. Native Car Stereo Bluetooth Audio (NWD BTFeature Binder / A2DP Sink / OEM BT Music)
        if (btAvailable) {
            if (carStereoBridge.controlBluetoothAudio(action)) {
                return;
            }
            if (audioManager != null) {
                int keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
                if (action == NativeBridge.ACTION_MEDIA_PREV) keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
                else if (action == NativeBridge.ACTION_MEDIA_NEXT) keyCode = KeyEvent.KEYCODE_MEDIA_NEXT;
                long now = SystemClock.uptimeMillis();
                audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
                audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
            }
            mainHandler.postDelayed(this::refreshMediaController, 300);
            return;
        }

        // 3. Paused local MediaSession
        if (activeMediaController != null) {
            try {
                MediaController.TransportControls tc = activeMediaController.getTransportControls();
                if (action == NativeBridge.ACTION_MEDIA_PREV) {
                    tc.skipToPrevious();
                    return;
                } else if (action == NativeBridge.ACTION_MEDIA_NEXT) {
                    tc.skipToNext();
                    return;
                } else if (action == NativeBridge.ACTION_MEDIA_PLAY_PAUSE) {
                    tc.play();
                    return;
                }
            } catch (Throwable ignored) {}
        }

        // 4. Fallback: OEM BT Music control + universal Android media key dispatch; if still idle on Play,
        //    open the head unit's Bluetooth Audio app so the user can connect/start Bluetooth music immediately.
        carStereoBridge.sendOemMediaControl(action);
        if (audioManager != null) {
            int keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
            if (action == NativeBridge.ACTION_MEDIA_PREV) keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
            else if (action == NativeBridge.ACTION_MEDIA_NEXT) keyCode = KeyEvent.KEYCODE_MEDIA_NEXT;

            long now = SystemClock.uptimeMillis();
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
        }

        if (action == NativeBridge.ACTION_MEDIA_PLAY_PAUSE
                && (audioManager == null || !audioManager.isMusicActive())) {
            String btMusicPkg = carStereoBridge.getActiveBtMusicPackage();
            if (btMusicPkg != null && !btMusicPkg.isEmpty()) {
                launchPackage(btMusicPkg);
            }
        }

        mainHandler.postDelayed(this::refreshMediaController, 300);
    }

    public void openMediaApp(String pkg) {
        clearAccWakeGuard();
        if (pkg != null && !pkg.isEmpty() && launchPackage(pkg)) return;
        if (activeMediaController != null) {
            String activePkg = safeStr(activeMediaController.getPackageName());
            if (!activePkg.isEmpty() && launchPackage(activePkg)) return;
        }
        String btMusicPkg = carStereoBridge.getActiveBtMusicPackage();
        if (carStereoBridge.isBtAudioAvailable() && btMusicPkg != null && !btMusicPkg.isEmpty()
                && launchPackage(btMusicPkg)) {
            return;
        }
        if ((pkg == null || pkg.isEmpty()) && !isNotificationAccessEnabled()) {
            openNotificationAccessSettings();
            return;
        }
        if (btMusicPkg != null && !btMusicPkg.isEmpty() && launchPackage(btMusicPkg)) return;
        try {
            Intent i = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_MUSIC);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            appCtx.startActivity(i);
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Bluetooth Connected Device Telemetry & Recent Call (Android 7.1 – 16 safe)
    // -------------------------------------------------------------------------

    private boolean hasBluetoothConnectPermission() {
        return Build.VERSION.SDK_INT < 31
                || appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void registerBluetoothTelemetryReceiver() {
        if (btTelemetryReceiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(ACTION_BT_BATTERY_CHANGED);
            f.addAction(BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT);
            f.addAction(ACTION_HFP_CLIENT_AG_EVENT);
            f.addAction(ACTION_HFP_CLIENT_CONN_CHANGED);
            f.addAction(BluetoothAdapter.ACTION_STATE_CHANGED);
            f.addAction(BluetoothAdapter.ACTION_CONNECTION_STATE_CHANGED);
            f.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            f.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
            f.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            f.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            f.addAction(BluetoothDevice.ACTION_NAME_CHANGED);
            f.addAction(BluetoothDevice.ACTION_FOUND);
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(btTelemetryReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(btTelemetryReceiver, f);
            }
            btTelemetryReceiverRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterBluetoothTelemetryReceiver() {
        if (!btTelemetryReceiverRegistered) return;
        try {
            appCtx.unregisterReceiver(btTelemetryReceiver);
        } catch (Throwable ignored) {}
        btTelemetryReceiverRegistered = false;
    }

    @SuppressLint("MissingPermission")
    private void initBluetoothProfiles() {
        if (!hasBluetoothConnectPermission()) return;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            if (btHeadsetProxy == null) {
                adapter.getProfileProxy(appCtx, btProfileListener, BluetoothProfile.HEADSET);
            }
            if (btA2dpProxy == null) {
                adapter.getProfileProxy(appCtx, btProfileListener, BluetoothProfile.A2DP);
            }
            if (!EditionConfig.IS_CAR_STEREO && btLeAudioProxy == null && Build.VERSION.SDK_INT >= 31) {
                try {
                    adapter.getProfileProxy(appCtx, btProfileListener, 22); // BluetoothProfile.LE_AUDIO
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private void closeBluetoothProfiles() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter != null) {
                if (btHeadsetProxy != null) {
                    adapter.closeProfileProxy(BluetoothProfile.HEADSET, btHeadsetProxy);
                    btHeadsetProxy = null;
                }
                if (btA2dpProxy != null) {
                    adapter.closeProfileProxy(BluetoothProfile.A2DP, btA2dpProxy);
                    btA2dpProxy = null;
                }
                if (btLeAudioProxy != null) {
                    try { adapter.closeProfileProxy(22, btLeAudioProxy); } catch (Throwable ignored) {}
                    btLeAudioProxy = null;
                }
            }
        } catch (Throwable ignored) {}
    }

    @SuppressLint("MissingPermission")
    private void closeActiveBtGatt() {
        mainHandler.removeCallbacks(closeBtGattTimeoutRunnable);
        BluetoothGatt g = activeBtGatt;
        activeBtGatt = null;
        if (g != null) {
            try { g.disconnect(); } catch (Throwable ignored) {}
            try { g.close(); } catch (Throwable ignored) {}
        }
    }

    @SuppressLint("MissingPermission")
    private void probeBleGattTelemetryIfNeeded(final BluetoothDevice dev) {
        if (dev == null || !isResumed || displayBlackout || !hasBluetoothConnectPermission()) return;
        final String addr = CarStereoBridge.normalizeMac(dev.getAddress());
        if (addr.isEmpty()) return;

        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null || !adapter.isEnabled()) return;

        final int type = dev.getType();
        if (type == BluetoothDevice.DEVICE_TYPE_CLASSIC) {
            return;
        }
        long now = SystemClock.elapsedRealtime();
        boolean hasBat = btBatteryByAddr.containsKey(addr);
        boolean hasSig = btHfpSignalByAddr.containsKey(addr) || btRssiSignalByAddr.containsKey(addr);
        if (hasBat && hasSig && addr.equals(lastGattProbeAddr) && (now - lastGattProbeMs) < 30000L) {
            return;
        }
        if (addr.equals(lastGattProbeAddr) && (now - lastGattProbeMs) < 20000L) {
            return;
        }
        lastGattProbeAddr = addr;
        lastGattProbeMs = now;

        mainHandler.post(() -> {
            if (!isResumed || displayBlackout || !hasBluetoothConnectPermission()) return;
            closeActiveBtGatt();
            try {
                final boolean[] doneFlags = new boolean[]{false, false}; // [0]=rssiDone, [1]=batDone
                BluetoothGattCallback cb = new BluetoothGattCallback() {
                    private void finishIfReady() {
                        if (doneFlags[0] && doneFlags[1]) {
                            closeActiveBtGatt();
                        }
                    }

                    @Override
                    public void onConnectionStateChange(BluetoothGatt gatt, int status, int newState) {
                        if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                            boolean rssiStarted = false;
                            try { rssiStarted = gatt.readRemoteRssi(); } catch (Throwable ignored) {}
                            if (!rssiStarted) doneFlags[0] = true;
                            boolean svcStarted = false;
                            try { svcStarted = gatt.discoverServices(); } catch (Throwable ignored) {}
                            if (!svcStarted) doneFlags[1] = true;
                            finishIfReady();
                        } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                            closeActiveBtGatt();
                        }
                    }

                    @Override
                    public void onReadRemoteRssi(BluetoothGatt gatt, int rssi, int status) {
                        doneFlags[0] = true;
                        if (status == BluetoothGatt.GATT_SUCCESS && rssi < 0) {
                            btRssiSignalByAddr.put(addr, mapRssiToBars(rssi));
                            refreshBluetoothAsync();
                        }
                        finishIfReady();
                    }

                    @Override
                    public void onServicesDiscovered(BluetoothGatt gatt, int status) {
                        if (status == BluetoothGatt.GATT_SUCCESS) {
                            try {
                                BluetoothGattService svc = gatt.getService(UUID_BATTERY_SERVICE);
                                if (svc != null) {
                                    BluetoothGattCharacteristic ch = svc.getCharacteristic(UUID_BATTERY_LEVEL_CHAR);
                                    if (ch != null && gatt.readCharacteristic(ch)) {
                                        return;
                                    }
                                }
                            } catch (Throwable ignored) {}
                        }
                        doneFlags[1] = true;
                        finishIfReady();
                    }

                    @Override
                    @SuppressWarnings("deprecation")
                    public void onCharacteristicRead(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
                        doneFlags[1] = true;
                        if (status == BluetoothGatt.GATT_SUCCESS
                                && characteristic != null
                                && UUID_BATTERY_LEVEL_CHAR.equals(characteristic.getUuid())) {
                            byte[] val = characteristic.getValue();
                            if (val != null && val.length > 0) {
                                int pct = val[0] & 0xFF;
                                if (pct <= 100) {
                                    btBatteryByAddr.put(addr, pct);
                                    refreshBluetoothAsync();
                                }
                            }
                        }
                        finishIfReady();
                    }
                };
                int transport = (type == BluetoothDevice.DEVICE_TYPE_UNKNOWN)
                        ? BluetoothDevice.TRANSPORT_AUTO
                        : BluetoothDevice.TRANSPORT_LE;
                activeBtGatt = dev.connectGatt(appCtx, false, cb, transport);
                mainHandler.postDelayed(closeBtGattTimeoutRunnable, 6000L);
            } catch (Throwable ignored) {
                closeActiveBtGatt();
            }
        });
    }

    private static int parseVendorHeadsetSignal(Intent intent) {
        try {
            String cmd = safeStr(intent.getStringExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD));
            Object[] args = (Object[]) intent.getSerializableExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS);
            if (args == null || args.length < 2) return -1;
            if ("+CIEV".equalsIgnoreCase(cmd)) {
                int ind = toIntArg(args[0], -1);
                int val = toIntArg(args[1], -1);
                // Standard HFP CIEV indicator 5 = signal (0..5)
                if (ind == 5 && val >= 0 && val <= 5) {
                    return mapHfpSignalToBars(val);
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static int parseVendorHeadsetBattery(Intent intent) {
        try {
            String cmd = safeStr(intent.getStringExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD));
            Object[] args = (Object[]) intent.getSerializableExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_ARGS);
            if (args == null || args.length < 2) return -1;
            if ("+IPHONEACCEV".equalsIgnoreCase(cmd)) {
                // Format: [count, key1, val1, key2, val2, ...] where key=1 is battery level 0..9
                for (int i = 1; i + 1 < args.length; i += 2) {
                    int key = toIntArg(args[i], -1);
                    int val = toIntArg(args[i + 1], -1);
                    if (key == 1 && val >= 0 && val <= 9) {
                        return (val + 1) * 10;
                    }
                }
            } else if ("+BIEV".equalsIgnoreCase(cmd)) {
                int id = toIntArg(args[0], -1);
                int val = toIntArg(args[1], -1);
                if (id == 2 && val >= 0 && val <= 100) {
                    return val;
                }
            } else if ("+XEVENT".equalsIgnoreCase(cmd) && args.length >= 3) {
                String tag = String.valueOf(args[0]);
                if ("BATTERY".equalsIgnoreCase(tag)) {
                    int level = toIntArg(args[1], -1);
                    int max = toIntArg(args[2], 10);
                    if (level >= 0 && max > 0) {
                        return Math.max(0, Math.min(100, Math.round((level * 100f) / max)));
                    }
                }
            } else if ("+CIEV".equalsIgnoreCase(cmd)) {
                int ind = toIntArg(args[0], -1);
                int val = toIntArg(args[1], -1);
                // Standard HFP CIEV indicator 7 = battchg (0..5)
                if (ind == 7 && val >= 0 && val <= 5) {
                    return Math.min(100, val * 20);
                }
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static int toIntArg(Object o, int fallback) {
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static int mapHfpSignalToBars(int level0to5) {
        if (level0to5 <= 0) return 0;
        if (level0to5 == 1) return 1;
        if (level0to5 == 2) return 2;
        if (level0to5 == 3) return 3;
        return 4;
    }

    private static int mapRssiToBars(int rssiDbm) {
        if (rssiDbm >= -60) return 4;
        if (rssiDbm >= -72) return 3;
        if (rssiDbm >= -84) return 2;
        if (rssiDbm >= -96) return 1;
        return 0;
    }

    @SuppressLint("MissingPermission")
    public void refreshBluetoothAsync() {
        bgExec.execute(() -> {
            try {
                if (!EditionConfig.IS_CAR_STEREO) {
                    refreshStandardAndroidDeviceAndBluetooth();
                    return;
                }

                // 1. Query Android Car Stereo Sink Profiles (HEADSET_CLIENT=16, A2DP_SINK=11) +
                //    OEM Car Stereo Bluetooth Phone app state FIRST (works even on UART/MCU BT head units
                //    where stock BluetoothAdapter is null or reports disabled!).
                carStereoBridge.initCarSinkProfiles();
                CarStereoBridge.BtSnapshot carBt = carStereoBridge.queryCarStereoBluetooth();

                boolean hasPerm = hasBluetoothConnectPermission();
                BluetoothAdapter adapter = hasPerm ? BluetoothAdapter.getDefaultAdapter() : null;
                if (hasPerm) {
                    initBluetoothProfiles();
                }

                boolean enabled = carBt.connected
                        || (adapter != null && adapter.isEnabled())
                        || !carStereoBridge.getActiveBtPhonePackage().isEmpty();
                boolean connected = carBt.connected;
                String devName = safeStr(carBt.deviceName);
                String devAddr = CarStereoBridge.normalizeMac(carBt.deviceAddress);
                BluetoothDevice connectedDev = carBt.device;
                int batPct = carBt.batteryPct;
                int sigBars = carBt.signalBars;

                if (!hasPerm && !connected) {
                    lastBtConnected = false;
                    btConnectedBannerUntilMs = 0L;
                    mainHandler.removeCallbacks(btBannerEndRunnable);
                    NativeBridge.nativeUpdateBluetooth(true, false, "No-devices", -1, -1);
                    mainHandler.post(listener::onSystemStateUpdated);
                    return;
                }

                if (adapter == null && !connected) {
                    lastBtConnected = false;
                    btConnectedBannerUntilMs = 0L;
                    mainHandler.removeCallbacks(btBannerEndRunnable);
                    NativeBridge.nativeUpdateBluetooth(enabled, false, "No-devices", -1, -1);
                    mainHandler.post(listener::onSystemStateUpdated);
                    return;
                }

                // 1.5 Direct Android AudioManager BT route check (A2DP / SCO / BLE Audio — API 23+, zero hidden-API block)
                if (audioManager != null && (CarStereoBridge.isPlaceholderBtName(devName) || devAddr.isEmpty())) {
                    try {
                        AudioDeviceInfo[] routes = audioManager.getDevices(
                                AudioManager.GET_DEVICES_OUTPUTS | AudioManager.GET_DEVICES_INPUTS);
                        if (routes != null) {
                            for (AudioDeviceInfo info : routes) {
                                if (info == null) continue;
                                int t = info.getType();
                                boolean isBtRoute = (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                        || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                                        || t == 26  // TYPE_BLE_HEADSET
                                        || t == 27  // TYPE_BLE_SPEAKER
                                        || t == 23); // TYPE_HEARING_AID
                                if (!isBtRoute) continue;
                                connected = true;
                                enabled = true;
                                if (CarStereoBridge.isPlaceholderBtName(devName)) {
                                    CharSequence pn = info.getProductName();
                                    String cand = CarStereoBridge.sanitizeOemStr(pn != null ? pn.toString() : "");
                                    if (!CarStereoBridge.isPlaceholderBtName(cand)
                                            && !carStereoBridge.isLocalHeadUnitBtName(cand)) {
                                        devName = cand;
                                    }
                                }
                                if (devAddr.isEmpty() && Build.VERSION.SDK_INT >= 28) {
                                    try {
                                        String a = CarStereoBridge.normalizeMac(info.getAddress());
                                        if (!a.isEmpty()) devAddr = a;
                                    } catch (Throwable ignored) {}
                                }
                                if (!CarStereoBridge.isPlaceholderBtName(devName) && !devAddr.isEmpty()) break;
                            }
                        }
                    } catch (Throwable ignored) {}
                }

                if (adapter != null && adapter.isEnabled()) {
                    // 2. Fallback to standard Android Source/LE/GATT profiles & bonded devices when Car Sink didn't match
                    if (connectedDev == null && btHeadsetProxy != null) {
                        try {
                            List<BluetoothDevice> devs = btHeadsetProxy.getConnectedDevices();
                            if (devs != null && !devs.isEmpty()) {
                                connectedDev = devs.get(0);
                                connected = true;
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (connectedDev == null && btA2dpProxy != null) {
                        try {
                            List<BluetoothDevice> devs = btA2dpProxy.getConnectedDevices();
                            if (devs != null && !devs.isEmpty()) {
                                connectedDev = devs.get(0);
                                connected = true;
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (connectedDev == null && btLeAudioProxy != null) {
                        try {
                            List<BluetoothDevice> devs = btLeAudioProxy.getConnectedDevices();
                            if (devs != null && !devs.isEmpty()) {
                                connectedDev = devs.get(0);
                                connected = true;
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (connectedDev == null) {
                        try {
                            BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
                            if (bm != null) {
                                List<BluetoothDevice> gattDevs = bm.getConnectedDevices(BluetoothProfile.GATT);
                                if (gattDevs != null && !gattDevs.isEmpty()) {
                                    connectedDev = gattDevs.get(0);
                                    connected = true;
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                    if (!connected) {
                        int hs = adapter.getProfileConnectionState(BluetoothProfile.HEADSET);
                        int a2dp = adapter.getProfileConnectionState(BluetoothProfile.A2DP);
                        if (hs == BluetoothProfile.STATE_CONNECTED || a2dp == BluetoothProfile.STATE_CONNECTED) {
                            connected = true;
                        }
                    }
                    if (connectedDev == null) {
                        Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                        if (bonded != null) {
                            for (BluetoothDevice d : bonded) {
                                String bAddr = CarStereoBridge.normalizeMac(d.getAddress());
                                boolean macMatch = !devAddr.isEmpty() && devAddr.equals(bAddr);
                                boolean nameMatch = connected && !devName.isEmpty()
                                        && devName.equalsIgnoreCase(safeStr(d.getName()));
                                if (isDeviceConnected(d) || macMatch || nameMatch) {
                                    connectedDev = d;
                                    connected = true;
                                    break;
                                }
                            }
                        }
                    }
                    if (connected && connectedDev == null && !devAddr.isEmpty()) {
                        try {
                            connectedDev = adapter.getRemoteDevice(devAddr);
                        } catch (Throwable ignored) {}
                    }

                    if (connected && connectedDev != null && CarStereoBridge.isPlaceholderBtName(devName)) {
                        String nm = CarStereoBridge.sanitizeOemStr(readBestBtDeviceName(connectedDev));
                        if (!CarStereoBridge.isPlaceholderBtName(nm)
                                && !carStereoBridge.isLocalHeadUnitBtName(nm)) {
                            devName = nm;
                        }
                    }
                }

                if (connected && CarStereoBridge.isPlaceholderBtName(devName)
                        && !CarStereoBridge.isPlaceholderBtName(lastStandardBtName)
                        && !carStereoBridge.isLocalHeadUnitBtName(lastStandardBtName)) {
                    devName = lastStandardBtName;
                }

                if (!connected) {
                    lastBtConnected = false;
                    btConnectedBannerUntilMs = 0L;
                    mainHandler.removeCallbacks(btBannerEndRunnable);
                    NativeBridge.nativeUpdateBluetooth(enabled, false, "No-devices", -1, -1);
                    mainHandler.post(listener::onSystemStateUpdated);
                    return;
                }

                long nowMono = SystemClock.elapsedRealtime();
                boolean justConnected = !lastBtConnected;
                lastBtConnected = true;
                if (justConnected) {
                    btConnectedBannerUntilMs = nowMono + BT_CONNECTED_BANNER_MS;
                    mainHandler.removeCallbacks(btBannerEndRunnable);
                    mainHandler.postDelayed(btBannerEndRunnable, BT_CONNECTED_BANNER_MS + 80L);
                }

                String lookupAddr = (connectedDev != null)
                        ? CarStereoBridge.normalizeMac(connectedDev.getAddress())
                        : devAddr;
                if (!lookupAddr.isEmpty()) {
                    if (batPct < 0) {
                        Integer cachedBat = btBatteryByAddr.get(lookupAddr);
                        if (cachedBat != null) batPct = cachedBat;
                    }
                    if (sigBars < 0) {
                        Integer hfpSig = btHfpSignalByAddr.get(lookupAddr);
                        Integer rssiSig = btRssiSignalByAddr.get(lookupAddr);
                        if (hfpSig != null) sigBars = hfpSig;
                        else if (rssiSig != null) sigBars = rssiSig;
                    }
                }
                if (batPct < 0 && connectedDev != null) {
                    int hiddenBat = CarStereoBridge.readHiddenDeviceBatteryLevel(connectedDev);
                    if (hiddenBat >= 0) batPct = hiddenBat;
                }
                PhoneBridgeReceiver.Snapshot brSnap = carStereoBridge.getPhoneBridgeSnapshot();
                if (brSnap.fresh) {
                    if (brSnap.batteryPct >= 0) batPct = brSnap.batteryPct;
                    if (brSnap.signalBars >= 0) sigBars = brSnap.signalBars;
                    if (CarStereoBridge.isPlaceholderBtName(devName)
                            && !CarStereoBridge.isPlaceholderBtName(brSnap.deviceName)) {
                        devName = brSnap.deviceName;
                    }
                } else if (connectedDev != null) {
                    carStereoBridge.tryPhoneBridgeStandardSpp(connectedDev);
                }
                if (CarStereoBridge.isPlaceholderBtName(devName)) {
                    devName = "Phone Connected";
                }
                // Show "Phone Connected" briefly for 1.5s on initial connect, then reveal real device name!
                String displayBtName = (nowMono < btConnectedBannerUntilMs) ? "Phone Connected" : devName;
                if (enabled && connectedDev != null && (batPct < 0 || sigBars < 0)) {
                    probeBleGattTelemetryIfNeeded(connectedDev);
                }

                NativeBridge.nativeUpdateBluetooth(enabled, true, displayBtName, batPct, sigBars);
                if (brSnap.fresh
                        && (brSnap.callType == 1 || brSnap.callType == 2)
                        && CarStereoBridge.isValidCallDisplay(brSnap.callDisplay)) {
                    NativeBridge.nativeUpdateLastCall(brSnap.callDisplay, brSnap.callDate, brSnap.callType);
                } else if (justConnected) {
                    refreshLastCallAsync();
                }
                mainHandler.post(listener::onSystemStateUpdated);
            } catch (Throwable ignored) {}
        });
    }

    /**
     * Standard Android Edition: Battery % & Cellular Signal bars ALWAYS come directly from
     * this phone/tablet (`LocalDeviceTelemetry`), while Bluetooth displays the REAL connected
     * Bluetooth device name immediately (A2DP / SCO / BLE Audio / GATT / Bonded) or "No-devices".
     */
    @SuppressLint("MissingPermission")
    private void refreshStandardAndroidDeviceAndBluetooth() {
        int localBat = (localTelemetry != null) ? localTelemetry.getBatteryPct() : -1;
        int localSig = (localTelemetry != null) ? localTelemetry.getSignalBars() : -1;

        boolean hasPerm = hasBluetoothConnectPermission();
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (hasPerm && adapter != null) {
            initBluetoothProfiles();
        }

        boolean enabled = false;
        try {
            enabled = (adapter != null && adapter.isEnabled());
        } catch (Throwable ignored) {}

        boolean connected = false;
        BluetoothDevice connectedDev = null;
        String devName = "";
        String audioBtAddr = "";

        // 1. Official synchronous AudioManager output route check (API 23+, zero hidden-API block!)
        //    Instantly detects A2DP speakers/car stereos, SCO headsets, BLE Audio & Hearing Aids.
        if (audioManager != null && (adapter == null || enabled)) {
            try {
                AudioDeviceInfo[] outs = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
                if (outs != null) {
                    for (AudioDeviceInfo info : outs) {
                        if (info == null) continue;
                        int t = info.getType();
                        boolean isBtRoute = (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                                || t == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                                || t == 26  // TYPE_BLE_HEADSET
                                || t == 27  // TYPE_BLE_SPEAKER
                                || t == 23); // TYPE_HEARING_AID
                        if (!isBtRoute) continue;
                        connected = true;
                        enabled = true;
                        CharSequence pn = info.getProductName();
                        String cand = (pn != null) ? pn.toString().trim() : "";
                        if (!CarStereoBridge.isPlaceholderBtName(cand)) {
                            devName = cand;
                        }
                        if (Build.VERSION.SDK_INT >= 28) {
                            try {
                                String a = CarStereoBridge.normalizeMac(info.getAddress());
                                if (!a.isEmpty()) audioBtAddr = a;
                            } catch (Throwable ignored) {}
                        }
                        // Prefer A2DP / BLE Speaker name over generic SCO if multiple routes present
                        if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == 27 || t == 26) {
                            if (!devName.isEmpty()) break;
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        // 2. Official Bluetooth profile proxies (A2DP, Headset, LE Audio) + GATT connected devices
        if (hasPerm && enabled && adapter != null) {
            if (connectedDev == null && btA2dpProxy != null) {
                try {
                    List<BluetoothDevice> devs = btA2dpProxy.getConnectedDevices();
                    if (devs != null && !devs.isEmpty()) {
                        connectedDev = devs.get(0);
                        connected = true;
                    }
                } catch (Throwable ignored) {}
            }
            if (connectedDev == null && btHeadsetProxy != null) {
                try {
                    List<BluetoothDevice> devs = btHeadsetProxy.getConnectedDevices();
                    if (devs != null && !devs.isEmpty()) {
                        connectedDev = devs.get(0);
                        connected = true;
                    }
                } catch (Throwable ignored) {}
            }
            if (connectedDev == null && btLeAudioProxy != null) {
                try {
                    List<BluetoothDevice> devs = btLeAudioProxy.getConnectedDevices();
                    if (devs != null && !devs.isEmpty()) {
                        connectedDev = devs.get(0);
                        connected = true;
                    }
                } catch (Throwable ignored) {}
            }
            if (connectedDev == null) {
                try {
                    BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
                    if (bm != null) {
                        List<BluetoothDevice> gattDevs = bm.getConnectedDevices(BluetoothProfile.GATT);
                        if (gattDevs != null && !gattDevs.isEmpty()) {
                            connectedDev = gattDevs.get(0);
                            connected = true;
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (!connected) {
                try {
                    int hs = adapter.getProfileConnectionState(BluetoothProfile.HEADSET);
                    int a2dp = adapter.getProfileConnectionState(BluetoothProfile.A2DP);
                    int le = (Build.VERSION.SDK_INT >= 31) ? adapter.getProfileConnectionState(22) : 0;
                    if (hs == BluetoothProfile.STATE_CONNECTED
                            || a2dp == BluetoothProfile.STATE_CONNECTED
                            || le == BluetoothProfile.STATE_CONNECTED) {
                        connected = true;
                    }
                } catch (Throwable ignored) {}
            }
            if (connectedDev == null) {
                try {
                    Set<BluetoothDevice> bonded = adapter.getBondedDevices();
                    if (bonded != null) {
                        for (BluetoothDevice d : bonded) {
                            String bAddr = CarStereoBridge.normalizeMac(d.getAddress());
                            if (!audioBtAddr.isEmpty() && audioBtAddr.equals(bAddr)) {
                                connectedDev = d;
                                connected = true;
                                break;
                            }
                            if (isDeviceConnected(d)) {
                                connectedDev = d;
                                connected = true;
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            if (connectedDev == null && lastStandardBtDevice != null && (connected || isDeviceConnected(lastStandardBtDevice))) {
                connectedDev = lastStandardBtDevice;
                connected = true;
            }
            if (connectedDev != null) {
                String nm = readBestBtDeviceName(connectedDev);
                if (!CarStereoBridge.isPlaceholderBtName(nm)) {
                    devName = nm;
                    lastStandardBtDevice = connectedDev;
                    lastStandardBtName = nm;
                }
            }
        }

        if (connected && CarStereoBridge.isPlaceholderBtName(devName)
                && !CarStereoBridge.isPlaceholderBtName(lastStandardBtName)) {
            devName = lastStandardBtName;
        }

        if (!connected) {
            lastBtConnected = false;
            lastStandardBtDevice = null;
            lastStandardBtName = "";
            btConnectedBannerUntilMs = 0L;
            mainHandler.removeCallbacks(btBannerEndRunnable);
            NativeBridge.nativeUpdateBluetooth(enabled, false, "No-devices", localBat, localSig);
            mainHandler.post(listener::onSystemStateUpdated);
            return;
        }

        lastBtConnected = true;
        btConnectedBannerUntilMs = 0L;
        mainHandler.removeCallbacks(btBannerEndRunnable);
        if (CarStereoBridge.isPlaceholderBtName(devName)) {
            devName = "Bluetooth Connected";
        }
        NativeBridge.nativeUpdateBluetooth(enabled, true, devName, localBat, localSig);
        mainHandler.post(listener::onSystemStateUpdated);
    }

    @SuppressLint("MissingPermission")
    private void rememberStandardBtDevice(BluetoothDevice dev) {
        if (dev == null) return;
        lastStandardBtDevice = dev;
        String nm = readBestBtDeviceName(dev);
        if (!CarStereoBridge.isPlaceholderBtName(nm)) {
            lastStandardBtName = nm;
        }
    }

    private static boolean isSameBtDevice(BluetoothDevice a, BluetoothDevice b) {
        if (a == null || b == null) return false;
        String ma = CarStereoBridge.normalizeMac(a.getAddress());
        String mb = CarStereoBridge.normalizeMac(b.getAddress());
        return !ma.isEmpty() && ma.equals(mb);
    }

    @SuppressLint("MissingPermission")
    private String readBestBtDeviceName(BluetoothDevice dev) {
        if (dev == null || !hasBluetoothConnectPermission()) return "";
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                String alias = safeStr(dev.getAlias());
                if (!CarStereoBridge.isPlaceholderBtName(alias)) {
                    return alias;
                }
            } catch (Throwable ignored) {}
        }
        try {
            String nm = safeStr(dev.getName());
            if (!CarStereoBridge.isPlaceholderBtName(nm)) {
                return nm;
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static boolean isDeviceConnected(BluetoothDevice device) {
        try {
            Method m = device.getClass().getMethod("isConnected");
            Object res = m.invoke(device);
            return res instanceof Boolean && (Boolean) res;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressLint("MissingPermission")
    public void refreshLastCallAsync() {
        bgExec.execute(() -> {
            if (EditionConfig.IS_CAR_STEREO && !lastBtConnected) {
                NativeBridge.nativeUpdateLastCall("", "", 0);
                mainHandler.post(listener::onSystemStateUpdated);
                return;
            }
            if (EditionConfig.IS_CAR_STEREO) {
                PhoneBridgeReceiver.Snapshot br = carStereoBridge.getPhoneBridgeSnapshot();
                if (br.fresh
                        && (br.callType == 1 || br.callType == 2)
                        && CarStereoBridge.isValidCallDisplay(br.callDisplay)) {
                    NativeBridge.nativeUpdateLastCall(br.callDisplay, br.callDate, br.callType);
                    mainHandler.post(listener::onSystemStateUpdated);
                    return;
                }
            }
            boolean found = false;
            if (appCtx.checkSelfPermission(Manifest.permission.READ_CALL_LOG)
                    == PackageManager.PERMISSION_GRANTED) {
                Cursor c = null;
                try {
                    String sel = CallLog.Calls.TYPE + " IN ("
                            + CallLog.Calls.INCOMING_TYPE + "," + CallLog.Calls.OUTGOING_TYPE + ")";
                    c = appCtx.getContentResolver().query(
                            CallLog.Calls.CONTENT_URI,
                            new String[]{CallLog.Calls.NUMBER, CallLog.Calls.CACHED_NAME, CallLog.Calls.DATE, CallLog.Calls.TYPE},
                            sel, null, CallLog.Calls.DATE + " DESC");
                    if (c != null) {
                        int scanned = 0;
                        while (scanned < 20 && c.moveToNext()) {
                            scanned++;
                            String num = safeStr(c.getString(0));
                            String name = safeStr(c.getString(1));
                            long dateMs = c.getLong(2);
                            int rawType = c.getInt(3);
                            int mappedType = (rawType == CallLog.Calls.OUTGOING_TYPE) ? 2 : 1;
                            if ((CarStereoBridge.isPlaceholderBtName(name) || !CarStereoBridge.isValidCallDisplay(name))
                                    && !num.isEmpty()) {
                                name = lookupSavedContactName(num);
                            }
                            String display = (!CarStereoBridge.isPlaceholderBtName(name) && CarStereoBridge.isValidCallDisplay(name))
                                    ? name : num;
                            if (CarStereoBridge.isValidCallDisplay(display)) {
                                String dateStr = (dateMs > 0L)
                                        ? new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(dateMs))
                                        : "";
                                NativeBridge.nativeUpdateLastCall(display, dateStr, mappedType);
                                mainHandler.post(listener::onSystemStateUpdated);
                                found = true;
                                break;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                } finally {
                    if (c != null) c.close();
                }
            }
            if (!found && EditionConfig.IS_CAR_STEREO) {
                carStereoBridge.queryOemLastCallFallback();
            }
        });
    }

    private String lookupSavedContactName(String phoneNumber) {
        if (phoneNumber == null || phoneNumber.isEmpty()) return "";
        if (appCtx.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return "";
        }
        Cursor c = null;
        try {
            Uri uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(phoneNumber));
            c = appCtx.getContentResolver().query(
                    uri,
                    new String[]{ContactsContract.PhoneLookup.DISPLAY_NAME},
                    null, null, null);
            if (c != null && c.moveToFirst()) {
                String n = safeStr(c.getString(0));
                if (!n.isEmpty()) return n;
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return "";
    }

    // -------------------------------------------------------------------------
    // Live Head-Unit Wi-Fi Signal Tracker (Android 7.1 API 25 – Android 16 API 36)
    // -------------------------------------------------------------------------

    @SuppressWarnings("deprecation")
    private void registerWifiTrackers() {
        if (!wifiReceiverRegistered) {
            try {
                IntentFilter f = new IntentFilter();
                f.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
                f.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
                f.addAction(WifiManager.RSSI_CHANGED_ACTION);
                f.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
                if (Build.VERSION.SDK_INT >= 33) {
                    appCtx.registerReceiver(wifiStateReceiver, f, Context.RECEIVER_EXPORTED);
                } else {
                    appCtx.registerReceiver(wifiStateReceiver, f);
                }
                wifiReceiverRegistered = true;
            } catch (Throwable ignored) {}
        }
        if (!wifiCallbackRegistered && connectivityManager != null) {
            try {
                NetworkRequest req = new NetworkRequest.Builder()
                        .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                        .build();
                connectivityManager.registerNetworkCallback(req, wifiNetworkCallback);
                wifiCallbackRegistered = true;
            } catch (Throwable ignored) {}
        }
        if (!internetCallbackRegistered && connectivityManager != null) {
            try {
                NetworkRequest netReq = new NetworkRequest.Builder()
                        .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                        .build();
                connectivityManager.registerNetworkCallback(netReq, internetNetworkCallback);
                internetCallbackRegistered = true;
            } catch (Throwable ignored) {}
        }
    }

    private void unregisterWifiTrackers() {
        if (wifiReceiverRegistered) {
            try {
                appCtx.unregisterReceiver(wifiStateReceiver);
            } catch (Throwable ignored) {}
            wifiReceiverRegistered = false;
        }
        if (wifiCallbackRegistered && connectivityManager != null) {
            try {
                connectivityManager.unregisterNetworkCallback(wifiNetworkCallback);
            } catch (Throwable ignored) {}
            wifiCallbackRegistered = false;
        }
        if (internetCallbackRegistered && connectivityManager != null) {
            try {
                connectivityManager.unregisterNetworkCallback(internetNetworkCallback);
            } catch (Throwable ignored) {}
            internetCallbackRegistered = false;
        }
        wifiCallbackConnected = false;
        wifiCallbackRssi = Integer.MIN_VALUE;
    }

    @SuppressWarnings("deprecation")
    public void refreshWifiAsync() {
        bgExec.execute(() -> {
            boolean enabled = false;
            boolean connected = false;
            int rssi = Integer.MIN_VALUE;

            try {
                if (wifiManager != null) {
                    enabled = wifiManager.isWifiEnabled();
                }
            } catch (Throwable ignored) {}

            if (!enabled) {
                NativeBridge.nativeUpdateWifi(false, false, -1);
                mainHandler.post(listener::onSystemStateUpdated);
                return;
            }

            if (wifiCallbackConnected) {
                connected = true;
                if (wifiCallbackRssi > -127 && wifiCallbackRssi < 0) {
                    rssi = wifiCallbackRssi;
                }
            }

            if (connectivityManager != null) {
                try {
                    Network activeNet = connectivityManager.getActiveNetwork();
                    if (activeNet != null) {
                        NetworkCapabilities caps = connectivityManager.getNetworkCapabilities(activeNet);
                        if (caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                            connected = true;
                            if (Build.VERSION.SDK_INT >= 29) {
                                int sig = caps.getSignalStrength();
                                if (sig > -127 && sig < 0) {
                                    rssi = sig;
                                } else {
                                    Object ti = caps.getTransportInfo();
                                    if (ti instanceof WifiInfo) {
                                        int infoRssi = ((WifiInfo) ti).getRssi();
                                        if (infoRssi > -127 && infoRssi < 0) {
                                            rssi = infoRssi;
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}

                if (!connected) {
                    try {
                        NetworkInfo ni = connectivityManager.getNetworkInfo(ConnectivityManager.TYPE_WIFI);
                        if (ni != null && ni.isConnected()) {
                            connected = true;
                        }
                    } catch (Throwable ignored) {}
                }
            }

            if (wifiManager != null) {
                try {
                    WifiInfo info = wifiManager.getConnectionInfo();
                    if (info != null) {
                        int infoRssi = info.getRssi();
                        boolean validRssi = infoRssi > -127 && infoRssi < 0;
                        if (!connected && validRssi
                                && (info.getSupplicantState() == SupplicantState.COMPLETED
                                || info.getNetworkId() != -1
                                || info.getLinkSpeed() > 0)) {
                            connected = true;
                        }
                        if (connected && (rssi <= -127 || rssi >= 0) && validRssi) {
                            rssi = infoRssi;
                        }
                    }
                } catch (Throwable ignored) {}
            }

            int level;
            if (!connected) {
                level = 0;
            } else if (rssi > -127 && rssi < 0) {
                level = mapWifiRssiToLevel(rssi);
            } else {
                level = 3;
            }

            NativeBridge.nativeUpdateWifi(true, connected, level);
            mainHandler.post(listener::onSystemStateUpdated);
            if (connected && !weatherSyncedOnce && weatherSyncAllowed && !displayBlackout) {
                refreshWeatherAsync(false);
            }
        });
    }

    private static int mapWifiRssiToLevel(int rssiDbm) {
        if (rssiDbm >= -55) return 4;
        if (rssiDbm >= -67) return 3;
        if (rssiDbm >= -78) return 2;
        return 1;
    }

    // -------------------------------------------------------------------------
    // GPS & Automotive Power-Aware Weather Sync (Open-Meteo, 50-min interval, ACC/Screen aware)
    // -------------------------------------------------------------------------

    private void registerPowerAndAccReceiver() {
        if (powerReceiverRegistered) return;
        lastObservedDeepSleepMs = Math.max(0L, SystemClock.elapsedRealtime() - SystemClock.uptimeMillis());
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(Intent.ACTION_SCREEN_OFF);
            f.addAction(Intent.ACTION_SCREEN_ON);
            f.addAction(Intent.ACTION_USER_PRESENT);
            f.addAction(Intent.ACTION_SHUTDOWN);
            f.addAction("android.intent.action.QUICKBOOT_POWEROFF");
            f.addAction("android.intent.action.QUICKBOOT_POWERON");
            f.addAction("com.htc.intent.action.QUICKBOOT_POWERON");
            f.addAction("android.intent.action.ACTION_BOOT_IPO");
            f.addAction("autochips.intent.action.QB_POWERON");
            // NWD K2401 / K2501 / K4811 exact MCU & Wake/Sleep broadcasts
            f.addAction(CarBootWakeReceiver.ACTION_NWD_MCU_STATE);
            f.addAction(CarBootWakeReceiver.ACTION_NWD_AUTO_WAKE_STATE);
            f.addAction(CarBootWakeReceiver.ACTION_NWD_SYS_AUTO_WAKEUP);
            f.addAction(CarBootWakeReceiver.ACTION_NWD_OS_WAKE_UP);
            f.addAction(CarBootWakeReceiver.ACTION_NWD_INIT_FINISH);
            f.addAction(CarBootWakeReceiver.ACTION_NWD_BG_MEDIA);
            f.addAction("com.nwd.ACTION_OS_SLEEP");
            f.addAction("com.nwd.action.ACTION_MCU_POWER_OFF");
            f.addAction("com.nwd.action.ACTION_APP_IN_OUT");
            // Other Android Car Head Unit ACC ON / ACC OFF broadcasts
            f.addAction("android.intent.action.ACC_OFF");
            f.addAction("android.intent.action.ACC_ON");
            f.addAction("com.fyt.boot.ACCON");
            f.addAction("com.fyt.boot.ACCOFF");
            f.addAction("com.qf.action.ACC_ON");
            f.addAction("com.qf.action.ACC_OFF");
            f.addAction("com.carboy.action.ACC_ON");
            f.addAction("com.carboy.action.ACC_OFF");
            f.addAction("com.syu.ms.acc_off");
            f.addAction("com.syu.ms.acc_on");
            f.addAction("com.car.acc.off");
            f.addAction("com.car.acc.on");
            f.addAction("com.tw.acc.off");
            f.addAction("com.tw.acc.on");
            f.addAction("com.hct.acc.off");
            f.addAction("com.hct.acc.on");
            f.addAction("com.xyauto.acc.off");
            f.addAction("com.xyauto.acc.on");
            f.addAction("com.android.ecar.recv.action.ACC_OFF");
            f.addAction("com.android.ecar.recv.action.ACC_ON");
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(powerAndAccReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(powerAndAccReceiver, f);
            }
            powerReceiverRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterPowerAndAccReceiver() {
        if (!powerReceiverRegistered) return;
        try {
            appCtx.unregisterReceiver(powerAndAccReceiver);
        } catch (Throwable ignored) {}
        powerReceiverRegistered = false;
    }

    private boolean isDeviceScreenInteractive() {
        try {
            PowerManager pm = (PowerManager) appCtx.getSystemService(Context.POWER_SERVICE);
            return pm == null || pm.isInteractive();
        } catch (Throwable ignored) {
            return true;
        }
    }

    private void onPowerOrScreenOff() {
        mainHandler.removeCallbacks(mediaProgressTicker);
        carStereoBridge.onLauncherPause();
        stopWeatherSync();
        pauseLocationUpdates();
    }

    private void onPowerOrScreenOn() {
        displayBlackout = false;
        weatherSyncAllowed = true;
        carStereoBridge.onLauncherResume();
        startLocationUpdates();
        // Sync weather on ignition/screen wake (with 60s anti-bounce guard) + schedule every 50 min
        long elapsed = System.currentTimeMillis() - lastWeatherFetchMs;
        if (lastWeatherFetchMs == 0L || elapsed >= WEATHER_WAKE_DEBOUNCE_MS) {
            refreshWeatherAsync(true, false);
        }
        scheduleNextWeatherSync();
        if (isResumed) {
            refreshMediaController();
            refreshWifiAsync();
        }
    }

    private void startWeatherSync(boolean syncNow) {
        if (!isDeviceScreenInteractive() || displayBlackout) {
            stopWeatherSync();
            return;
        }
        weatherSyncAllowed = true;
        if (syncNow) {
            refreshWeatherAsync(false);
        }
        scheduleNextWeatherSync();
    }

    private void scheduleNextWeatherSync() {
        mainHandler.removeCallbacks(weatherSyncRunnable);
        if (weatherSyncAllowed && !displayBlackout && isDeviceScreenInteractive()) {
            mainHandler.postDelayed(weatherSyncRunnable, WEATHER_SYNC_INTERVAL_MS);
        }
    }

    private void stopWeatherSync() {
        weatherSyncAllowed = false;
        mainHandler.removeCallbacks(weatherSyncRunnable);
        final HttpURLConnection conn = activeWeatherConn;
        if (conn != null) {
            // Disconnect off main thread to avoid NetworkOnMainThreadException on Android
            new Thread(() -> {
                try {
                    conn.disconnect();
                } catch (Throwable ignored) {}
            }).start();
        }
    }

    private void pauseLocationUpdates() {
        try {
            if (locationManager != null) {
                locationManager.removeUpdates(locationListener);
            }
        } catch (Throwable ignored) {}
    }

    @SuppressLint("MissingPermission")
    public void startLocationUpdates() {
        if (locationManager == null || !weatherSyncAllowed || displayBlackout) return;
        boolean fine = appCtx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        boolean coarse = appCtx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)
                == PackageManager.PERMISSION_GRANTED;
        if (!fine && !coarse) return;

        try {
            if (fine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1200L, 2f, locationListener, Looper.getMainLooper());
            }
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 30000L, 200f, locationListener, Looper.getMainLooper());
            }
            if (fine && locationManager.isProviderEnabled(LocationManager.PASSIVE_PROVIDER)) {
                locationManager.requestLocationUpdates(LocationManager.PASSIVE_PROVIDER, 15000L, 50f, locationListener, Looper.getMainLooper());
            }
            Location bestLast = null;
            List<String> providers = locationManager.getProviders(true);
            if (providers != null) {
                for (String p : providers) {
                    try {
                        Location cand = locationManager.getLastKnownLocation(p);
                        if (cand != null && (bestLast == null || cand.getTime() > bestLast.getTime())) {
                            bestLast = cand;
                        }
                    } catch (Throwable ignored) {}
                }
            }
            if (bestLast != null) {
                locationListener.onLocationChanged(bestLast);
            }
        } catch (Throwable ignored) {}
    }

    public void refreshWeatherAsync(final boolean force) {
        refreshWeatherAsync(force, force);
    }

    private void refreshWeatherAsync(final boolean force, final boolean allowOfflineToast) {
        if (!force && (!weatherSyncAllowed || displayBlackout || !isDeviceScreenInteractive())) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!force) {
            if (weatherSyncedOnce && lastWeatherFetchMs > 0L && (now - lastWeatherFetchMs) < WEATHER_SYNC_INTERVAL_MS) {
                return;
            }
            if (lastWeatherAttemptMs > 0L && (now - lastWeatherAttemptMs) < WEATHER_RETRY_COOLDOWN_MS) {
                return;
            }
        }
        lastWeatherAttemptMs = now;
        bgExec.execute(() -> {
            if (!force && (!weatherSyncAllowed || displayBlackout || !isDeviceScreenInteractive())) {
                return;
            }
            // If car stereo has no GPS fix yet (indoors / no GMS NETWORK_PROVIDER), auto-locate via IP-Geo!
            if (!hasGpsCoords && !hasIpGeoCoords) {
                resolveLocationViaIpGeo();
            }
            final double lat = lastLat;
            final double lon = lastLon;
            final boolean fetchedWithGps = hasGpsCoords;

            HttpURLConnection conn = null;
            boolean syncedOk = false;
            try {
                String urlStr = String.format(
                        Locale.US,
                        "https://api.open-meteo.com/v1/forecast?latitude=%.4f&longitude=%.4f&current=temperature_2m,apparent_temperature,weather_code,is_day,wind_speed_10m,wind_gusts_10m,relative_humidity_2m&timezone=auto",
                        lat, lon);
                conn = openHttpWithTlsFallback(urlStr, 6500, true);
                if (conn != null && conn.getResponseCode() == 200) {
                    String json = readHttpStream(conn.getInputStream());
                    if (!force && (!weatherSyncAllowed || displayBlackout)) {
                        return;
                    }

                    int currentIdx = json.indexOf("\"current\":");
                    if (currentIdx < 0) currentIdx = json.indexOf("\"current\"");
                    String sub = currentIdx >= 0 ? json.substring(currentIdx) : json;
                    double temp = extractJsonNumber(sub, "\"temperature_2m\":", 28.0);
                    double feels = extractJsonNumber(sub, "\"apparent_temperature\":", temp);
                    int wmo = (int) Math.round(extractJsonNumber(sub, "\"weather_code\":", 0.0));
                    int localHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
                    double defaultIsDay = (localHour >= 6 && localHour < 18) ? 1.0 : 0.0;
                    boolean isDay = extractJsonNumber(sub, "\"is_day\":", defaultIsDay) >= 0.5;
                    int windKmh = (int) Math.round(extractJsonNumber(sub, "\"wind_speed_10m\":", 0.0));
                    int gustKmh = (int) Math.round(extractJsonNumber(sub, "\"wind_gusts_10m\":", windKmh));
                    int humidity = (int) Math.round(extractJsonNumber(sub, "\"relative_humidity_2m\":", -1.0));

                    String city = resolveCityName(lat, lon);
                    lastWeatherFetchMs = System.currentTimeMillis();
                    weatherSyncedOnce = true;
                    if (fetchedWithGps) {
                        weatherFetchedWithRealGps = true;
                    }
                    syncedOk = true;
                    NativeBridge.nativeUpdateWeather(
                            (int) Math.round(temp),
                            (int) Math.round(feels),
                            wmo,
                            isDay,
                            windKmh,
                            gustKmh,
                            humidity,
                            city,
                            true);
                    mainHandler.post(listener::onSystemStateUpdated);
                }
            } catch (Throwable ignored) {
                // Offline head unit or aborted on ACC OFF / Screen OFF
            } finally {
                if (activeWeatherConn == conn) {
                    activeWeatherConn = null;
                }
                if (conn != null) conn.disconnect();
            }

            if (!syncedOk && !weatherOfflineToastShown && (allowOfflineToast || !weatherSyncedOnce)) {
                weatherOfflineToastShown = true;
                mainHandler.post(() -> {
                    try {
                        Toast.makeText(
                                appCtx,
                                "Connect Wi-Fi / 4G to sync weather",
                                Toast.LENGTH_SHORT).show();
                    } catch (Throwable ignored) {}
                });
            }
        });
    }

    /**
     * Opens an HTTPS URL, and transparently falls back to plain HTTP on older Android 7.1-9 car stereos
     * whose pre-2021 CA trust store lacks ISRG Root X1 (causing SSLHandshakeException on Let's Encrypt).
     */
    private HttpURLConnection openHttpWithTlsFallback(String httpsUrl, int timeoutMs, boolean trackActiveWeather) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(httpsUrl).openConnection();
            if (trackActiveWeather) activeWeatherConn = conn;
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestMethod("GET");
            conn.setRequestProperty("User-Agent", "DriveOS-CarStereo/1.2");
            conn.getResponseCode();
            return conn;
        } catch (IOException ioEx) {
            if (!isTlsFailure(ioEx) || !httpsUrl.startsWith("https://")) {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
                throw ioEx;
            }
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
            String httpUrl = "http://" + httpsUrl.substring(8);
            HttpURLConnection httpConn = (HttpURLConnection) new URL(httpUrl).openConnection();
            if (trackActiveWeather) activeWeatherConn = httpConn;
            httpConn.setConnectTimeout(timeoutMs);
            httpConn.setReadTimeout(timeoutMs);
            httpConn.setInstanceFollowRedirects(true);
            httpConn.setRequestMethod("GET");
            httpConn.setRequestProperty("User-Agent", "DriveOS-CarStereo/1.2");
            httpConn.getResponseCode();
            return httpConn;
        }
    }

    private static boolean isTlsFailure(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 6) {
            if (cur instanceof SSLException
                    || cur instanceof java.security.cert.CertificateException
                    || cur instanceof java.security.GeneralSecurityException) {
                return true;
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private static String readHttpStream(InputStream is) throws IOException {
        BufferedReader br = new BufferedReader(new InputStreamReader(is));
        StringBuilder sb = new StringBuilder();
        String line;
        while ((line = br.readLine()) != null) {
            sb.append(line);
        }
        br.close();
        return sb.toString();
    }

    private void resolveLocationViaIpGeo() {
        // Provider 1: GeoJS (HTTPS, works globally with zero API key)
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("https://get.geojs.io/v1/ip/geo.json").openConnection();
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                String json = readHttpStream(conn.getInputStream());
                String latS = extractJsonString(json, "\"latitude\"");
                String lonS = extractJsonString(json, "\"longitude\"");
                double lat = latS.isEmpty() ? Double.NaN : Double.parseDouble(latS);
                double lon = lonS.isEmpty() ? Double.NaN : Double.parseDouble(lonS);
                if (!Double.isNaN(lat) && !Double.isNaN(lon) && Math.abs(lat) <= 90.0 && Math.abs(lon) <= 180.0) {
                    if (!hasGpsCoords) {
                        lastLat = lat;
                        lastLon = lon;
                        hasIpGeoCoords = true;
                        String city = extractJsonString(json, "\"city\"");
                        if (city.isEmpty()) city = extractJsonString(json, "\"region\"");
                        if (!city.isEmpty()) ipGeoCity = city;
                    }
                    return;
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }

        // Provider 2: ip-api.com over plain HTTP (bulletproof on legacy Android 7.1-9 CA stores!)
        conn = null;
        try {
            conn = (HttpURLConnection) new URL("http://ip-api.com/json/?fields=status,lat,lon,city,regionName").openConnection();
            conn.setConnectTimeout(4500);
            conn.setReadTimeout(4500);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() == 200) {
                String json = readHttpStream(conn.getInputStream());
                double lat = extractJsonNumber(json, "\"lat\":", Double.NaN);
                double lon = extractJsonNumber(json, "\"lon\":", Double.NaN);
                if (!Double.isNaN(lat) && !Double.isNaN(lon) && Math.abs(lat) <= 90.0 && Math.abs(lon) <= 180.0) {
                    if (!hasGpsCoords) {
                        lastLat = lat;
                        lastLon = lon;
                        hasIpGeoCoords = true;
                        String city = extractJsonString(json, "\"city\"");
                        if (city.isEmpty()) city = extractJsonString(json, "\"regionName\"");
                        if (!city.isEmpty()) ipGeoCity = city;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private String resolveCityName(double lat, double lon) {
        // 1. Standard Android Geocoder (if GMS present)
        try {
            if (Geocoder.isPresent()) {
                Geocoder gc = new Geocoder(appCtx, Locale.getDefault());
                List<Address> list = gc.getFromLocation(lat, lon, 1);
                if (list != null && !list.isEmpty()) {
                    Address a = list.get(0);
                    if (a.getLocality() != null && !a.getLocality().isEmpty()) return a.getLocality();
                    if (a.getSubAdminArea() != null && !a.getSubAdminArea().isEmpty()) return a.getSubAdminArea();
                    if (a.getAdminArea() != null && !a.getAdminArea().isEmpty()) return a.getAdminArea();
                }
            }
        } catch (Throwable ignored) {}

        // 2. HTTP Reverse Geocode fallback for non-GMS Chinese Android Car Stereos
        HttpURLConnection conn = null;
        try {
            String lang = Locale.getDefault().getLanguage();
            if (lang == null || lang.isEmpty()) lang = "en";
            String urlStr = String.format(
                    Locale.US,
                    "https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=%.4f&longitude=%.4f&localityLanguage=%s",
                    lat, lon, lang);
            conn = openHttpWithTlsFallback(urlStr, 4500, false);
            if (conn != null && conn.getResponseCode() == 200) {
                String json = readHttpStream(conn.getInputStream());
                String city = extractJsonString(json, "\"locality\"");
                if (city.isEmpty()) city = extractJsonString(json, "\"city\"");
                if (city.isEmpty()) city = extractJsonString(json, "\"principalSubdivision\"");
                if (!city.isEmpty()) return city;
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }

        // 3. Cached IP-Geo city fallback
        if (ipGeoCity != null && !ipGeoCity.isEmpty()) {
            return ipGeoCity;
        }
        return hasGpsCoords ? "Your Location" : "Local Weather";
    }

    private static String extractJsonString(String json, String quotedKey) {
        int i = json.indexOf(quotedKey);
        if (i < 0) return "";
        int colon = json.indexOf(':', i + quotedKey.length());
        if (colon < 0) return "";
        int q1 = json.indexOf('"', colon + 1);
        if (q1 < 0) return "";
        StringBuilder sb = new StringBuilder();
        int idx = q1 + 1;
        while (idx < json.length()) {
            char ch = json.charAt(idx++);
            if (ch == '\\' && idx < json.length()) {
                char esc = json.charAt(idx++);
                if (esc == 'u' && idx + 4 <= json.length()) {
                    try {
                        sb.append((char) Integer.parseInt(json.substring(idx, idx + 4), 16));
                        idx += 4;
                    } catch (Throwable ignored) {}
                } else {
                    sb.append(esc);
                }
            } else if (ch == '"') {
                break;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString().trim();
    }

    private static double extractJsonNumber(String json, String key, double fallback) {
        int i = json.indexOf(key);
        if (i < 0) return fallback;
        int start = i + key.length();
        while (start < json.length() && (json.charAt(start) == ' ')) start++;
        int end = start;
        while (end < json.length()) {
            char ch = json.charAt(end);
            if ((ch >= '0' && ch <= '9') || ch == '.' || ch == '-') end++;
            else break;
        }
        try {
            return Double.parseDouble(json.substring(start, end));
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // -------------------------------------------------------------------------
    // Safe Memory-Bounded Wallpaper Import (never OOMs 1GB Android 7.1!)
    // -------------------------------------------------------------------------

    public String importWallpaperUri(Uri uri, int targetW, int targetH) {
        // Preserve exact screen aspect ratio (never squish ultrawide 2400x1080 or 2000x1200 to 16:9!)
        int rawW = Math.max(640, targetW);
        int rawH = Math.max(360, targetH);
        int maxDim = 2048;
        int tw = rawW;
        int th = rawH;
        if (tw > maxDim || th > maxDim) {
            float down = Math.min((float) maxDim / tw, (float) maxDim / th);
            tw = Math.max(640, Math.round(tw * down));
            th = Math.max(360, Math.round(th * down));
        }

        try {
            // 1. Read EXIF orientation so portrait/rotated phone photos auto-rotate upright
            int rotationDeg = 0;
            boolean flipH = false;
            try (InputStream exIn = appCtx.getContentResolver().openInputStream(uri)) {
                if (exIn != null) {
                    android.media.ExifInterface exif = new android.media.ExifInterface(exIn);
                    int orient = exif.getAttributeInt(
                            android.media.ExifInterface.TAG_ORIENTATION,
                            android.media.ExifInterface.ORIENTATION_NORMAL);
                    switch (orient) {
                        case android.media.ExifInterface.ORIENTATION_ROTATE_90: rotationDeg = 90; break;
                        case android.media.ExifInterface.ORIENTATION_ROTATE_180: rotationDeg = 180; break;
                        case android.media.ExifInterface.ORIENTATION_ROTATE_270: rotationDeg = 270; break;
                        case android.media.ExifInterface.ORIENTATION_FLIP_HORIZONTAL: flipH = true; break;
                        case android.media.ExifInterface.ORIENTATION_FLIP_VERTICAL: rotationDeg = 180; flipH = true; break;
                        case android.media.ExifInterface.ORIENTATION_TRANSPOSE: rotationDeg = 90; flipH = true; break;
                        case android.media.ExifInterface.ORIENTATION_TRANSVERSE: rotationDeg = 270; flipH = true; break;
                        default: break;
                    }
                }
            } catch (Throwable ignored) {}

            // 2. Decode image bounds first (zero wasted RAM on 12MP/50MP photos!)
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
                if (is == null) return null;
                BitmapFactory.decodeStream(is, null, bounds);
            }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;

            boolean swapAxes = (rotationDeg == 90 || rotationDeg == 270);
            int srcW = swapAxes ? bounds.outHeight : bounds.outWidth;
            int srcH = swapAxes ? bounds.outWidth : bounds.outHeight;

            int sample = 1;
            while ((srcW / (sample * 2)) >= tw && (srcH / (sample * 2)) >= th) {
                sample *= 2;
            }
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = sample;
            opts.inPreferredConfig = Bitmap.Config.ARGB_8888;
            Bitmap decoded;
            try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
                if (is == null) return null;
                decoded = BitmapFactory.decodeStream(is, null, opts);
            }
            if (decoded == null) return null;

            // 3. Apply EXIF rotation/flip + smooth bilinear CENTER_CROP to exact screen resolution
            if (rotationDeg != 0 || flipH) {
                android.graphics.Matrix m = new android.graphics.Matrix();
                if (flipH) m.postScale(-1f, 1f);
                if (rotationDeg != 0) m.postRotate(rotationDeg);
                Bitmap rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.getWidth(), decoded.getHeight(), m, true);
                if (rotated != decoded) decoded.recycle();
                decoded = rotated;
            }

            Bitmap out = Bitmap.createBitmap(tw, th, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            float scale = Math.max((float) tw / decoded.getWidth(), (float) th / decoded.getHeight());
            float sw = decoded.getWidth() * scale;
            float sh = decoded.getHeight() * scale;
            android.graphics.RectF dst = new android.graphics.RectF(
                    (tw - sw) * 0.5f, (th - sh) * 0.5f,
                    (tw + sw) * 0.5f, (th + sh) * 0.5f);
            android.graphics.Paint filterPaint = new android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG | android.graphics.Paint.FILTER_BITMAP_FLAG);
            c.drawBitmap(decoded, null, dst, filterPaint);
            decoded.recycle();

            // 4. Apply subtle Rust vignette scrim so white dashboard text stays crisp
            NativeBridge.nativeRenderBackground(out, 6);

            // 5. Atomic save (prevents corrupt wallpaper if car ignition turns off mid-write)
            File tmpFile = new File(appCtx.getFilesDir(), "custom_bg.jpg.tmp");
            File outFile = new File(appCtx.getFilesDir(), "custom_bg.jpg");
            try (FileOutputStream fos = new FileOutputStream(tmpFile)) {
                out.compress(Bitmap.CompressFormat.JPEG, 92, fos);
            }
            out.recycle();
            if (!tmpFile.renameTo(outFile)) {
                if (outFile.exists()) outFile.delete();
                if (!tmpFile.renameTo(outFile)) return null;
            }
            return outFile.getAbsolutePath();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }
}
