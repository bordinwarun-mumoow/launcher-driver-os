package com.rustcar.launcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.app.ActivityManager;
import android.app.ActivityOptions;
import android.app.PendingIntent;
import android.app.usage.UsageStats;
import android.app.usage.UsageStatsManager;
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
import android.content.ServiceConnection;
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
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.MediaDescription;
import android.media.MediaMetadata;
import android.media.audiofx.AudioEffect;
import android.media.audiofx.BassBoost;
import android.media.audiofx.Equalizer;
import android.media.audiofx.Virtualizer;
import android.media.session.MediaController;
import android.media.session.MediaSession;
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
import android.os.IBinder;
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
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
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
import java.util.LinkedHashMap;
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
        public final ComponentName launchComponent;

        public AppEntry(String packageName, String label, boolean isSystem) {
            this(packageName, label, isSystem, null);
        }

        public AppEntry(String packageName, String label, boolean isSystem, ComponentName launchComponent) {
            this.packageName = packageName;
            this.label = label;
            this.isSystem = isSystem;
            this.launchComponent = launchComponent;
        }
    }

    public static final class RecentAppItem {
        public final String packageName;
        public final String label;
        public final long lastUsedMs;
        public final boolean isPlaying;
        public final boolean isRunning;

        public RecentAppItem(String packageName, String label, long lastUsedMs, boolean isPlaying, boolean isRunning) {
            this.packageName = packageName;
            this.label = label;
            this.lastUsedMs = lastUsedMs;
            this.isPlaying = isPlaying;
            this.isRunning = isRunning;
        }
    }

    public interface UpdateListener {
        void onSystemStateUpdated();
        void onAlbumArtUpdated(Bitmap art);
        void onAppsLoaded();
        void onPowerStateChanged(boolean powerOn);
        void onOpenBuiltInRecentsRequested();
    }

    private final Context appCtx;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService bgExec = Executors.newSingleThreadExecutor();
    private final ExecutorService iconExec = Executors.newFixedThreadPool(2);
    private final UpdateListener listener;

    private static final String PREFS_RECENT_APPS = "driveos_recent_apps";
    private static final String KEY_RECENT_APPS_LIST = "mru_entries";
    private static final int MAX_RECENT_APPS = 16;
    private final LinkedHashMap<String, Long> recentAppsMru = new LinkedHashMap<>();
    private volatile boolean activityWindowFocused = true;
    private volatile boolean nativeRecentsConfirmedUnavailable = false;
    private volatile int recentsAttemptSeq = 0;
    private volatile boolean btKeepAliveServiceBound = false;
    private volatile boolean localNonBtPlayingFlag = false;
    private volatile boolean phoneLinkFgFlag = false;

    private final ServiceConnection btKeepAliveServiceConn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder service) {}

        @Override
        public void onServiceDisconnected(ComponentName name) {
            btKeepAliveServiceBound = false;
        }
    };

    private final AudioManager audioManager;
    private final CarStereoBridge carStereoBridge;
    private final CallAudioRecoveryManager callAudioRecovery;
    private final LocalDeviceTelemetry localTelemetry;
    private final OverVolumeController overVolume;
    private final GitHubOtaUpdater otaUpdater;
    // Ultra-low-resource 60s zero-body HEAD probe (~350 bytes/min = ~21 KB/hr; 0% CPU when paused/sleep/update found)
    private static final long OTA_POLL_INTERVAL_MS = 60_000L;
    private volatile boolean autoCheckOtaEnabled = true;
    private final Runnable otaAutoCheckRunnable = new Runnable() {
        @Override
        public void run() {
            if (!autoCheckOtaEnabled || !isResumed || displayBlackout || !isDeviceScreenInteractive()) {
                return;
            }
            if (otaUpdater.isUpdateAlreadyDetected()) {
                return;
            }
            otaUpdater.checkQuietlyIfDue();
            mainHandler.removeCallbacks(this);
            if (autoCheckOtaEnabled && !otaUpdater.isUpdateAlreadyDetected()) {
                mainHandler.postDelayed(this, OTA_POLL_INTERVAL_MS);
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
    private volatile boolean eqEnabled = false;
    private volatile boolean eqSuspendedForCall = false;
    private volatile String lastAppliedEqCsv = "";
    private volatile String lastMediaSourcePkg = "";

    private static final long CAR_BT_KEEPALIVE_MS = 15_000L;
    private final Runnable carBtKeepaliveRunnable = new Runnable() {
        @Override
        public void run() {
            if (!EditionConfig.IS_CAR_STEREO || !isResumed || displayBlackout) return;
            carStereoBridge.refreshNwdStateAsync();
            refreshBluetoothAsync();
            mainHandler.removeCallbacks(this);
            mainHandler.postDelayed(this, CAR_BT_KEEPALIVE_MS);
        }
    };

    // Universal MediaSession + Background Audio/Video observer (tracks ALL active app sessions,
    // custom video/audio notifications, legacy broadcasts, and API 26+ AudioPlaybackCallback streams!)
    private static final int MEDIA_SRC_NONE = 0;
    private static final int MEDIA_SRC_SESSION = 1;
    private static final int MEDIA_SRC_NOTIFICATION = 2;
    private static final int MEDIA_SRC_BT_AUDIO = 3;
    private static final int MEDIA_SRC_BROADCAST = 4;
    private static final int MEDIA_SRC_RAW_AUDIO = 5;
    private static final long MAX_VALID_MEDIA_DURATION_MS = 24L * 3600L * 1000L; // 24h cap (filters live TIME_UNSET)

    private MediaSessionManager mediaSessionManager;
    private boolean sessionsListenerRegistered = false;
    private boolean mediaBroadcastRegistered = false;
    private boolean isResumed = false;
    private MediaController activeMediaController;
    private CarNotificationListener.MediaNotificationInfo activeMediaNotification;
    private volatile int displayedMediaSource = MEDIA_SRC_NONE;
    private volatile boolean displayedMediaPlaying = false;
    private volatile String displayedMediaPackage = "";
    private volatile boolean api26MediaAudioActive = false;
    private volatile Object api26MediaPlaybackCallback;
    private volatile long lastLocalMediaActiveMs = 0L;
    private volatile long lastBtAudioActiveMs = 0L;
    private final List<MediaController> trackedControllers = new ArrayList<>();
    private final HashMap<MediaController, MediaController.Callback> controllerCallbacks = new HashMap<>();
    private final HashMap<MediaSession.Token, Long> sessionLastActiveMs = new HashMap<>();

    // Bounded cover-art / video-thumbnail LRU cache (8 recent items max, ~3MB ceiling, zero flicker)
    private final LruCache<String, Bitmap> albumArtCache = new LruCache<String, Bitmap>(8) {
        @Override
        protected int sizeOf(String key, Bitmap value) {
            return 1;
        }
    };
    private volatile String currentArtKey = "";
    private volatile boolean currentArtIsReal = false;
    private volatile long currentArtRequestId = 0L;
    private volatile String currentArtRetryKey = "";
    private volatile int currentArtRetryCount = 0;

    // Track-change & seek-grace state so streaming progress bar NEVER drifts or sticks at track end!
    private volatile String currentMediaTrackKey = "";
    private volatile long currentTrackStartElapsedMs = 0L;
    private volatile String lastSeekTrackKey = "";
    private volatile long lastSeekTargetMs = -1L;
    private volatile long lastSeekElapsedMs = 0L;
    private static final long SEEK_GRACE_WINDOW_MS = 2_200L;
    private static final long MEDIA_TICK_INTERVAL_MS = 500L;

    private final Runnable mediaRefreshDebouncedRunnable = new Runnable() {
        @Override
        public void run() {
            refreshMediaController();
        }
    };

    private final Runnable artRetryRunnable = new Runnable() {
        @Override
        public void run() {
            if (!isResumed || displayBlackout || currentArtIsReal) return;
            if (displayedMediaSource == MEDIA_SRC_NONE) return;
            pushCurrentMediaState();
        }
    };

    // Fallback metadata from legacy/OEM music & video broadcasts (works even before Notification Access)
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
                    applyActiveSessions(mergeNotificationMediaSessions(controllers));
                }
            };

    private final BroadcastReceiver mediaBroadcastReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            String track = firstNonEmpty(
                    safeStr(intent.getStringExtra("track")),
                    safeStr(intent.getStringExtra("title")),
                    safeStr(intent.getStringExtra("TRACK_NAME")));
            String artist = firstNonEmpty(
                    safeStr(intent.getStringExtra("artist")),
                    safeStr(intent.getStringExtra("ARTIST_NAME")));
            String album = firstNonEmpty(
                    safeStr(intent.getStringExtra("album")),
                    safeStr(intent.getStringExtra("ALBUM_NAME")));
            boolean bcTrackChanged = !track.isEmpty() && !track.equals(bcTitle);
            if (!track.isEmpty()) bcTitle = track;
            if (!artist.isEmpty()) bcArtist = artist;
            else if (bcTrackChanged) bcArtist = "";
            if (!album.isEmpty()) bcAlbum = album;
            else if (bcTrackChanged) bcAlbum = "";
            if (intent.hasExtra("playing")) {
                bcPlaying = intent.getBooleanExtra("playing", bcPlaying);
            } else if (intent.hasExtra("isplaying")) {
                bcPlaying = intent.getBooleanExtra("isplaying", bcPlaying);
            } else if (act.endsWith("playbackcomplete") || act.endsWith("ACTION_PAUSED")) {
                bcPlaying = false;
            } else if (act.endsWith("ACTION_TRACK_STARTED")) {
                bcPlaying = true;
            }
            long dur = intent.getLongExtra("duration", 0L);
            if (dur <= 0L) dur = intent.getIntExtra("duration", 0);
            if (dur > 0L && dur <= MAX_VALID_MEDIA_DURATION_MS) bcDurationMs = dur;
            else if (bcTrackChanged) bcDurationMs = 0L;
            long pos = intent.getLongExtra("position", -1L);
            if (pos < 0L) pos = intent.getIntExtra("position", -1);
            if (pos >= 0L) {
                bcPositionMs = pos;
                bcUpdateElapsedMs = SystemClock.elapsedRealtime();
            } else if (bcTrackChanged) {
                bcPositionMs = 0L;
                bcUpdateElapsedMs = SystemClock.elapsedRealtime();
            }
            String extraPkg = firstNonEmpty(
                    safeStr(intent.getStringExtra("package")),
                    safeStr(intent.getStringExtra("packageName")),
                    safeStr(intent.getStringExtra("app-package")));
            if (!extraPkg.isEmpty()) {
                bcPackage = extraPkg;
            } else if (act.startsWith("com.spotify.")) {
                bcPackage = "com.spotify.music";
            } else if (act.startsWith("com.maxmpz.audioplayer.")) {
                bcPackage = "com.maxmpz.audioplayer";
            } else if (act.startsWith("org.videolan.vlc.")) {
                bcPackage = "org.videolan.vlc";
            } else if (act.startsWith("com.apple.android.music.")) {
                bcPackage = "com.apple.android.music";
            } else if (act.startsWith("com.soundcloud.android.")) {
                bcPackage = "com.soundcloud.android";
            } else if (act.startsWith("com.sec.android.app.music.")) {
                bcPackage = "com.sec.android.app.music";
            } else if (act.startsWith("com.miui.player.")) {
                bcPackage = "com.miui.player";
            } else if (act.startsWith("com.amazon.mp3.")) {
                bcPackage = "com.amazon.mp3";
            }
            if (bcPlaying) {
                lastLocalMediaActiveMs = SystemClock.elapsedRealtime();
            }
            if (activeMediaController == null
                    || (bcPlaying && !isStatePlaying(activeMediaController.getPlaybackState()))) {
                pushCurrentMediaState();
            }
        }
    };

    // Lightweight 500ms progress ticker active ONLY while a track is playing on foreground screen
    private final Runnable mediaProgressTicker = new Runnable() {
        @Override
        public void run() {
            if (!isResumed || displayBlackout) return;
            if (pushProgressOnlyIfPlaying()) {
                mainHandler.postDelayed(this, MEDIA_TICK_INTERVAL_MS);
            }
        }
    };

    // Lightweight foreground realtime telemetry ticker (Battery % + Signal live sync; 0% CPU when paused/off)
    private static final long LIVE_TELEMETRY_TICK_STD_MS = 5_000L;
    private static final long LIVE_TELEMETRY_TICK_CAR_MS = 8_000L;
    private final Runnable liveTelemetryTicker = new Runnable() {
        @Override
        public void run() {
            if (!isResumed || displayBlackout || !isDeviceScreenInteractive()) return;
            if (!EditionConfig.IS_CAR_STEREO) {
                if (localTelemetry != null) {
                    bgExec.execute(() -> {
                        if (localTelemetry.refreshNow()) {
                            refreshBluetoothAsync();
                        }
                    });
                }
            } else {
                refreshBluetoothAsync();
            }
            mainHandler.postDelayed(this, EditionConfig.IS_CAR_STEREO
                    ? LIVE_TELEMETRY_TICK_CAR_MS : LIVE_TELEMETRY_TICK_STD_MS);
        }
    };

    // Realtime GPS & Automotive Power-Aware Weather Sync
    // Updates every 5 minutes OR whenever vehicle moves >= 2 km while screen is ON,
    // and STOPS immediately on ACC OFF / Screen OFF / Shutdown / Display Blackout.
    private static final long WEATHER_SYNC_INTERVAL_MS = 5L * 60L * 1000L;
    private static final long WEATHER_WAKE_DEBOUNCE_MS = 15L * 1000L;
    private static final long WEATHER_RETRY_COOLDOWN_MS = 15L * 1000L;
    private static final long WEATHER_DISTANCE_MIN_GAP_MS = 45L * 1000L;
    private static final float WEATHER_DISTANCE_TRIGGER_M = 2_000f;
    private static final long GPS_ZERO_WATCHDOG_MS = 3_000L;
    private LocationManager locationManager;
    private double lastLat = 13.7563; // Default Bangkok fallback if GPS + IP-Geo both unavailable
    private double lastLon = 100.5018;
    private volatile double lastWeatherLat = Double.NaN;
    private volatile double lastWeatherLon = Double.NaN;
    private final float[] weatherDistBuf = new float[1];
    private final float[] gpsMoveDistBuf = new float[1];
    private volatile boolean hasGpsCoords = false;
    private volatile boolean hasIpGeoCoords = false;
    private volatile String ipGeoCity = "";
    private volatile long lastGpsFixElapsedMs = 0L;
    private volatile double prevGpsSpeedLat = Double.NaN;
    private volatile double prevGpsSpeedLon = Double.NaN;
    private volatile long prevGpsSpeedFixMs = 0L;
    private volatile float smoothedGpsSpeedKmh = 0f;
    private volatile float lastGpsBearing = 0f;
    private volatile int gpsLowDisplacementStreak = 0;
    private volatile boolean weatherSyncedOnce = false;
    private volatile boolean weatherOfflineToastShown = false;
    private volatile boolean weatherFetchedWithRealGps = false;
    private volatile boolean weatherSyncAllowed = true;
    private volatile boolean displayBlackout = false;
    private volatile boolean powerReceiverRegistered = false;

    private final Runnable gpsSpeedZeroWatchdogRunnable = new Runnable() {
        @Override
        public void run() {
            if (smoothedGpsSpeedKmh > 0f) {
                smoothedGpsSpeedKmh = 0f;
                gpsLowDisplacementStreak = 0;
                String coords = String.format(Locale.US, "%.4f, %.4f", lastLat, lastLon);
                NativeBridge.nativeUpdateGps(0f, lastGpsBearing, hasGpsCoords, coords);
                listener.onSystemStateUpdated();
            }
        }
    };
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

            if (CarBootWakeReceiver.ACTION_JANCAR_ACC.equals(act)) {
                boolean accOn = intent.getBooleanExtra("acc", true);
                if (!accOn) {
                    wasAccOrScreenOff = true;
                    onPowerOrScreenOff();
                } else {
                    boolean fromOff = wasAccOrScreenOff || checkDeepSleepWakeDelta();
                    wasAccOrScreenOff = false;
                    onPowerOrScreenOn();
                    if (fromOff) {
                        armAccWakeHomeGuard();
                    }
                }
                return;
            }
            if (CarBootWakeReceiver.ACTION_JANCAR_WAKE.equals(act)) {
                wasAccOrScreenOff = false;
                onPowerOrScreenOn();
                armAccWakeHomeGuard();
                return;
            }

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

    /**
     * Authoritative GPS hardware speedometer listener (minDistance = 0f so stopped vehicles ALWAYS
     * receive zero-speed fixes!). Filters Doppler drift, checks speed accuracy & physical movement
     * at low speeds (< 7.5 km/h), and snaps cleanly to 0 km/h with a 3s silence watchdog.
     */
    private final LocationListener gpsLocationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            if (loc == null) return;
            long nowMono = SystemClock.elapsedRealtime();

            // Reject stale cached fixes (> 5s old) from corrupting live speed
            long fixAgeMs = 0L;
            try {
                long fixNs = loc.getElapsedRealtimeNanos();
                if (fixNs > 0L) {
                    fixAgeMs = Math.max(0L, (SystemClock.elapsedRealtimeNanos() - fixNs) / 1_000_000L);
                }
            } catch (Throwable ignored) {}

            double lat = loc.getLatitude();
            double lon = loc.getLongitude();
            lastLat = lat;
            lastLon = lon;
            hasGpsCoords = true;
            lastGpsFixElapsedMs = nowMono;

            float accuracy = loc.hasAccuracy() ? loc.getAccuracy() : 15f;
            float bearing = loc.hasBearing() ? loc.getBearing() : lastGpsBearing;
            if (loc.hasBearing()) lastGpsBearing = bearing;

            if (fixAgeMs <= 5_000L && accuracy <= 50f) {
                float rawKmh = loc.hasSpeed() ? (loc.getSpeed() * 3.6f) : -1f;

                // Measure real physical displacement speed since last fresh GPS fix
                float dispKmh = -1f;
                long dtMs = nowMono - prevGpsSpeedFixMs;
                if (!Double.isNaN(prevGpsSpeedLat) && dtMs >= 400L && dtMs <= 5_000L) {
                    Location.distanceBetween(prevGpsSpeedLat, prevGpsSpeedLon, lat, lon, gpsMoveDistBuf);
                    float distM = Math.max(0f, gpsMoveDistBuf[0]);
                    dispKmh = (distM / (dtMs / 1000f)) * 3.6f;
                    if (rawKmh < 0f) {
                        rawKmh = (distM > Math.max(accuracy * 0.75f, 3.5f)) ? dispKmh : 0f;
                    }
                } else if (rawKmh < 0f) {
                    rawKmh = 0f;
                }
                prevGpsSpeedLat = lat;
                prevGpsSpeedLon = lon;
                prevGpsSpeedFixMs = nowMono;

                // 1. Stationary Doppler jitter clamp (< 2.5 km/h always 0)
                if (rawKmh < 2.5f) {
                    rawKmh = 0f;
                }

                // 2. API 26+ speed-accuracy error-bar check: if speed < 85% of GPS speed error while < 7 km/h -> parked!
                if (rawKmh > 0f && rawKmh < 7.0f && Build.VERSION.SDK_INT >= 26) {
                    try {
                        if (loc.hasSpeedAccuracy()) {
                            float accMps = loc.getSpeedAccuracyMetersPerSecond();
                            if (accMps > 0f && loc.getSpeed() < accMps * 0.85f) {
                                rawKmh = 0f;
                            }
                        }
                    } catch (Throwable ignored) {}
                }

                // 3. Low-speed displacement cross-check: kills persistent 3-5 km/h parked multipath creep!
                if (rawKmh > 0f && rawKmh < 7.5f && dispKmh >= 0f && dispKmh < 2.0f) {
                    gpsLowDisplacementStreak++;
                    if (gpsLowDisplacementStreak >= 2 || rawKmh < 4.0f) {
                        rawKmh = 0f;
                    }
                } else if (rawKmh >= 7.5f || (dispKmh >= 3.0f)) {
                    gpsLowDisplacementStreak = 0;
                }

                // 4. Reject impossible GPS glitch spikes
                boolean impossibleSpike = (rawKmh > 260f)
                        || (accuracy > 25f && smoothedGpsSpeedKmh < 5f && rawKmh > 60f);
                if (!impossibleSpike) {
                    if (rawKmh <= 0f) {
                        // Instant drop to 0 km/h when stopped (zero EMA tail sticking at 5!)
                        smoothedGpsSpeedKmh = 0f;
                        gpsLowDisplacementStreak = 0;
                    } else if (smoothedGpsSpeedKmh <= 0.5f || Math.abs(rawKmh - smoothedGpsSpeedKmh) > 15f) {
                        smoothedGpsSpeedKmh = rawKmh;
                    } else {
                        smoothedGpsSpeedKmh = smoothedGpsSpeedKmh * 0.35f + rawKmh * 0.65f;
                        if (smoothedGpsSpeedKmh < 2.0f) smoothedGpsSpeedKmh = 0f;
                    }
                }

                mainHandler.removeCallbacks(gpsSpeedZeroWatchdogRunnable);
                if (smoothedGpsSpeedKmh > 0f) {
                    mainHandler.postDelayed(gpsSpeedZeroWatchdogRunnable, GPS_ZERO_WATCHDOG_MS);
                }
            }

            String coords = String.format(Locale.US, "%.4f, %.4f", lastLat, lastLon);
            NativeBridge.nativeUpdateGps(smoothedGpsSpeedKmh, lastGpsBearing, true, coords);
            listener.onSystemStateUpdated();
            maybeRefreshRealtimeWeatherFromLocation();
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {
            smoothedGpsSpeedKmh = 0f;
            mainHandler.removeCallbacks(gpsSpeedZeroWatchdogRunnable);
            String coords = String.format(Locale.US, "%.4f, %.4f", lastLat, lastLon);
            NativeBridge.nativeUpdateGps(0f, lastGpsBearing, false, coords);
            listener.onSystemStateUpdated();
        }
    };

    /**
     * Coarse Network/Passive location listener used ONLY for weather/city positioning when
     * hardware GPS has no recent fix — NEVER contaminates live speedometer speed!
     */
    private final LocationListener networkLocationListener = new LocationListener() {
        @Override
        public void onLocationChanged(Location loc) {
            if (loc == null) return;
            long nowMono = SystemClock.elapsedRealtime();
            if (hasGpsCoords && (nowMono - lastGpsFixElapsedMs) < 20_000L) {
                return; // Hardware GPS is live and far more accurate
            }
            lastLat = loc.getLatitude();
            lastLon = loc.getLongitude();
            hasGpsCoords = true;
            maybeRefreshRealtimeWeatherFromLocation();
        }

        @Override public void onStatusChanged(String provider, int status, Bundle extras) {}
        @Override public void onProviderEnabled(String provider) {}
        @Override public void onProviderDisabled(String provider) {}
    };

    private void maybeRefreshRealtimeWeatherFromLocation() {
        if (!weatherSyncAllowed || displayBlackout || !isDeviceScreenInteractive()) return;
        long elapsed = System.currentTimeMillis() - lastWeatherFetchMs;
        boolean movedFar = false;
        if (!Double.isNaN(lastWeatherLat) && !Double.isNaN(lastWeatherLon)) {
            Location.distanceBetween(lastWeatherLat, lastWeatherLon, lastLat, lastLon, weatherDistBuf);
            movedFar = (weatherDistBuf[0] >= WEATHER_DISTANCE_TRIGGER_M)
                    && (elapsed >= WEATHER_DISTANCE_MIN_GAP_MS);
        }
        if (!weatherFetchedWithRealGps || elapsed >= WEATHER_SYNC_INTERVAL_MS || movedFar) {
            boolean forceUpgrade = (weatherSyncedOnce && !weatherFetchedWithRealGps) || movedFar;
            refreshWeatherAsync(forceUpgrade, false);
            scheduleNextWeatherSync();
        }
    }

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
    private final ConcurrentHashMap<String, Boolean> btBatteryExactByAddr = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> btBatteryUpdatedMsByAddr = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> btHfpSignalByAddr = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Integer> btRssiSignalByAddr = new ConcurrentHashMap<>();

    private void recordBtBattery(String addr, int pct, boolean exact1Pct) {
        if (addr == null || addr.isEmpty() || pct < 0 || pct > 100) return;
        long now = SystemClock.elapsedRealtime();
        Boolean prevExact = btBatteryExactByAddr.get(addr);
        Long prevMs = btBatteryUpdatedMsByAddr.get(addr);
        // Never overwrite a fresh (< 90s) exact 1% battery reading with a coarse 20%-step HFP reading!
        if (!exact1Pct && Boolean.TRUE.equals(prevExact) && prevMs != null && (now - prevMs) < 90_000L) {
            return;
        }
        btBatteryByAddr.put(addr, pct);
        btBatteryExactByAddr.put(addr, exact1Pct);
        btBatteryUpdatedMsByAddr.put(addr, now);
    }

    private void clearBtBatteryForAddr(String addr) {
        if (addr == null || addr.isEmpty()) return;
        btBatteryByAddr.remove(addr);
        btBatteryExactByAddr.remove(addr);
        btBatteryUpdatedMsByAddr.remove(addr);
    }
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
                    if (lvl >= 0 && lvl <= 100) recordBtBattery(addr, lvl, true);
                    else clearBtBatteryForAddr(addr);
                }
                refreshBluetoothAsync();
            } else if (BluetoothHeadset.ACTION_VENDOR_SPECIFIC_HEADSET_EVENT.equals(act)) {
                boolean updated = false;
                int parsedBat = parseVendorHeadsetBattery(intent);
                if (parsedBat >= 0 && !addr.isEmpty()) {
                    String cmd = safeStr(intent.getStringExtra(BluetoothHeadset.EXTRA_VENDOR_SPECIFIC_HEADSET_EVENT_CMD));
                    boolean exact = "+BIEV".equalsIgnoreCase(cmd);
                    recordBtBattery(addr, parsedBat, exact);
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
                        recordBtBattery(addr, bLvl * 20, false);
                        updated = true;
                    } else if (bLvl > 5 && bLvl <= 100 && !addr.isEmpty()) {
                        recordBtBattery(addr, bLvl, true);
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
                    clearBtBatteryForAddr(addr);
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
                    // On Car Stereo head units, playing a local streaming app (Spotify, YT Music, JOOX)
                    // can disconnect/suspend A2DP while the phone remains connected over HFP/Phone Bridge.
                    // Never wipe phone battery/signal/name on an A2DP-only disconnect!
                    boolean isCarA2dpOnly = EditionConfig.IS_CAR_STEREO
                            && BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED.equals(act);
                    if (!isCarA2dpOnly) {
                        if (dev == null || isSameBtDevice(lastStandardBtDevice, dev)) {
                            lastStandardBtDevice = null;
                            lastStandardBtName = "";
                        }
                        if (!addr.isEmpty()) {
                            clearBtBatteryForAddr(addr);
                            btHfpSignalByAddr.remove(addr);
                            btRssiSignalByAddr.remove(addr);
                        }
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
                        scheduleOtaAutoCheck(1_500L);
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
                                if (playing) {
                                    lastBtAudioActiveMs = SystemClock.elapsedRealtime();
                                }
                                if (durationMs > 0L && durationMs <= MAX_VALID_MEDIA_DURATION_MS) bcDurationMs = durationMs;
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
            mainHandler.removeCallbacks(mediaRefreshDebouncedRunnable);
            mainHandler.postDelayed(mediaRefreshDebouncedRunnable, 120L);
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

        this.callAudioRecovery = new CallAudioRecoveryManager(
                this.appCtx,
                this.audioManager,
                this.bgExec,
                this.mainHandler,
                new CallAudioRecoveryManager.Callback() {
                    @Override
                    public boolean isLocalMediaPlaying() {
                        if (activeMediaController != null && isStatePlaying(activeMediaController.getPlaybackState())) {
                            return true;
                        }
                        return displayedMediaPlaying
                                && (displayedMediaSource == MEDIA_SRC_NOTIFICATION
                                        || displayedMediaSource == MEDIA_SRC_BROADCAST
                                        || displayedMediaSource == MEDIA_SRC_RAW_AUDIO);
                    }

                    @Override
                    public boolean isCarBtMusicPlaying() {
                        return carStereoBridge.isCarBtMusicCurrentlyPlaying();
                    }

                    @Override
                    public boolean isPhoneLinkForeground() {
                        return phoneLinkFgFlag;
                    }

                    @Override
                    public boolean isNwdCarStereo() {
                        return EditionConfig.IS_CAR_STEREO && carStereoBridge.isNwdPlatform();
                    }

                    @Override
                    public boolean isCarHardwareCallActive() {
                        return EditionConfig.IS_CAR_STEREO && carStereoBridge.isCarHardwareCallActive();
                    }

                    @Override
                    public boolean isCarHardwareAudioStuck(boolean expectBtMusic) {
                        return EditionConfig.IS_CAR_STEREO && carStereoBridge.isCarHardwareAudioStuck(expectBtMusic);
                    }

                    @Override
                    public void onCallStartedSuspendAudioEffects() {
                        if (EditionConfig.IS_CAR_STEREO) {
                            carStereoBridge.snapshotPreCallHardwareState();
                        }
                        // Release session-0 DynamicsProcessing / Equalizer / BassBoost / Virtualizer cleanly
                        // before AudioFlinger routes into HFP/VOICE_CALL so they NEVER lock attenuated/silent!
                        if (eqEnabled) {
                            eqSuspendedForCall = true;
                            releaseAudioEffects();
                        }
                        if (overVolume != null) {
                            overVolume.resetBoostForSafety(eq13Engine);
                        }
                    }

                    @Override
                    public void onCallEndedRestoreAudioEffects() {
                        eqSuspendedForCall = false;
                        // Always tear down any potentially stale session-0 effect handle before rebuilding fresh
                        releaseAudioEffects();
                        if (eqEnabled && !lastAppliedEqCsv.isEmpty()) {
                            applyEqParams(lastAppliedEqCsv);
                        }
                    }

                    @Override
                    public void onCallEndedRecoverCarHardware(
                            boolean preCallLocalMediaPlaying,
                            boolean preCallBtMusicPlaying,
                            boolean phoneLinkFg,
                            int passIndex) {
                        carStereoBridge.recoverAudioAfterCall(
                                preCallLocalMediaPlaying, preCallBtMusicPlaying, phoneLinkFg, passIndex);
                    }

                    @Override
                    public void onCallEndedResumePlaybackIfStillPaused(
                            boolean preCallLocalMediaPlaying,
                            boolean preCallBtMusicPlaying) {
                        refreshMediaController();
                        if (preCallLocalMediaPlaying) {
                            if (activeMediaController != null) {
                                try {
                                    if (!isStatePlaying(activeMediaController.getPlaybackState())) {
                                        activeMediaController.getTransportControls().play();
                                        return;
                                    }
                                } catch (Throwable ignored) {}
                            } else if (displayedMediaSource == MEDIA_SRC_NOTIFICATION
                                    && activeMediaNotification != null && !displayedMediaPlaying) {
                                PendingIntent pi = activeMediaNotification.playIntent != null
                                        ? activeMediaNotification.playIntent
                                        : activeMediaNotification.playPauseIntent;
                                if (sendPendingIntentSafe(pi, false)) return;
                            }
                        }
                        if (preCallBtMusicPlaying && !phoneLinkFgFlag) {
                            carStereoBridge.resumeBtAudioAfterCall();
                        }
                    }

                    @Override
                    public void onPostCallSyncVolume() {
                        syncVolumeToRust(true);
                    }
                });

        loadRecentAppsMru();
        CarAccessibilityService.setConnectionListener(() -> {
            nativeRecentsConfirmedUnavailable = false;
        });
    }

    public void setKnownBtPackages(String btPhonePkg, String btMusicPkg, String dockBtAudioPkg) {
        String effectiveMusic = (btMusicPkg != null && !btMusicPkg.isEmpty()) ? btMusicPkg : dockBtAudioPkg;
        carStereoBridge.setKnownBtPackages(btPhonePkg, effectiveMusic);
        if (EditionConfig.IS_CAR_STEREO) {
            BtAudioKeepAliveService.saveDiscoveredBtPackages(appCtx, btPhonePkg, btMusicPkg, dockBtAudioPkg);
        }
    }

    public void setKeepBtAudioBgEnabled(boolean enabled) {
        if (EditionConfig.IS_CAR_STEREO) {
            BtAudioKeepAliveService.setKeepBtAudioBgEnabled(appCtx, enabled);
        }
    }

    private void bindBtKeepAliveService() {
        if (!EditionConfig.IS_CAR_STEREO || btKeepAliveServiceBound) return;
        try {
            Intent svc = new Intent(appCtx, BtAudioKeepAliveService.class);
            try { appCtx.startService(svc); } catch (Throwable ignored) {}
            btKeepAliveServiceBound = appCtx.bindService(svc, btKeepAliveServiceConn, Context.BIND_AUTO_CREATE);
        } catch (Throwable ignored) {
            btKeepAliveServiceBound = false;
        }
    }

    private void unbindBtKeepAliveService() {
        if (!btKeepAliveServiceBound) return;
        try {
            appCtx.unbindService(btKeepAliveServiceConn);
        } catch (Throwable ignored) {}
        btKeepAliveServiceBound = false;
    }

    private static boolean isPhoneLinkBridgePackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        return low.contains("zlink") || low.contains("tlink") || low.contains("carlink")
                || low.contains("phonelink") || low.contains("phoneconnect") || low.contains("carbit") || low.contains("autokit")
                || low.contains("speedplay") || low.contains("carletter") || low.contains("headunit")
                || low.contains("easyconn") || low.contains("projection.gearhead");
    }

    public String[] getCarBtDiagLines() {
        return carStereoBridge.getBtDiagLines();
    }

    public void refreshCarBtDiagAsync() {
        if (EditionConfig.IS_CAR_STEREO) {
            carStereoBridge.refreshBtDiagnosticsAsync();
        }
    }

    public List<AppEntry> getInstalledApps() {
        return installedApps;
    }

    public void start() {
        isResumed = true;
        displayBlackout = false;
        registerLauncherAppsCallback();
        loadInstalledAppsAsync();
        // NEVER attach session-0 AudioEffects at startup! Built-in EQ stays 100% bypassed until
        // explicitly enabled so native hardware/system DSPs are never dropped or over-driven.
        if (overVolume != null) {
            overVolume.start(null);
            NativeBridge.nativeSetDetectedOverVolumeMax(overVolume.getDetectedMaxPct());
        }
        refreshDetectedDspAsync();
        registerPowerAndAccReceiver();
        registerMediaBroadcastReceiver();
        registerApi26MediaPlaybackWatcher();
        registerBluetoothTelemetryReceiver();
        registerWifiTrackers();
        initBluetoothProfiles();
        callAudioRecovery.start();
        CarNotificationListener.setCallCallback(callAudioRecovery::onCallNotifStateChanged);
        if (EditionConfig.IS_CAR_STEREO) {
            carStereoBridge.start();
            BtAudioKeepAliveService.updateLauncherState(true, localNonBtPlayingFlag, false);
            bindBtKeepAliveService();
            mainHandler.removeCallbacks(carBtKeepaliveRunnable);
            mainHandler.postDelayed(carBtKeepaliveRunnable, CAR_BT_KEEPALIVE_MS);
        } else {
            if (localTelemetry != null) {
                localTelemetry.start(bgExec);
            }
            if (carStereoBridge.isJancarPlatform()) {
                carStereoBridge.startJancarVolumeOnly();
            }
        }
        ensureSessionsListenerRegistered();
        refreshMediaController();
        refreshBluetoothAsync();
        refreshWifiAsync();
        refreshLastCallAsync();
        callAudioRecovery.onLauncherResumed(phoneLinkFgFlag);
        startLocationUpdates();
        startWeatherSync(true);
        scheduleLiveTelemetryTicker();
        syncVolumeToRust(false);
        otaUpdater.pushCurrentState();
        scheduleOtaAutoCheck(1_500L);
    }

    private void scheduleLiveTelemetryTicker() {
        mainHandler.removeCallbacks(liveTelemetryTicker);
        if (isResumed && !displayBlackout && isDeviceScreenInteractive()) {
            mainHandler.postDelayed(liveTelemetryTicker, EditionConfig.IS_CAR_STEREO
                    ? LIVE_TELEMETRY_TICK_CAR_MS : LIVE_TELEMETRY_TICK_STD_MS);
        }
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
            phoneLinkFgFlag = false;
            BtAudioKeepAliveService.updateLauncherState(true, localNonBtPlayingFlag, false);
            bindBtKeepAliveService();
            carStereoBridge.onLauncherResume();
            carStereoBridge.initCarSinkProfiles();
            carStereoBridge.refreshNwdStateAsync();
            mainHandler.removeCallbacks(carBtKeepaliveRunnable);
            mainHandler.postDelayed(carBtKeepaliveRunnable, CAR_BT_KEEPALIVE_MS);
        } else {
            if (localTelemetry != null) {
                bgExec.execute(localTelemetry::refreshNow);
            }
            if (carStereoBridge.isJancarPlatform()) {
                carStereoBridge.onLauncherResume();
            }
        }
        ensureSessionsListenerRegistered();
        refreshMediaController();
        refreshBluetoothAsync();
        refreshWifiAsync();
        refreshLastCallAsync();
        callAudioRecovery.onLauncherResumed(phoneLinkFgFlag);
        if (isDeviceScreenInteractive()) {
            weatherSyncAllowed = true;
            startLocationUpdates();
            scheduleNextWeatherSync();
            scheduleLiveTelemetryTicker();
            if (!weatherSyncedOnce
                    || lastWeatherFetchMs == 0L
                    || (System.currentTimeMillis() - lastWeatherFetchMs) >= WEATHER_SYNC_INTERVAL_MS) {
                refreshWeatherAsync(false);
            }
            scheduleOtaAutoCheck(1_500L);
        }
    }

    public void setAutoCheckOtaEnabled(boolean enabled) {
        boolean turnedOn = (!autoCheckOtaEnabled && enabled);
        autoCheckOtaEnabled = enabled;
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        if (enabled && isResumed && !displayBlackout && isDeviceScreenInteractive()
                && !otaUpdater.isUpdateAlreadyDetected()) {
            if (turnedOn) {
                otaUpdater.checkQuietlyIfDue(true);
                mainHandler.postDelayed(otaAutoCheckRunnable, OTA_POLL_INTERVAL_MS);
            } else {
                mainHandler.postDelayed(otaAutoCheckRunnable, 1_500L);
            }
        }
    }

    private void scheduleOtaAutoCheck(long delayMs) {
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        if (autoCheckOtaEnabled && isResumed && !displayBlackout && isDeviceScreenInteractive()
                && !otaUpdater.isUpdateAlreadyDetected()) {
            mainHandler.postDelayed(otaAutoCheckRunnable, delayMs);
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
        mainHandler.removeCallbacks(artRetryRunnable);
        mainHandler.removeCallbacks(liveTelemetryTicker);
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        mainHandler.removeCallbacks(carBtKeepaliveRunnable);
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
        BtAudioKeepAliveService.updateLauncherState(false, localNonBtPlayingFlag, phoneLinkFgFlag);
        // Never fight BtAudioKeepAliveService's own 700ms headless BT Audio warm-up pulse!
        if (BtAudioKeepAliveService.isWarmupPulseInProgress()) {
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
            mainHandler.removeCallbacks(artRetryRunnable);
            mainHandler.removeCallbacks(liveTelemetryTicker);
            mainHandler.removeCallbacks(gpsSpeedZeroWatchdogRunnable);
            mainHandler.removeCallbacks(otaAutoCheckRunnable);
            mainHandler.removeCallbacks(carBtKeepaliveRunnable);
            closeActiveBtGatt();
            if (EditionConfig.IS_CAR_STEREO) {
                carStereoBridge.onLauncherPause();
            }
            stopWeatherSync();
            pauseLocationUpdates();
        } else if (isDeviceScreenInteractive()) {
            if (EditionConfig.IS_CAR_STEREO) {
                carStereoBridge.onLauncherResume();
                mainHandler.removeCallbacks(carBtKeepaliveRunnable);
                mainHandler.postDelayed(carBtKeepaliveRunnable, CAR_BT_KEEPALIVE_MS);
            }
            weatherSyncAllowed = true;
            startLocationUpdates();
            scheduleNextWeatherSync();
            scheduleLiveTelemetryTicker();
            if (!weatherSyncedOnce
                    || lastWeatherFetchMs == 0L
                    || (System.currentTimeMillis() - lastWeatherFetchMs) >= WEATHER_SYNC_INTERVAL_MS) {
                refreshWeatherAsync(false);
            }
            pushCurrentMediaState();
            refreshBluetoothAsync();
            refreshWifiAsync();
            scheduleOtaAutoCheck(1_500L);
        }
    }

    public void destroy() {
        isResumed = false;
        accWakeGuardUntilMs = 0L;
        mainHandler.removeCallbacks(mediaProgressTicker);
        mainHandler.removeCallbacks(artRetryRunnable);
        mainHandler.removeCallbacks(liveTelemetryTicker);
        mainHandler.removeCallbacks(gpsSpeedZeroWatchdogRunnable);
        mainHandler.removeCallbacks(mediaRefreshDebouncedRunnable);
        mainHandler.removeCallbacks(delayedAppsRefreshRunnable);
        mainHandler.removeCallbacks(returnToHomeIfGuardedRunnable);
        mainHandler.removeCallbacks(btBannerEndRunnable);
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        mainHandler.removeCallbacks(carBtKeepaliveRunnable);
        otaUpdater.destroy();
        CarNotificationListener.setCallCallback(null);
        callAudioRecovery.destroy();
        if (localTelemetry != null) {
            localTelemetry.stop();
        }
        if (overVolume != null) {
            overVolume.release();
        }
        closeActiveBtGatt();
        stopWeatherSync();
        pauseLocationUpdates();
        unbindBtKeepAliveService();
        carStereoBridge.destroy();
        unregisterLauncherAppsCallback();
        unregisterPowerAndAccReceiver();
        unregisterMediaBroadcastReceiver();
        unregisterApi26MediaPlaybackWatcher();
        unregisterBluetoothTelemetryReceiver();
        unregisterWifiTrackers();
        closeBluetoothProfiles();
        unregisterSessionsListener();
        detachAllMediaControllers();
        sessionLastActiveMs.clear();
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
        found.put(pkg, new AppEntry(pkg, lbl, isSys, first.getComponentName()));
        for (LauncherActivityInfo info : infos) {
            if (info == first) continue;
            String extraLbl = launcherLabel(info.getLabel(), pkg);
            if (!labels.add(extraLbl)) continue; // alias of an icon already listed
            String id = pkg + "/" + info.getComponentName().getClassName();
            found.put(id, new AppEntry(id, extraLbl, isSys, info.getComponentName()));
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
                        ComponentName cn = (ri.activityInfo.name != null)
                                ? new ComponentName(pkg, ri.activityInfo.name)
                                : null;
                        found.put(pkg, new AppEntry(pkg, lbl, isSys, cn));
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
                        ComponentName cn = (ri.activityInfo.name != null)
                                ? new ComponentName(pkg, ri.activityInfo.name)
                                : null;
                        found.put(pkg, new AppEntry(pkg, lbl, isSys, cn));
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
                        found.put(pkg, new AppEntry(pkg, lbl, true, null));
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
            refreshDetectedDspAsync();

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
        ComponentName cachedCn = null;
        synchronized (appMap) {
            AppEntry e = appMap.get(pkg);
            if (e != null) cachedCn = e.launchComponent;
        }
        if (cachedCn != null && launchComponent(cachedCn)) {
            return true;
        }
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
                if (EditionConfig.IS_CAR_STEREO && isPhoneLinkBridgePackage(pkg)) {
                    phoneLinkFgFlag = true;
                    BtAudioKeepAliveService.updateLauncherState(false, localNonBtPlayingFlag, true);
                }
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(i);
                recordRecentApp(pkg);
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
                    recordRecentApp(pkg);
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    private boolean launchComponent(ComponentName cn) {
        if (cn == null) return false;
        String pkg = cn.getPackageName();
        try {
            if (EditionConfig.IS_CAR_STEREO && isPhoneLinkBridgePackage(pkg)) {
                phoneLinkFgFlag = true;
                BtAudioKeepAliveService.updateLauncherState(false, localNonBtPlayingFlag, true);
            }
            Intent i = new Intent(Intent.ACTION_MAIN);
            i.addCategory(Intent.CATEGORY_LAUNCHER);
            i.setComponent(cn);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            appCtx.startActivity(i);
            recordRecentApp(pkg);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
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

    /**
     * Whether Android can show another app in a window over the launcher. Off by default on most units: it needs
     * "Enable freeform windows" in Developer options, then a restart.
     */
    public boolean canOpenAppWindow() {
        try {
            if (appCtx.getPackageManager().hasSystemFeature("android.software.freeform_window_management")
                    || android.provider.Settings.Global.getInt(
                            appCtx.getContentResolver(), "enable_freeform_support", 0) != 0) {
                return true;
            }
            android.content.res.Resources sys = android.content.res.Resources.getSystem();
            int id = sys.getIdentifier("config_freeformWindowManagement", "bool", "android");
            return id != 0 && sys.getBoolean(id);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Opens the real map app in a window at the given screen bounds. Returns false if this unit can't. */
    public boolean openMapWindow(String mapPkg, android.graphics.Rect bounds) {
        if (bounds == null || bounds.isEmpty() || !canOpenAppWindow()) return false;
        clearAccWakeGuard();
        String pkg = mapPkg == null || mapPkg.isEmpty() ? InlineMapPanel.GOOGLE_MAPS_PKG : mapPkg;
        try {
            Intent i = null;
            ComponentName comp = componentOf(pkg);
            if (comp != null) {
                i = Intent.makeMainActivity(comp);
            } else {
                i = appCtx.getPackageManager().getLaunchIntentForPackage(pkg);
            }
            if (i == null) return false;
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            Bundle opts = android.app.ActivityOptions.makeBasic().setLaunchBounds(bounds).toBundle();
            // Bounds alone are ignored on some versions; these are the keys ActivityOptions itself uses for freeform
            if (Build.VERSION.SDK_INT >= 28) {
                opts.putInt("android.activity.windowingMode", 5);
            } else {
                opts.putInt("android.activity.launchStackId", 2);
            }
            appCtx.startActivity(i, opts);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Shows the map inside the launcher, centred on the last known position. */
    public boolean openInlineMap(InlineMapPanel panel) {
        clearAccWakeGuard();
        return panel.open(lastLat, lastLon, hasGpsCoords);
    }

    /** Opens the Google Maps app, at the given link if there is one. */
    public void openGoogleMaps(Uri uri) {
        clearAccWakeGuard();
        if (uri != null) {
            try {
                Intent i = new Intent(Intent.ACTION_VIEW, uri);
                i.setPackage(InlineMapPanel.GOOGLE_MAPS_PKG);
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                appCtx.startActivity(i);
                return;
            } catch (Throwable ignored) {}
        }
        launchMapApp(InlineMapPanel.GOOGLE_MAPS_PKG);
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

    private boolean isBlacklistedNonBtApp(String pkg, String label) {
        if (pkg == null || pkg.isEmpty()) return true;
        String p = pkg.toLowerCase(Locale.US);
        String l = (label != null ? label.trim() : "").toLowerCase(Locale.US);
        if (p.equals(appCtx.getPackageName().toLowerCase(Locale.US))
                || p.contains("rustcar.launcher")
                || "com.android.settings".equals(p)) {
            return true;
        }
        if ("bluetooth".equals(l) || "bt phone".equals(l) || "car bluetooth".equals(l)
                || "บลูทูธ".equals(l) || "โทรศัพท์บลูทูธ".equals(l)) {
            return false;
        }
        if (p.contains("carassistant") || p.contains("assistant") || p.contains("cardriving")
                || p.contains("driving") || p.contains("carmodel") || p.contains("screensaver")
                || p.contains("dream") || p.contains("theme") || p.contains("launcher")
                || p.contains("carinfo") || p.contains("carset") || p.contains("carsetting")
                || p.contains("dashboard") || p.contains("speedo") || p.contains("monitor")
                || p.contains("floatball") || p.contains("assistivetouch") || p.contains("zlink")
                || p.contains("tlink") || p.contains("carlink") || p.contains("carbit")
                || p.contains("easyconn") || p.contains("mirror") || p.contains("dvr")
                || p.contains("camera") || p.contains("avin") || p.contains(".radio")
                || p.contains("fmradio") || p.contains(".dsp") || p.contains("equalizer")
                || p.contains("musicfx") || p.contains("video") || p.contains("gallery")
                || p.contains("weather") || p.contains("navi") || p.contains(".maps")
                || p.contains("mainui") || p.contains("3dcar") || p.contains(".3d.")) {
            return true;
        }
        return l.contains("ผู้ช่วยรถ") || l.contains("ปุ่มผู้ช่วย")
                || l.contains("การตั้งค่ารถ") || l.contains("ตั้งค่ารถ")
                || l.contains("ติดตามระบบ") || l.contains("ธีม")
                || l.contains("car assistant") || l.contains("3d car")
                || l.contains("cardriving") || l.contains("screensaver")
                || l.contains("theme") || l.contains("launcher");
    }

    private ComponentName findBestRealBluetoothComponent() {
        PackageManager pm = appCtx.getPackageManager();
        if (pm == null) return null;
        String selfPkg = appCtx.getPackageName();

        // 1. Scan all CATEGORY_LAUNCHER activities (handles both standalone & multi-activity OEM BT APKs!)
        ComponentName best = null;
        int bestScore = 0;
        try {
            Intent q = new Intent(Intent.ACTION_MAIN, null);
            q.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> list = pm.queryIntentActivities(q, PackageManager.MATCH_ALL);
            if (list != null) {
                for (ResolveInfo ri : list) {
                    if (ri == null || ri.activityInfo == null || ri.activityInfo.packageName == null
                            || ri.activityInfo.name == null) continue;
                    String pkg = ri.activityInfo.packageName;
                    if (pkg.equals(selfPkg)) continue;
                    String lbl = "";
                    try {
                        CharSequence cs = ri.loadLabel(pm);
                        if (cs != null) lbl = cs.toString().trim();
                    } catch (Throwable ignored) {}
                    if (isBlacklistedNonBtApp(pkg, lbl)) continue;
                    String lp = pkg.toLowerCase(Locale.US);
                    String ll = lbl.toLowerCase(Locale.US);
                    if (lp.contains("btmusic") || lp.contains("bt.music") || lp.contains("bt_music")
                            || ll.contains("bt music") || ll.contains("bluetooth audio")
                            || ll.contains("เพลงบลูทูธ")) {
                        continue;
                    }
                    int sc = 0;
                    if ("บลูทูธ".equals(ll) || "โทรศัพท์บลูทูธ".equals(ll)
                            || "bluetooth".equals(ll) || "bt phone".equals(ll) || "car bluetooth".equals(ll)) {
                        sc += 240;
                    } else if (ll.contains("บลูทูธ") || ll.contains("bluetooth") || ll.contains("bt phone")) {
                        sc += 150;
                    }
                    if (lp.endsWith(".bt") || lp.contains(".bt.") || lp.contains("btphone")
                            || lp.contains("bthf") || lp.contains("bluetooth") || lp.contains("gocsdk")) {
                        sc += 120;
                    }
                    if (sc > bestScore) {
                        bestScore = sc;
                        best = new ComponentName(pkg, ri.activityInfo.name);
                    }
                }
            }
        } catch (Throwable ignored) {}
        if (best != null && bestScore >= 120) {
            return best;
        }
        return null;
    }

    public void launchPhone(String phonePkg) {
        clearAccWakeGuard();
        if (phonePkg != null && !phonePkg.isEmpty()
                && !isBlacklistedNonBtApp(phonePkg, getAppLabel(phonePkg))
                && launchPackage(phonePkg)) {
            return;
        }
        if (EditionConfig.IS_CAR_STEREO) {
            ComponentName realBt = findBestRealBluetoothComponent();
            if (realBt != null && launchComponent(realBt)) {
                return;
            }
        }
        String carBtPkg = carStereoBridge.getActiveBtPhonePackage();
        if (carBtPkg != null && !carBtPkg.isEmpty()
                && !isBlacklistedNonBtApp(carBtPkg, getAppLabel(carBtPkg))
                && launchPackage(carBtPkg)) {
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
        if (btPhonePkg != null && !btPhonePkg.isEmpty()
                && !isBlacklistedNonBtApp(btPhonePkg, getAppLabel(btPhonePkg))
                && launchPackage(btPhonePkg)) {
            return;
        }
        ComponentName realBt = findBestRealBluetoothComponent();
        if (realBt != null && launchComponent(realBt)) {
            return;
        }
        String carBtPkg = carStereoBridge.getActiveBtPhonePackage();
        if (carBtPkg != null && !carBtPkg.isEmpty()
                && !isBlacklistedNonBtApp(carBtPkg, getAppLabel(carBtPkg))
                && launchPackage(carBtPkg)) {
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

    public void onActivityWindowFocusChanged(boolean hasFocus) {
        activityWindowFocused = hasFocus;
    }

    public boolean isJancarHardwareVolumeActive() {
        return carStereoBridge.isJancarPlatform();
    }

    public void openRecentApps() {
        clearAccWakeGuard();
        // If native Recents was already verified broken/stripped on this ROM (e.g. Jancar JCRK01 Android 11)
        // and Accessibility hasn't newly connected, open DriveOS Recent Apps Switcher instantly in 0ms!
        if (nativeRecentsConfirmedUnavailable) {
            mainHandler.post(listener::onOpenBuiltInRecentsRequested);
            return;
        }

        final int seq = ++recentsAttemptSeq;

        // Layer 1: Android Accessibility GLOBAL_ACTION_RECENTS (verified via actual window focus loss!)
        if (CarAccessibilityService.isConnected() && CarAccessibilityService.openRecents()) {
            mainHandler.postDelayed(() -> {
                if (seq != recentsAttemptSeq) return;
                if (!activityWindowFocused || !isResumed) {
                    // Native Android Overview genuinely took foreground focus!
                    nativeRecentsConfirmedUnavailable = false;
                    return;
                }
                // SystemUI / Quickstep silently swallowed GLOBAL_ACTION_RECENTS (Jancar Android 11 bug!)
                tryDirectSystemRecentsOrBuiltInOverlay(seq);
            }, 260L);
            return;
        }

        // Layer 2: Direct StatusBar / SystemUI / Quickstep / OEM Recents without Accessibility
        tryDirectSystemRecentsOrBuiltInOverlay(seq);
    }

    private void tryDirectSystemRecentsOrBuiltInOverlay(final int seq) {
        boolean dispatchedAny = false;
        // 2A. Hidden IStatusBarService.toggleRecentApps() (works on permissive OEM head units without Accessibility)
        dispatchedAny |= tryStatusBarServiceRecents();
        // 2B. Explicit resolved SystemUI / Quickstep / Jancar Recents Activity
        if (!dispatchedAny) {
            dispatchedAny |= tryExplicitRecentsActivity();
        }
        // 2C. Standard SystemUI & Jancar Recents broadcasts
        if (!dispatchedAny) {
            try {
                Intent toggle = new Intent("com.android.systemui.recents.TOGGLE_RECENTS");
                appCtx.sendBroadcast(toggle);
                Intent scoped = new Intent("com.android.systemui.recents.TOGGLE_RECENTS");
                scoped.setPackage("com.android.systemui");
                appCtx.sendBroadcast(scoped);
                if (carStereoBridge.isJancarPlatform()) {
                    appCtx.sendBroadcast(new Intent("com.jancar.action.RECENTS"));
                    appCtx.sendBroadcast(new Intent("com.jancar.systemui.TOGGLE_RECENTS"));
                }
                dispatchedAny = true;
            } catch (Throwable ignored) {}
        }

        // Layer 3 -> Layer 4: Verify focus actually moved within 280ms; if not, pop DriveOS Recent Apps Switcher!
        long verifyDelayMs = dispatchedAny ? 280L : 20L;
        mainHandler.postDelayed(() -> {
            if (seq != recentsAttemptSeq) return;
            if (!activityWindowFocused || !isResumed) {
                nativeRecentsConfirmedUnavailable = false;
                return;
            }
            nativeRecentsConfirmedUnavailable = true;
            listener.onOpenBuiltInRecentsRequested();
        }, verifyDelayMs);
    }

    private boolean tryStatusBarServiceRecents() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);
            Object binderObj = getService.invoke(null, "statusbar");
            if (!(binderObj instanceof android.os.IBinder)) return false;
            Class<?> stub = Class.forName("com.android.internal.statusbar.IStatusBarService$Stub");
            Method asInterface = stub.getMethod("asInterface", android.os.IBinder.class);
            Object svc = asInterface.invoke(null, binderObj);
            if (svc == null) return false;
            Method toggle = svc.getClass().getMethod("toggleRecentApps");
            toggle.invoke(svc);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean tryExplicitRecentsActivity() {
        PackageManager pm = appCtx.getPackageManager();
        if (pm == null) return false;
        String[][] candidates = {
                {"com.android.systemui", "com.android.systemui.recents.RecentsActivity"},
                {"com.android.systemui", "com.android.systemui.recent.RecentsActivity"},
                {"com.android.systemui", "com.android.systemui.recents.RecentsTvActivity"},
                {"com.android.launcher3", "com.android.quickstep.RecentsActivity"}
        };
        for (String[] c : candidates) {
            try {
                Intent i = new Intent();
                i.setComponent(new ComponentName(c[0], c[1]));
                ResolveInfo ri = pm.resolveActivity(i, 0);
                if (ri != null && ri.activityInfo != null && ri.activityInfo.exported) {
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                    appCtx.startActivity(i);
                    return true;
                }
            } catch (Throwable ignored) {}
        }
        return false;
    }

    // -------------------------------------------------------------------------
    // Built-in DriveOS Recent Apps MRU Tracker & Task Manager
    // -------------------------------------------------------------------------

    private void loadRecentAppsMru() {
        try {
            SharedPreferences prefs = appCtx.getSharedPreferences(PREFS_RECENT_APPS, Context.MODE_PRIVATE);
            String raw = prefs.getString(KEY_RECENT_APPS_LIST, "");
            if (raw == null || raw.isEmpty()) return;
            synchronized (recentAppsMru) {
                recentAppsMru.clear();
                for (String line : raw.split("\n")) {
                    int tab = line.indexOf('\t');
                    if (tab <= 0) continue;
                    String pkg = line.substring(0, tab).trim();
                    if (pkg.isEmpty() || pkg.equals(appCtx.getPackageName()) || pkg.startsWith("internal://")) {
                        continue;
                    }
                    long ts = 0L;
                    try { ts = Long.parseLong(line.substring(tab + 1).trim()); } catch (Throwable ignored) {}
                    recentAppsMru.put(pkg, ts);
                    if (recentAppsMru.size() >= MAX_RECENT_APPS) break;
                }
            }
        } catch (Throwable ignored) {}
    }

    private void saveRecentAppsMru() {
        try {
            StringBuilder sb = new StringBuilder();
            synchronized (recentAppsMru) {
                for (Map.Entry<String, Long> e : recentAppsMru.entrySet()) {
                    sb.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
                }
            }
            appCtx.getSharedPreferences(PREFS_RECENT_APPS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(KEY_RECENT_APPS_LIST, sb.toString())
                    .apply();
        } catch (Throwable ignored) {}
    }

    public void recordRecentApp(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.startsWith("internal://") || pkg.equals(appCtx.getPackageName())) {
            return;
        }
        long now = System.currentTimeMillis();
        synchronized (recentAppsMru) {
            LinkedHashMap<String, Long> updated = new LinkedHashMap<>();
            updated.put(pkg, now);
            for (Map.Entry<String, Long> e : recentAppsMru.entrySet()) {
                if (!pkg.equals(e.getKey())) {
                    updated.put(e.getKey(), e.getValue());
                    if (updated.size() >= MAX_RECENT_APPS) break;
                }
            }
            recentAppsMru.clear();
            recentAppsMru.putAll(updated);
        }
        saveRecentAppsMru();
    }

    @SuppressWarnings("deprecation")
    public List<RecentAppItem> queryRecentApps() {
        String selfPkg = appCtx.getPackageName();
        PackageManager pm = appCtx.getPackageManager();

        String playingPkg = "";
        if (activeMediaController != null) {
            String p = safeStr(activeMediaController.getPackageName());
            if (!p.isEmpty() && isStatePlaying(activeMediaController.getPlaybackState())) {
                playingPkg = p;
            }
        }
        if (playingPkg.isEmpty() && displayedMediaPlaying && !displayedMediaPackage.isEmpty()) {
            playingPkg = displayedMediaPackage;
        }

        // Collect currently running / active notification packages for subtle "Active" indicator
        HashSet<String> runningPkgs = new HashSet<>();
        List<String> notifPkgs = CarNotificationListener.getActiveNotificationPackages();
        runningPkgs.addAll(notifPkgs);

        LinkedHashMap<String, Long> merged = new LinkedHashMap<>();

        // 1. Active media / background video package first
        if (!playingPkg.isEmpty() && !selfPkg.equals(playingPkg)) {
            merged.put(playingPkg, System.currentTimeMillis());
        } else if (!displayedMediaPackage.isEmpty() && !selfPkg.equals(displayedMediaPackage)) {
            merged.put(displayedMediaPackage, System.currentTimeMillis() - 1000L);
        } else if (activeMediaController != null) {
            String p = safeStr(activeMediaController.getPackageName());
            if (!p.isEmpty() && !selfPkg.equals(p)) {
                merged.put(p, System.currentTimeMillis() - 1000L);
            }
        }

        // 2. Live UsageStats foreground history (if PACKAGE_USAGE_STATS granted by ROM)
        try {
            UsageStatsManager usm = (UsageStatsManager) appCtx.getSystemService(Context.USAGE_STATS_SERVICE);
            if (usm != null) {
                long now = System.currentTimeMillis();
                List<UsageStats> stats = usm.queryUsageStats(
                        UsageStatsManager.INTERVAL_DAILY, now - 24L * 3600_000L, now);
                if (stats != null && !stats.isEmpty()) {
                    Collections.sort(stats, (a, b) -> Long.compare(b.getLastTimeUsed(), a.getLastTimeUsed()));
                    for (UsageStats u : stats) {
                        if (u == null || u.getLastTimeUsed() <= 0L) continue;
                        String pkg = u.getPackageName();
                        if (pkg == null || pkg.isEmpty() || selfPkg.equals(pkg)) continue;
                        if (!merged.containsKey(pkg) && isLaunchableExternalPackage(pm, pkg)) {
                            merged.put(pkg, u.getLastTimeUsed());
                            if (merged.size() >= MAX_RECENT_APPS) break;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 3. DriveOS persisted MRU launch history (100% zero-permission, always populated!)
        synchronized (recentAppsMru) {
            for (Map.Entry<String, Long> e : recentAppsMru.entrySet()) {
                String pkg = e.getKey();
                if (pkg == null || pkg.isEmpty() || selfPkg.equals(pkg)) continue;
                Long existing = merged.get(pkg);
                if (existing == null || e.getValue() > existing) {
                    if (isLaunchableExternalPackage(pm, pkg)) {
                        merged.put(pkg, e.getValue());
                    }
                }
            }
        }

        // 4. ActivityManager running tasks / processes (catches apps opened via SWC or OEM bar on Android 7.1-11!)
        try {
            ActivityManager am = (ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                try {
                    List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(16);
                    if (tasks != null) {
                        for (ActivityManager.RunningTaskInfo t : tasks) {
                            if (t == null || t.baseActivity == null) continue;
                            String pkg = t.baseActivity.getPackageName();
                            if (pkg == null || pkg.isEmpty() || selfPkg.equals(pkg)) continue;
                            runningPkgs.add(pkg);
                            if (!merged.containsKey(pkg) && isLaunchableExternalPackage(pm, pkg)) {
                                merged.put(pkg, System.currentTimeMillis() - 5_000L);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                try {
                    List<ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
                    if (procs != null) {
                        for (ActivityManager.RunningAppProcessInfo p : procs) {
                            if (p == null || p.pkgList == null) continue;
                            for (String pkg : p.pkgList) {
                                if (pkg == null || pkg.isEmpty() || selfPkg.equals(pkg)) continue;
                                runningPkgs.add(pkg);
                                if (p.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
                                        && !merged.containsKey(pkg)
                                        && isLaunchableExternalPackage(pm, pkg)) {
                                    merged.put(pkg, System.currentTimeMillis() - 10_000L);
                                }
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}

        // 5. Active notification packages (e.g. Maps turn-by-turn / Phone / Spotify)
        for (String pkg : notifPkgs) {
            if (pkg == null || pkg.isEmpty() || selfPkg.equals(pkg)) continue;
            if (!merged.containsKey(pkg) && isLaunchableExternalPackage(pm, pkg)) {
                merged.put(pkg, System.currentTimeMillis() - 15_000L);
            }
        }

        List<RecentAppItem> out = new ArrayList<>();
        for (Map.Entry<String, Long> e : merged.entrySet()) {
            String pkg = e.getKey();
            String label = getAppLabel(pkg);
            if (label.isEmpty()) label = pkg;
            boolean isPlaying = pkg.equals(playingPkg);
            boolean isRunning = runningPkgs.contains(pkg);
            out.add(new RecentAppItem(pkg, label, e.getValue(), isPlaying, isRunning));
        }

        Collections.sort(out, (a, b) -> {
            if (a.isPlaying != b.isPlaying) return a.isPlaying ? -1 : 1;
            return Long.compare(b.lastUsedMs, a.lastUsedMs);
        });
        if (out.size() > MAX_RECENT_APPS) {
            return new ArrayList<>(out.subList(0, MAX_RECENT_APPS));
        }
        return out;
    }

    private boolean isLaunchableExternalPackage(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.startsWith("internal://")
                || pkg.equals(appCtx.getPackageName())
                || "android".equals(pkg)
                || "com.android.systemui".equals(pkg)) {
            return false;
        }
        synchronized (appMap) {
            if (appMap.containsKey(pkg)) return true;
        }
        if (pm == null) return false;
        try {
            return pm.getLaunchIntentForPackage(pkg) != null
                    || pm.getLeanbackLaunchIntentForPackage(pkg) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    public void switchToRecentApp(String pkg) {
        if (pkg == null || pkg.isEmpty()) return;
        clearAccWakeGuard();
        recordRecentApp(pkg);
        // 1. Try instant moveTaskToFront when an existing task ID is visible
        try {
            ActivityManager am = (ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(16);
                if (tasks != null) {
                    for (ActivityManager.RunningTaskInfo t : tasks) {
                        if (t != null && t.baseActivity != null && pkg.equals(t.baseActivity.getPackageName())) {
                            am.moveTaskToFront(t.id, ActivityManager.MOVE_TASK_WITH_HOME);
                            return;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        // 2. Clean resume-to-front launch intent (never resets user's in-app state!)
        try {
            PackageManager pm = appCtx.getPackageManager();
            Intent i = pm.getLaunchIntentForPackage(pkg);
            if (i == null) i = pm.getLeanbackLaunchIntentForPackage(pkg);
            if (i != null) {
                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                appCtx.startActivity(i);
                return;
            }
        } catch (Throwable ignored) {}
        launchPackage(pkg);
    }

    public void closeRecentApp(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.equals(appCtx.getPackageName())) return;
        synchronized (recentAppsMru) {
            recentAppsMru.remove(pkg);
        }
        saveRecentAppsMru();
        killSingleBackgroundPackage(pkg);
    }

    public void clearAllRecentApps(List<String> pkgs) {
        synchronized (recentAppsMru) {
            recentAppsMru.clear();
        }
        saveRecentAppsMru();
        if (pkgs != null) {
            for (String pkg : pkgs) {
                killSingleBackgroundPackage(pkg);
            }
        }
    }

    private void killSingleBackgroundPackage(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.equals(appCtx.getPackageName())) return;
        // On Jancar JCRK01 / ivi-services, ISystem.closeApp(pkg) (#15) cleanly frees RAM at system level!
        carStereoBridge.closeJancarApp(pkg);
        try {
            ActivityManager am = (ActivityManager) appCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                am.killBackgroundProcesses(pkg);
            }
        } catch (Throwable ignored) {}
    }

    // -------------------------------------------------------------------------
    // Volume & Hardware Equalizer (Page 2)
    // -------------------------------------------------------------------------

    public void adjustVolume(boolean up) {
        try {
            // If running on a real Jancar head unit (JCRK01 / RK3326 / AC8227L / AC8257),
            // ALWAYS route to Jancar ivi-services hardware volume engine in BOTH Car Stereo & Standard builds!
            if (carStereoBridge.isJancarPlatform()) {
                int pct = carStereoBridge.adjustVolume(up);
                if (pct >= 0) {
                    NativeBridge.nativeUpdateVolume(pct);
                    listener.onSystemStateUpdated();
                } else {
                    syncVolumeToRust(true);
                }
                return;
            }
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

    public void refreshDetectedDspAsync() {
        bgExec.execute(() -> {
            try {
                DspDetector.Result res = DspDetector.detect(appCtx, audioManager);
                mainHandler.post(() -> {
                    NativeBridge.nativeUpdateDetectedDsp(res.detected, res.name, res.detail, res.packageName);
                    listener.onSystemStateUpdated();
                });
            } catch (Throwable ignored) {}
        });
    }

    private void ensureAudioEffectsCreated() {
        if (eq13Engine == null && Build.VERSION.SDK_INT >= 28) {
            eq13Engine = Api28EqHelper.tryCreate(EditionConfig.IS_CAR_STEREO);
        }
        if (eq13Engine == null && equalizer == null) {
            try {
                equalizer = new Equalizer(0, 0);
                equalizer.setEnabled(true);
            } catch (Throwable ignored) {
                equalizer = null;
            }
        }
        if (overVolume != null) {
            overVolume.setEqHelper(eq13Engine);
        }
    }

    private void releaseBassBoost() {
        if (bassBoost != null) {
            try { bassBoost.setEnabled(false); } catch (Throwable ignored) {}
            try { bassBoost.release(); } catch (Throwable ignored) {}
            bassBoost = null;
        }
    }

    private void releaseVirtualizer() {
        if (virtualizer != null) {
            try { virtualizer.setEnabled(false); } catch (Throwable ignored) {}
            try { virtualizer.release(); } catch (Throwable ignored) {}
            virtualizer = null;
        }
    }

    public void applyEqParams(String csv) {
        if (csv == null || csv.isEmpty()) return;
        lastAppliedEqCsv = csv;
        String[] parts = csv.split(",");
        if (parts.length < 7) return;
        try {
            boolean wantEnabled;
            int offset;
            if (parts.length >= 16) {
                wantEnabled = "1".equals(parts[0].trim());
                offset = 1;
            } else {
                wantEnabled = true;
                offset = 0;
            }

            // ZERO-TOUCH BYPASS when Equalizer is OFF: release ALL session-0 AudioEffects so native
            // hardware/software DSP frequency curves pass through 100% untouched with ZERO drop or clipping!
            if (!wantEnabled) {
                eqEnabled = false;
                eqSuspendedForCall = false;
                releaseAudioEffects();
                if (overVolume != null) {
                    overVolume.setEqHelper(null);
                }
                return;
            }

            eqEnabled = true;
            // While an incoming/outgoing call is active, defer session-0 AudioEffect creation until hangup!
            if (eqSuspendedForCall) {
                return;
            }
            ensureAudioEffectsCreated();

            float[] gainsDb = new float[13];
            int bassIdx;
            int virtIdx;
            if (parts.length - offset >= 15) {
                for (int i = 0; i < 13; i++) {
                    int val = Math.max(-100, Math.min(100, Integer.parseInt(parts[offset + i].trim())));
                    gainsDb[i] = val * 0.12f; // -12dB .. +12dB
                }
                bassIdx = offset + 13;
                virtIdx = offset + 14;
            } else {
                // Legacy 5-band fallback
                float[] old = new float[5];
                for (int i = 0; i < 5; i++) {
                    int val = Math.max(-100, Math.min(100, Integer.parseInt(parts[offset + i].trim())));
                    old[i] = val * 0.12f;
                }
                for (int i = 0; i < 13; i++) {
                    float pos = i * 4f / 12f;
                    int lo = Math.min(4, (int) Math.floor(pos));
                    int hi = Math.min(4, lo + 1);
                    float frac = pos - lo;
                    gainsDb[i] = old[lo] + (old[hi] - old[lo]) * frac;
                }
                bassIdx = offset + 5;
                virtIdx = offset + 6;
            }

            int bass = Math.max(0, Math.min(100, Integer.parseInt(parts[bassIdx].trim())));
            int virt = Math.max(0, Math.min(100, Integer.parseInt(parts[virtIdx].trim())));

            if (eq13Engine != null && Build.VERSION.SDK_INT >= 28) {
                // API 28+: Stereo DynamicsProcessing with automatic negative preamp headroom compensation,
                // integrated smooth low-shelf Bass Boost (eliminating buggy Q11/TQ9 BassBoost HAL clipping!),
                // and soft mastering limiter. Never stack legacy BassBoost(0, 0) on top.
                releaseBassBoost();
                ((Api28EqHelper) eq13Engine).applyGainsAndBass(gainsDb, bass);
            } else if (equalizer != null) {
                // API 25-27 legacy Equalizer: direct 0 dB headroom curve (no full-mix attenuation when boosting bass)
                short bands = equalizer.getNumberOfBands();
                short[] range = equalizer.getBandLevelRange();
                short minLvl = range[0];
                short maxLvl = range[1];
                for (short b = 0; b < bands; b++) {
                    float freqHz = Math.max(20f, equalizer.getCenterFreq(b) / 1000f);
                    float db = Math.max(-12f, Math.min(12f, sampleEq13AtFreqHz(gainsDb, freqHz)));
                    int targetMb = Math.round(db * 100f);
                    short target = (short) Math.max(minLvl, Math.min(maxLvl, targetMb));
                    equalizer.setBandLevel(b, target);
                }

                // Legacy BassBoost only when > 0, keeping punchy bass without attenuating vocals
                if (bass > 0) {
                    if (bassBoost == null) {
                        try {
                            bassBoost = new BassBoost(0, 0);
                            bassBoost.setEnabled(true);
                        } catch (Throwable ignored) {
                            bassBoost = null;
                        }
                    }
                    if (bassBoost != null && bassBoost.getStrengthSupported()) {
                        int cap = EditionConfig.IS_CAR_STEREO ? 650 : 850;
                        short strength = (short) Math.max(0, Math.min(cap, Math.round(bass * (cap / 100f))));
                        bassBoost.setStrength(strength);
                    }
                } else {
                    releaseBassBoost();
                }
            }

            // Virtualizer: lazy attach ONLY when > 0, softly capped on Car Stereo to avoid phase clipping
            if (virt > 0) {
                if (virtualizer == null) {
                    try {
                        virtualizer = new Virtualizer(0, 0);
                        virtualizer.setEnabled(true);
                    } catch (Throwable ignored) {
                        virtualizer = null;
                    }
                }
                if (virtualizer != null && virtualizer.getStrengthSupported()) {
                    int cap = EditionConfig.IS_CAR_STEREO ? 450 : 800;
                    short strength = (short) Math.max(0, Math.min(cap, Math.round(virt * (cap / 100f))));
                    virtualizer.setStrength(strength);
                }
            } else {
                releaseVirtualizer();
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
        if (equalizer != null) {
            try { equalizer.setEnabled(false); } catch (Throwable ignored) {}
            try { equalizer.release(); } catch (Throwable ignored) {}
            equalizer = null;
        }
        releaseBassBoost();
        releaseVirtualizer();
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
            f.addAction("com.android.music.queuechanged");
            f.addAction("com.spotify.music.metadatachanged");
            f.addAction("com.spotify.music.playbackstatechanged");
            f.addAction("com.maxmpz.audioplayer.TRACK_CHANGED");
            f.addAction("com.maxmpz.audioplayer.STATUS_CHANGED");
            f.addAction("org.videolan.vlc.metachanged");
            f.addAction("org.videolan.vlc.playstatechanged");
            f.addAction("com.apple.android.music.metachanged");
            f.addAction("com.soundcloud.android.metachanged");
            f.addAction("com.pandora.android.metachanged");
            f.addAction("com.htc.music.metachanged");
            f.addAction("com.miui.player.metachanged");
            f.addAction("com.miui.player.playstatechanged");
            f.addAction("com.sec.android.app.music.metachanged");
            f.addAction("com.sec.android.app.music.playstatechanged");
            f.addAction("com.amazon.mp3.metachanged");
            f.addAction("com.amazon.mp3.playstatechanged");
            f.addAction("com.andrew.apollo.metachanged");
            f.addAction("com.jrtstudio.AnotherMusicPlayer.metachanged");
            f.addAction("com.jrtstudio.AnotherMusicPlayer.playstatechanged");
            f.addAction("com.doubleTwist.androidPlayer.metachanged");
            f.addAction("com.doubleTwist.androidPlayer.playstatechanged");
            f.addAction("com.sonyericsson.music.metachanged");
            f.addAction("com.sonyericsson.music.playbackcontrol.ACTION_TRACK_STARTED");
            f.addAction("com.sonyericsson.music.playbackcontrol.ACTION_PAUSED");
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

    private void registerApi26MediaPlaybackWatcher() {
        if (Build.VERSION.SDK_INT < 26 || audioManager == null || api26MediaPlaybackCallback != null) return;
        try {
            api26MediaPlaybackCallback = Api26MediaPlaybackHelper.register(
                    audioManager,
                    mainHandler,
                    active -> {
                        boolean prev = api26MediaAudioActive;
                        api26MediaAudioActive = active;
                        if (active) {
                            lastLocalMediaActiveMs = SystemClock.elapsedRealtime();
                        }
                        if (active != prev || displayedMediaSource == MEDIA_SRC_NONE
                                || displayedMediaSource == MEDIA_SRC_NOTIFICATION
                                || displayedMediaSource == MEDIA_SRC_RAW_AUDIO) {
                            mainHandler.removeCallbacks(mediaRefreshDebouncedRunnable);
                            mainHandler.postDelayed(mediaRefreshDebouncedRunnable, 180L);
                        }
                    });
        } catch (Throwable ignored) {}
    }

    private void unregisterApi26MediaPlaybackWatcher() {
        if (Build.VERSION.SDK_INT < 26 || audioManager == null || api26MediaPlaybackCallback == null) return;
        try {
            Api26MediaPlaybackHelper.unregister(audioManager, api26MediaPlaybackCallback);
        } catch (Throwable ignored) {}
        api26MediaPlaybackCallback = null;
        api26MediaAudioActive = false;
    }

    private boolean isSystemMediaAudioActive() {
        if (api26MediaAudioActive) return true;
        try {
            return audioManager != null && audioManager.isMusicActive();
        } catch (Throwable ignored) {
            return false;
        }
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
        List<MediaController> mgrList = null;
        try {
            if (mediaSessionManager == null) {
                mediaSessionManager = (MediaSessionManager) appCtx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            }
            if (mediaSessionManager != null) {
                ComponentName cn = new ComponentName(appCtx, CarNotificationListener.class);
                mgrList = mediaSessionManager.getActiveSessions(cn);
            }
        } catch (SecurityException ignored) {
            // Notification access not yet granted; fall through to notification/broadcast/raw-audio paths
        } catch (Throwable ignored) {}

        List<MediaController> merged = mergeNotificationMediaSessions(mgrList);
        if (!merged.isEmpty() || !trackedControllers.isEmpty()) {
            applyActiveSessions(merged);
            return;
        }
        pushCurrentMediaState();
    }

    /**
     * Merges active MediaSessions from MediaSessionManager with MediaSession.Tokens embedded inside
     * active media/video notifications (catches background browsers, video players & Media3 sessions
     * that MediaSessionManager.getActiveSessions() occasionally omits on Android 11-16 and OEM ROMs).
     */
    private List<MediaController> mergeNotificationMediaSessions(List<MediaController> mgrList) {
        ArrayList<MediaController> merged = new ArrayList<>();
        String selfPkg = appCtx.getPackageName();
        if (mgrList != null) {
            for (int i = 0; i < mgrList.size(); i++) {
                MediaController mc = mgrList.get(i);
                if (mc == null) continue;
                String pkg = safeStr(mc.getPackageName());
                if (selfPkg.equals(pkg) || isExcludedMediaSessionPackage(pkg)) continue;
                if (!containsSessionToken(merged, mc.getSessionToken())) {
                    merged.add(mc);
                }
            }
        }
        List<CarNotificationListener.MediaNotificationInfo> notifs =
                CarNotificationListener.findAllMediaNotifications(appCtx);
        for (int i = 0; i < notifs.size(); i++) {
            CarNotificationListener.MediaNotificationInfo ni = notifs.get(i);
            if (ni == null || ni.sessionToken == null) continue;
            if (selfPkg.equals(ni.packageName) || isExcludedMediaSessionPackage(ni.packageName)) continue;
            if (containsSessionToken(merged, ni.sessionToken)) continue;
            try {
                MediaController mc = new MediaController(appCtx, ni.sessionToken);
                merged.add(mc);
            } catch (Throwable ignored) {}
        }
        return merged;
    }

    private static boolean containsSessionToken(List<MediaController> list, MediaSession.Token token) {
        if (token == null) return false;
        for (int i = 0; i < list.size(); i++) {
            MediaController existing = list.get(i);
            if (existing != null && token.equals(existing.getSessionToken())) {
                return true;
            }
        }
        return false;
    }

    private static boolean isExcludedMediaSessionPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String lp = pkg.toLowerCase(Locale.US);
        return lp.contains("telecom") || lp.contains("incallui") || lp.contains("dialer");
    }

    private boolean hasSameSessionTokens(List<MediaController> next) {
        if (next.size() != trackedControllers.size()) return false;
        for (int i = 0; i < next.size(); i++) {
            MediaController a = next.get(i);
            MediaController b = trackedControllers.get(i);
            if (a == null || b == null) return false;
            MediaSession.Token ta = a.getSessionToken();
            MediaSession.Token tb = b.getSessionToken();
            if (ta == null || !ta.equals(tb)) return false;
        }
        return true;
    }

    private void applyActiveSessions(List<MediaController> list) {
        List<MediaController> safeList = (list != null) ? list : Collections.emptyList();
        if (hasSameSessionTokens(safeList)) {
            reselectBestControllerAndPush();
            return;
        }
        detachAllMediaControllers();
        for (int i = 0; i < safeList.size(); i++) {
            final MediaController mc = safeList.get(i);
            if (mc == null) continue;
            MediaController.Callback cb = new MediaController.Callback() {
                @Override
                public void onMetadataChanged(MediaMetadata metadata) {
                    markSessionTouched(mc);
                    reselectBestControllerAndPush();
                }

                @Override
                public void onPlaybackStateChanged(PlaybackState state) {
                    if (isStatePlaying(state)) {
                        markSessionTouched(mc);
                    }
                    reselectBestControllerAndPush();
                }

                @Override
                public void onQueueChanged(List<MediaSession.QueueItem> queue) {
                    reselectBestControllerAndPush();
                }

                @Override
                public void onExtrasChanged(Bundle extras) {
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
        reselectBestControllerAndPush();
    }

    private void markSessionTouched(MediaController mc) {
        if (mc == null) return;
        MediaSession.Token token = mc.getSessionToken();
        long now = SystemClock.elapsedRealtime();
        if (token != null) {
            sessionLastActiveMs.put(token, now);
            if (sessionLastActiveMs.size() > 24) {
                sessionLastActiveMs.clear();
                sessionLastActiveMs.put(token, now);
            }
        }
        if (!isOemBluetoothPackage(safeStr(mc.getPackageName()))) {
            lastLocalMediaActiveMs = now;
        } else {
            lastBtAudioActiveMs = now;
        }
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
        List<CarNotificationListener.MediaNotificationInfo> allNotifs =
                CarNotificationListener.findAllMediaNotifications(appCtx);
        activeMediaController = pickBestController(trackedControllers, allNotifs);
        pushCurrentMediaState(allNotifs);
    }

    private MediaController pickBestController(
            List<MediaController> list,
            List<CarNotificationListener.MediaNotificationInfo> allNotifs) {
        if (list == null || list.isEmpty()) return null;
        boolean sysAudioActive = isSystemMediaAudioActive();
        long mostRecentTouchMs = 0L;
        for (int i = 0; i < list.size(); i++) {
            MediaController mc = list.get(i);
            if (mc == null) continue;
            MediaSession.Token tok = mc.getSessionToken();
            if (isStatePlaying(mc.getPlaybackState())) {
                markSessionTouched(mc);
            }
            Long t = tok != null ? sessionLastActiveMs.get(tok) : null;
            if (t != null && t > mostRecentTouchMs) mostRecentTouchMs = t;
        }

        MediaController best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < list.size(); i++) {
            MediaController mc = list.get(i);
            if (mc == null) continue;
            String pkg = safeStr(mc.getPackageName());
            if (appCtx.getPackageName().equals(pkg) || isExcludedMediaSessionPackage(pkg)) continue;

            PlaybackState ps = mc.getPlaybackState();
            MediaMetadata meta = mc.getMetadata();
            MediaDescription qDesc = findActiveQueueDescription(mc, ps);
            CarNotificationListener.MediaNotificationInfo notif = matchNotificationForController(mc, allNotifs);
            int state = ps != null ? ps.getState() : PlaybackState.STATE_NONE;

            boolean hasTitle = (meta != null && !extractMetaTitle(meta).isEmpty())
                    || (qDesc != null && !charSeqToStr(qDesc.getTitle()).isEmpty())
                    || (notif != null && !notif.title.isEmpty());
            boolean hasArt = (meta != null && hasAnyArtwork(meta))
                    || (qDesc != null && (qDesc.getIconBitmap() != null || qDesc.getIconUri() != null))
                    || (notif != null && notif.artwork != null);

            int score = 0;
            if (state == PlaybackState.STATE_PLAYING) {
                score += 1000;
            } else if (isStatePlaying(ps)) {
                score += 820; // BUFFERING / CONNECTING / FF / REW / SKIPPING_*
            } else if (state == PlaybackState.STATE_PAUSED) {
                score += 300;
            } else if (state == PlaybackState.STATE_STOPPED) {
                score += 80;
            } else if (state == PlaybackState.STATE_NONE) {
                // Some browsers, WebViews & video players leave PlaybackState at NONE while streaming audio!
                if (notif != null && notif.playStateHint == 1) {
                    score += 850;
                } else if (sysAudioActive && (hasTitle || (notif != null && notif.ongoing))) {
                    score += 550;
                } else if (hasTitle || hasArt) {
                    score += 160;
                }
            }

            if (hasTitle) score += 150;
            if (hasArt) score += 60;
            if (notif != null && notif.ongoing) score += 80;
            if (notif != null && notif.playStateHint == 1 && state != PlaybackState.STATE_PAUSED) score += 90;

            MediaSession.Token tok = mc.getSessionToken();
            Long touched = tok != null ? sessionLastActiveMs.get(tok) : null;
            if (touched != null && mostRecentTouchMs > 0L && touched == mostRecentTouchMs) {
                score += 120;
            }
            if (i == 0) score += 10; // slight preference for Android's top-ranked active session

            boolean eligible = (score >= 120)
                    || isStatePlaying(ps)
                    || state == PlaybackState.STATE_PAUSED
                    || (notif != null && notif.ongoing);
            if (eligible && score > bestScore) {
                bestScore = score;
                best = mc;
            }
        }
        return best;
    }

    private static CarNotificationListener.MediaNotificationInfo matchNotificationForController(
            MediaController mc,
            List<CarNotificationListener.MediaNotificationInfo> allNotifs) {
        if (mc == null || allNotifs == null || allNotifs.isEmpty()) return null;
        MediaSession.Token tok = mc.getSessionToken();
        String pkg = safeStr(mc.getPackageName());
        CarNotificationListener.MediaNotificationInfo pkgFallback = null;
        for (int i = 0; i < allNotifs.size(); i++) {
            CarNotificationListener.MediaNotificationInfo ni = allNotifs.get(i);
            if (ni == null) continue;
            if (tok != null && tok.equals(ni.sessionToken)) {
                return ni;
            }
            if (!pkg.isEmpty() && pkg.equals(ni.packageName) && pkgFallback == null) {
                pkgFallback = ni;
            }
        }
        return pkgFallback;
    }

    private static CarNotificationListener.MediaNotificationInfo pickBestPureNotificationPlayer(
            List<CarNotificationListener.MediaNotificationInfo> allNotifs) {
        if (allNotifs == null || allNotifs.isEmpty()) return null;
        CarNotificationListener.MediaNotificationInfo best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < allNotifs.size(); i++) {
            CarNotificationListener.MediaNotificationInfo ni = allNotifs.get(i);
            if (ni == null || ni.sessionToken != null) continue; // Session-backed ones are already in MediaController pool
            if (ni.title.isEmpty() && !ni.hasTransportControls()) continue;
            int score = 20;
            if (ni.playStateHint == 1) score += 200;
            else if (ni.playStateHint == 0) score += 60;
            if (ni.ongoing) score += 80;
            if (ni.hasTransportControls()) score += 70;
            if (ni.strictMediaStyle) score += 50;
            if (ni.artwork != null) score += 30;
            if (score > bestScore || (score == bestScore && best != null && ni.postTime > best.postTime)) {
                bestScore = score;
                best = ni;
            }
        }
        return best;
    }

    private boolean isOemBluetoothPackage(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (pkg.equals(carStereoBridge.getActiveBtMusicPackage())
                || pkg.equals(carStereoBridge.getActiveBtPhonePackage())) {
            return true;
        }
        String lp = pkg.toLowerCase(Locale.US);
        return lp.contains("btmusic") || lp.contains("bt.music") || lp.contains("bt_music")
                || lp.contains("btaudio") || lp.contains("bt_audio") || lp.contains("bluetooth");
    }

    private boolean isControllerEffectivelyPlaying(
            MediaController mc,
            CarNotificationListener.MediaNotificationInfo notif,
            boolean sysAudioActive) {
        if (mc == null) return false;
        PlaybackState ps = mc.getPlaybackState();
        if (isStatePlaying(ps)) return true;
        int st = ps != null ? ps.getState() : PlaybackState.STATE_NONE;
        if (st == PlaybackState.STATE_NONE) {
            if (notif != null && notif.playStateHint == 1) return true;
            if (sysAudioActive && notif != null && notif.ongoing) return true;
        }
        return false;
    }

    private void updateCarLocalPlayingFlag(boolean nonBtPlaying) {
        if (EditionConfig.IS_CAR_STEREO) {
            localNonBtPlayingFlag = nonBtPlaying;
            BtAudioKeepAliveService.updateLauncherState(isResumed, nonBtPlaying, phoneLinkFgFlag);
        }
    }

    private void pushCurrentMediaState() {
        pushCurrentMediaState(CarNotificationListener.findAllMediaNotifications(appCtx));
    }

    private void pushCurrentMediaState(List<CarNotificationListener.MediaNotificationInfo> allNotifs) {
        mainHandler.removeCallbacks(mediaProgressTicker);

        boolean sysAudioActive = isSystemMediaAudioActive();
        MediaController mc = activeMediaController;
        CarNotificationListener.MediaNotificationInfo mcNotif = matchNotificationForController(mc, allNotifs);
        boolean mcPlaying = isControllerEffectivelyPlaying(mc, mcNotif, sysAudioActive);

        CarNotificationListener.MediaNotificationInfo pureNotif = pickBestPureNotificationPlayer(allNotifs);
        boolean pureNotifPlaying = pureNotif != null && (
                pureNotif.playStateHint == 1
                        || (pureNotif.playStateHint < 0 && pureNotif.ongoing && sysAudioActive));

        CarStereoBridge.BtAudioSnapshot btAudio = carStereoBridge.getBtAudioSnapshot();
        boolean btPlaying = btAudio.available && btAudio.playing;
        boolean bcActive = !bcTitle.isEmpty() && bcPlaying;

        if (btPlaying) {
            lastBtAudioActiveMs = SystemClock.elapsedRealtime();
        }
        if ((mcPlaying && mc != null && !isOemBluetoothPackage(safeStr(mc.getPackageName())))
                || pureNotifPlaying || bcActive) {
            lastLocalMediaActiveMs = SystemClock.elapsedRealtime();
        }

        // Priority Phase 1: Any LIVE actively playing source always wins!
        int chosen = MEDIA_SRC_NONE;
        if (mc != null && mcPlaying) {
            chosen = MEDIA_SRC_SESSION;
        } else if (pureNotif != null && pureNotifPlaying) {
            chosen = MEDIA_SRC_NOTIFICATION;
        } else if (btPlaying) {
            chosen = MEDIA_SRC_BT_AUDIO;
        } else if (bcActive) {
            chosen = MEDIA_SRC_BROADCAST;
        } else {
            // Priority Phase 2: All sources paused/idle -> keep the most recently active paused player
            // so Car Stereo BT Audio NEVER steals Play/Next/Prev from paused YouTube / VLC / MX / Spotify!
            boolean preferBtPaused = btAudio.available && (lastBtAudioActiveMs > lastLocalMediaActiveMs);
            if (preferBtPaused) {
                chosen = MEDIA_SRC_BT_AUDIO;
            } else if (mc != null) {
                chosen = MEDIA_SRC_SESSION;
            } else if (pureNotif != null) {
                chosen = MEDIA_SRC_NOTIFICATION;
            } else if (btAudio.available) {
                chosen = MEDIA_SRC_BT_AUDIO;
            } else if (!bcTitle.isEmpty()) {
                chosen = MEDIA_SRC_BROADCAST;
            } else if (sysAudioActive) {
                chosen = MEDIA_SRC_RAW_AUDIO;
            }
        }

        // Render chosen source
        if (chosen == MEDIA_SRC_SESSION && mc != null) {
            MediaMetadata meta = mc.getMetadata();
            PlaybackState ps = mc.getPlaybackState();
            MediaDescription qDesc = findActiveQueueDescription(mc, ps);
            String pkg = safeStr(mc.getPackageName());
            String appLbl = getAppLabel(pkg);

            String title = firstNonEmpty(
                    meta != null ? extractMetaTitle(meta) : "",
                    qDesc != null ? charSeqToStr(qDesc.getTitle()) : "");
            String artist = firstNonEmpty(
                    meta != null ? extractMetaArtist(meta) : "",
                    qDesc != null ? charSeqToStr(qDesc.getSubtitle()) : "");
            String album = firstNonEmpty(
                    meta != null ? extractMetaAlbum(meta) : "",
                    qDesc != null ? charSeqToStr(qDesc.getDescription()) : "");
            long duration = sanitizeDurationMs(
                    meta != null ? meta.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L);

            if (mcNotif != null) {
                if (title.isEmpty()) title = mcNotif.title;
                if (artist.isEmpty()) artist = mcNotif.artist;
                if (album.isEmpty()) album = mcNotif.album;
            }
            if (title.isEmpty()) title = appLbl.isEmpty() ? "Media Playing" : appLbl;
            if (album.isEmpty() && !appLbl.isEmpty()
                    && !appLbl.equalsIgnoreCase(title) && !appLbl.equalsIgnoreCase(artist)) {
                album = appLbl;
            }

            displayedMediaSource = MEDIA_SRC_SESSION;
            displayedMediaPlaying = mcPlaying;
            displayedMediaPackage = pkg;
            activeMediaNotification = mcNotif;
            updateCarLocalPlayingFlag(mcPlaying && !isOemBluetoothPackage(pkg));

            String trackKey = pkg + "|" + title + "|" + duration;
            if (!trackKey.equals(currentMediaTrackKey)) {
                currentMediaTrackKey = trackKey;
                currentTrackStartElapsedMs = SystemClock.elapsedRealtime();
                if (!trackKey.equals(lastSeekTrackKey)) {
                    lastSeekTargetMs = -1L;
                }
            }

            long livePosMs = computeLivePositionMs(ps, duration, trackKey);
            float progress = duration > 0L
                    ? Math.max(0f, Math.min(1f, (float) livePosMs / (float) duration))
                    : 0f;

            NativeBridge.nativeUpdateMedia(title, artist, album, pkg, mcPlaying, progress, livePosMs, duration);
            resolveAlbumArtAsync(pkg, title, meta, qDesc, mcNotif != null ? mcNotif.artwork : null);
            if (EditionConfig.IS_CAR_STEREO && !pkg.equals(lastMediaSourcePkg)) {
                lastMediaSourcePkg = pkg;
                refreshBluetoothAsync();
            }
            listener.onSystemStateUpdated();

            if (isResumed && isStateStrictlyPlaying(ps) && duration > 0L) {
                mainHandler.postDelayed(mediaProgressTicker, MEDIA_TICK_INTERVAL_MS);
            }
            return;
        }

        if (chosen == MEDIA_SRC_NOTIFICATION && pureNotif != null) {
            String pkg = safeStr(pureNotif.packageName);
            String appLbl = getAppLabel(pkg);
            String title = !pureNotif.title.isEmpty()
                    ? pureNotif.title
                    : (appLbl.isEmpty() ? "Media Playing" : appLbl);
            String artist = pureNotif.artist;
            String album = !pureNotif.album.isEmpty()
                    ? pureNotif.album
                    : (!appLbl.equalsIgnoreCase(title) && !appLbl.equalsIgnoreCase(artist) ? appLbl : "");

            displayedMediaSource = MEDIA_SRC_NOTIFICATION;
            displayedMediaPlaying = pureNotifPlaying;
            displayedMediaPackage = pkg;
            activeMediaNotification = pureNotif;
            updateCarLocalPlayingFlag(pureNotifPlaying && !isOemBluetoothPackage(pkg));

            NativeBridge.nativeUpdateMedia(title, artist, album, pkg, pureNotifPlaying, 0f, 0L, 0L);
            resolveAlbumArtAsync(pkg, title, null, null, pureNotif.artwork);
            listener.onSystemStateUpdated();
            return;
        }

        if (chosen == MEDIA_SRC_BT_AUDIO && btAudio.available) {
            boolean playing = btAudio.playing;
            long dur = sanitizeDurationMs(btAudio.durationMs);
            long pos = Math.max(0L, btAudio.positionMs);
            if (playing && btAudio.updateElapsedMs > 0L) {
                pos += (SystemClock.elapsedRealtime() - btAudio.updateElapsedMs);
            }
            if (dur > 0L) pos = Math.min(pos, dur);
            float progress = dur > 0L
                    ? Math.max(0f, Math.min(1f, (float) pos / (float) dur))
                    : 0f;

            displayedMediaSource = MEDIA_SRC_BT_AUDIO;
            displayedMediaPlaying = playing;
            displayedMediaPackage = safeStr(btAudio.packageName);
            activeMediaNotification = null;
            updateCarLocalPlayingFlag(false);

            NativeBridge.nativeUpdateMedia(
                    btAudio.title,
                    btAudio.artist,
                    btAudio.album,
                    btAudio.packageName,
                    playing,
                    progress,
                    pos,
                    dur);
            resolveAlbumArtAsync(btAudio.packageName, btAudio.title, null, null, null);
            if (EditionConfig.IS_CAR_STEREO && !safeStr(btAudio.packageName).equals(lastMediaSourcePkg)) {
                lastMediaSourcePkg = safeStr(btAudio.packageName);
                refreshBluetoothAsync();
            }
            listener.onSystemStateUpdated();
            if (isResumed && playing && dur > 0L) {
                mainHandler.postDelayed(mediaProgressTicker, MEDIA_TICK_INTERVAL_MS);
            }
            return;
        }

        if (chosen == MEDIA_SRC_BROADCAST && !bcTitle.isEmpty()) {
            boolean playing = bcPlaying || sysAudioActive;
            long dur = sanitizeDurationMs(bcDurationMs);
            long pos = Math.max(0L, bcPositionMs);
            if (playing && bcUpdateElapsedMs > 0L) {
                pos += (SystemClock.elapsedRealtime() - bcUpdateElapsedMs);
            }
            if (dur > 0L) pos = Math.min(pos, dur);
            float progress = dur > 0L
                    ? Math.max(0f, Math.min(1f, (float) pos / (float) dur))
                    : 0f;

            displayedMediaSource = MEDIA_SRC_BROADCAST;
            displayedMediaPlaying = playing;
            displayedMediaPackage = safeStr(bcPackage);
            activeMediaNotification = null;
            updateCarLocalPlayingFlag(playing && !isOemBluetoothPackage(bcPackage));

            NativeBridge.nativeUpdateMedia(bcTitle, bcArtist, bcAlbum, bcPackage, playing, progress, pos, dur);
            resolveAlbumArtAsync(bcPackage, bcTitle, null, null, null);
            listener.onSystemStateUpdated();
            if (isResumed && playing && dur > 0L) {
                mainHandler.postDelayed(mediaProgressTicker, MEDIA_TICK_INTERVAL_MS);
            }
            return;
        }

        if (chosen == MEDIA_SRC_RAW_AUDIO && sysAudioActive) {
            CarNotificationListener.MediaNotificationInfo bgNotif =
                    CarNotificationListener.findLikelyBackgroundAudioNotification(appCtx);
            if (bgNotif != null) {
                String pkg = safeStr(bgNotif.packageName);
                String appLbl = getAppLabel(pkg);
                String title = !bgNotif.title.isEmpty()
                        ? bgNotif.title
                        : (appLbl.isEmpty() ? "Audio / Video Playing" : appLbl);
                String artist = !bgNotif.artist.isEmpty() ? bgNotif.artist : "Background Playback";
                String album = !bgNotif.album.isEmpty()
                        ? bgNotif.album
                        : (!appLbl.equalsIgnoreCase(title) && !appLbl.equalsIgnoreCase(artist) ? appLbl : "");

                displayedMediaSource = MEDIA_SRC_RAW_AUDIO;
                displayedMediaPlaying = true;
                displayedMediaPackage = pkg;
                activeMediaNotification = bgNotif;
                updateCarLocalPlayingFlag(!isOemBluetoothPackage(pkg));

                NativeBridge.nativeUpdateMedia(title, artist, album, pkg, true, 0f, 0L, 0L);
                resolveAlbumArtAsync(pkg, title, null, null, bgNotif.artwork);
                listener.onSystemStateUpdated();
                return;
            }

            boolean hasAccess = isNotificationAccessEnabled();
            displayedMediaSource = MEDIA_SRC_RAW_AUDIO;
            displayedMediaPlaying = true;
            displayedMediaPackage = "";
            activeMediaNotification = null;
            updateCarLocalPlayingFlag(true);
            currentArtKey = "";
            currentArtIsReal = false;
            currentArtRequestId++;
            listener.onAlbumArtUpdated(null);

            NativeBridge.nativeUpdateMedia(
                    "Audio / Video Playing",
                    hasAccess ? "Background media stream" : "Tap album art to enable Media Access",
                    hasAccess ? "" : "Shows title & thumbnail for all apps",
                    "",
                    true,
                    0f,
                    0L,
                    0L);
            listener.onSystemStateUpdated();
            return;
        }

        // Idle / Permission guidance state
        boolean hasAccess = isNotificationAccessEnabled();
        displayedMediaSource = MEDIA_SRC_NONE;
        displayedMediaPlaying = false;
        displayedMediaPackage = "";
        activeMediaNotification = null;
        updateCarLocalPlayingFlag(false);
        currentArtKey = "";
        currentArtIsReal = false;
        currentArtRequestId++;
        listener.onAlbumArtUpdated(null);

        if (!hasAccess) {
            NativeBridge.nativeUpdateMedia(
                    "Enable Media Access",
                    "Tap album art to allow music & video",
                    "Supports YouTube, Spotify, VLC, Chrome, all apps",
                    "",
                    false,
                    0f,
                    0L,
                    0L);
        } else {
            NativeBridge.nativeUpdateMedia(
                    "No Media Playing",
                    "Tap album art to open player",
                    "",
                    "",
                    false,
                    0f,
                    0L,
                    0L);
        }
        listener.onSystemStateUpdated();
    }

    private boolean pushProgressOnlyIfPlaying() {
        if (displayedMediaSource == MEDIA_SRC_SESSION && activeMediaController != null) {
            MediaController mc = activeMediaController;
            PlaybackState ps = mc.getPlaybackState();
            MediaMetadata meta = mc.getMetadata();
            if (isStateStrictlyPlaying(ps) && meta != null) {
                long duration = sanitizeDurationMs(meta.getLong(MediaMetadata.METADATA_KEY_DURATION));
                if (duration <= 0L) return false;

                MediaDescription qDesc = findActiveQueueDescription(mc, ps);
                String pkg = safeStr(mc.getPackageName());
                String appLbl = getAppLabel(pkg);
                String title = firstNonEmpty(
                        extractMetaTitle(meta),
                        qDesc != null ? charSeqToStr(qDesc.getTitle()) : "");
                String artist = firstNonEmpty(
                        extractMetaArtist(meta),
                        qDesc != null ? charSeqToStr(qDesc.getSubtitle()) : "");
                String album = firstNonEmpty(
                        extractMetaAlbum(meta),
                        qDesc != null ? charSeqToStr(qDesc.getDescription()) : "");
                if (title.isEmpty()) title = appLbl.isEmpty() ? "Media Playing" : appLbl;
                if (album.isEmpty() && !appLbl.isEmpty()
                        && !appLbl.equalsIgnoreCase(title) && !appLbl.equalsIgnoreCase(artist)) {
                    album = appLbl;
                }
                String trackKey = pkg + "|" + title + "|" + duration;
                if (!trackKey.equals(currentMediaTrackKey)) {
                    // Track changed while ticking -> run full media+artwork refresh immediately!
                    pushCurrentMediaState();
                    return false;
                }
                long livePosMs = computeLivePositionMs(ps, duration, trackKey);
                float progress = Math.max(0f, Math.min(1f, (float) livePosMs / (float) duration));
                NativeBridge.nativeUpdateMedia(title, artist, album, pkg, true, progress, livePosMs, duration);
                listener.onSystemStateUpdated();
                return true;
            }
        }
        if (displayedMediaSource == MEDIA_SRC_BT_AUDIO) {
            CarStereoBridge.BtAudioSnapshot btAudio = carStereoBridge.getBtAudioSnapshot();
            long dur = sanitizeDurationMs(btAudio.durationMs);
            if (btAudio.available && btAudio.playing && dur > 0L) {
                long pos = Math.max(0L, btAudio.positionMs);
                if (btAudio.updateElapsedMs > 0L) {
                    pos += (SystemClock.elapsedRealtime() - btAudio.updateElapsedMs);
                }
                pos = Math.min(pos, dur);
                float progress = Math.max(0f, Math.min(1f, (float) pos / (float) dur));
                NativeBridge.nativeUpdateMedia(
                        btAudio.title,
                        btAudio.artist,
                        btAudio.album,
                        btAudio.packageName,
                        true,
                        progress,
                        pos,
                        dur);
                listener.onSystemStateUpdated();
                return true;
            }
        }
        if (displayedMediaSource == MEDIA_SRC_BROADCAST) {
            long dur = sanitizeDurationMs(bcDurationMs);
            if (!bcTitle.isEmpty() && bcPlaying && dur > 0L) {
                long pos = Math.max(0L, bcPositionMs);
                if (bcUpdateElapsedMs > 0L) {
                    pos += (SystemClock.elapsedRealtime() - bcUpdateElapsedMs);
                }
                pos = Math.min(pos, dur);
                float progress = Math.max(0f, Math.min(1f, (float) pos / (float) dur));
                NativeBridge.nativeUpdateMedia(bcTitle, bcArtist, bcAlbum, bcPackage, true, progress, pos, dur);
                listener.onSystemStateUpdated();
                return true;
            }
        }
        return false;
    }

    private void resolveAlbumArtAsync(
            final String pkg,
            final String title,
            MediaMetadata meta,
            MediaDescription queueDesc,
            final Bitmap notifArt) {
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
        if (directBmp == null && queueDesc != null) {
            directBmp = queueDesc.getIconBitmap();
        }
        if (artUri.isEmpty() && queueDesc != null && queueDesc.getIconUri() != null) {
            artUri = safeStr(queueDesc.getIconUri().toString());
        }

        final String key = safeStr(pkg) + "|" + safeStr(title) + "|" + artUri;
        final String trackIdentity = safeStr(pkg) + "|" + safeStr(title);
        if (!trackIdentity.equals(currentArtRetryKey)) {
            currentArtRetryKey = trackIdentity;
            currentArtRetryCount = 0;
            mainHandler.removeCallbacks(artRetryRunnable);
        }

        if (directBmp != null && !directBmp.isRecycled()) {
            Bitmap sq = cropSquareBitmap(directBmp, 320);
            if (sq != null) {
                currentArtKey = key;
                currentArtIsReal = true;
                mainHandler.removeCallbacks(artRetryRunnable);
                albumArtCache.put(key, sq);
                listener.onAlbumArtUpdated(sq);
                return;
            }
        }

        Bitmap cached = albumArtCache.get(key);
        if (cached != null && !cached.isRecycled()) {
            currentArtKey = key;
            currentArtIsReal = true;
            mainHandler.removeCallbacks(artRetryRunnable);
            listener.onAlbumArtUpdated(cached);
            return;
        }

        // Only short-circuit when real cover art / thumbnail is already displayed for this key;
        // if artwork was missing/fallback, allow subsequent notification/metadata updates to retry!
        if (key.equals(currentArtKey) && currentArtIsReal) {
            return;
        }
        currentArtKey = key;
        final long reqId = ++currentArtRequestId;
        final String finalArtUri = artUri;

        bgExec.execute(() -> {
            Bitmap loaded = null;
            boolean isReal = false;
            if (!finalArtUri.isEmpty()) {
                loaded = loadArtworkFromUri(finalArtUri, 320);
                if (loaded != null) isReal = true;
            }
            if (loaded == null && pkg != null && !pkg.isEmpty()) {
                // Title-matched notification artwork avoids latching onto the previous song's cover!
                Bitmap nArt = CarNotificationListener.findNotificationArtwork(appCtx, pkg, title);
                if (nArt != null && !nArt.isRecycled()) {
                    loaded = cropSquareBitmap(nArt, 320);
                    if (loaded != null) isReal = true;
                }
            }
            if (loaded == null && notifArt != null && !notifArt.isRecycled()) {
                loaded = cropSquareBitmap(notifArt, 320);
                if (loaded != null) isReal = true;
            }
            if (loaded == null && pkg != null && !pkg.isEmpty()) {
                // Clean app-icon fallback while real streaming art is still loading
                loaded = renderFallbackAppIconArt(pkg, 320);
                isReal = false;
            }
            final Bitmap finalBmp = loaded;
            final boolean finalIsReal = isReal;
            mainHandler.post(() -> {
                if (reqId != currentArtRequestId) return;
                currentArtIsReal = finalIsReal;
                if (finalBmp != null && !finalBmp.isRecycled()) {
                    if (finalIsReal) {
                        albumArtCache.put(key, finalBmp);
                        mainHandler.removeCallbacks(artRetryRunnable);
                    }
                    listener.onAlbumArtUpdated(finalBmp);
                } else {
                    listener.onAlbumArtUpdated(null);
                }
                // Streaming apps (Spotify, YouTube Music, Apple Music, JOOX, Chrome) frequently populate
                // MediaMetadata artwork / notification cover 300-2000ms AFTER track title changes!
                // Schedule up to 2 lightweight retries so real album art ALWAYS lands reliably.
                if (!finalIsReal && isResumed && !displayBlackout
                        && trackIdentity.equals(currentArtRetryKey) && currentArtRetryCount < 2) {
                    currentArtRetryCount++;
                    long delayMs = (currentArtRetryCount == 1) ? 900L : 2_200L;
                    mainHandler.removeCallbacks(artRetryRunnable);
                    mainHandler.postDelayed(artRetryRunnable, delayMs);
                }
            });
        });
    }

    private Bitmap renderFallbackAppIconArt(String pkg, int sizePx) {
        if (pkg == null || pkg.isEmpty()) return null;
        try {
            PackageManager pm = appCtx.getPackageManager();
            Drawable d = pm.getApplicationIcon(pkg);
            if (d == null) return null;
            Bitmap out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(out);
            c.drawColor(0xFF0E1622);
            int pad = Math.round(sizePx * 0.22f);
            d.setBounds(pad, pad, sizePx - pad, sizePx - pad);
            d.draw(c);
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private Bitmap loadArtworkFromUri(String uriStr, int targetSize) {
        if (uriStr == null || uriStr.isEmpty()) return null;
        try {
            if (uriStr.startsWith("http://") || uriStr.startsWith("https://")) {
                // Manual cross-scheme redirect follower (Java HttpURLConnection drops http <-> https redirects!)
                // + legacy Android 7.1-9 TLS fallback + 1 quick retry on transient car 4G jitter.
                for (int attempt = 0; attempt < 2; attempt++) {
                    Bitmap bmp = downloadHttpArtworkFollowingRedirects(uriStr, targetSize);
                    if (bmp != null) return bmp;
                    if (attempt == 0) {
                        SystemClock.sleep(450L);
                    }
                }
                return null;
            } else if (uriStr.startsWith("/") || uriStr.startsWith("file://")) {
                String path = uriStr.startsWith("file://") ? Uri.parse(uriStr).getPath() : uriStr;
                if (path == null || path.isEmpty()) return null;
                File file = new File(path);
                if (!file.isFile() || !file.canRead()) return null;
                BitmapFactory.Options bounds = new BitmapFactory.Options();
                bounds.inJustDecodeBounds = true;
                try (InputStream is = new FileInputStream(file)) {
                    BitmapFactory.decodeStream(is, null, bounds);
                }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, targetSize);
                try (InputStream is = new FileInputStream(file)) {
                    Bitmap raw = BitmapFactory.decodeStream(is, null, opts);
                    return cropSquareBitmap(raw, targetSize);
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
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, targetSize);
                try (InputStream is = appCtx.getContentResolver().openInputStream(uri)) {
                    if (is == null) return null;
                    Bitmap raw = BitmapFactory.decodeStream(is, null, opts);
                    return cropSquareBitmap(raw, targetSize);
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private Bitmap downloadHttpArtworkFollowingRedirects(String initialUrl, int targetSize) {
        String currentUrl = initialUrl;
        for (int hop = 0; hop < 4; hop++) {
            HttpURLConnection conn = null;
            try {
                conn = openArtworkHttpWithTlsFallback(currentUrl);
                if (conn == null) return null;
                int code = conn.getResponseCode();
                if (code == HttpURLConnection.HTTP_MOVED_PERM
                        || code == HttpURLConnection.HTTP_MOVED_TEMP
                        || code == HttpURLConnection.HTTP_SEE_OTHER
                        || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) return null;
                    currentUrl = new URL(new URL(currentUrl), loc.trim()).toString();
                    continue;
                }
                if (code == HttpURLConnection.HTTP_OK) {
                    try (InputStream is = conn.getInputStream()) {
                        byte[] bytes = readBoundedBytes(is, 4 * 1024 * 1024);
                        if (bytes != null && bytes.length > 0) {
                            return decodeSampledSquareBytes(bytes, targetSize);
                        }
                    }
                }
                return null;
            } catch (Throwable ignored) {
                return null;
            } finally {
                if (conn != null) conn.disconnect();
            }
        }
        return null;
    }

    private HttpURLConnection openArtworkHttpWithTlsFallback(String urlStr) throws IOException {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setConnectTimeout(5500);
            conn.setReadTimeout(5500);
            conn.setInstanceFollowRedirects(false);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36");
            conn.setRequestProperty("Accept", "image/*");
            conn.getResponseCode();
            return conn;
        } catch (IOException ioEx) {
            if (!isTlsFailure(ioEx) || !urlStr.startsWith("https://")) {
                if (conn != null) {
                    try { conn.disconnect(); } catch (Throwable ignored) {}
                }
                throw ioEx;
            }
            if (conn != null) {
                try { conn.disconnect(); } catch (Throwable ignored) {}
            }
            HttpURLConnection httpConn = (HttpURLConnection) new URL("http://" + urlStr.substring(8)).openConnection();
            httpConn.setConnectTimeout(5500);
            httpConn.setReadTimeout(5500);
            httpConn.setInstanceFollowRedirects(false);
            httpConn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 13) AppleWebKit/537.36");
            httpConn.setRequestProperty("Accept", "image/*");
            httpConn.getResponseCode();
            return httpConn;
        }
    }

    private static byte[] readBoundedBytes(InputStream is, int maxBytes) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream(16384);
        byte[] buf = new byte[8192];
        int total = 0;
        int n;
        while ((n = is.read(buf)) > 0) {
            total += n;
            if (total > maxBytes) return null;
            bos.write(buf, 0, n);
        }
        return bos.toByteArray();
    }

    private static Bitmap decodeSampledSquareBytes(byte[] bytes, int targetSize) {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(bytes, 0, bytes.length, bounds);
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = computeSampleSize(bounds.outWidth, bounds.outHeight, targetSize);
        Bitmap raw = BitmapFactory.decodeByteArray(bytes, 0, bytes.length, opts);
        return cropSquareBitmap(raw, targetSize);
    }

    private static int computeSampleSize(int w, int h, int targetSize) {
        int sample = 1;
        while ((w / (sample * 2)) >= targetSize && (h / (sample * 2)) >= targetSize) {
            sample *= 2;
        }
        return sample;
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
        return st == PlaybackState.STATE_PLAYING
                || st == PlaybackState.STATE_BUFFERING
                || st == PlaybackState.STATE_CONNECTING
                || st == PlaybackState.STATE_FAST_FORWARDING
                || st == PlaybackState.STATE_REWINDING
                || st == PlaybackState.STATE_SKIPPING_TO_NEXT
                || st == PlaybackState.STATE_SKIPPING_TO_PREVIOUS
                || st == PlaybackState.STATE_SKIPPING_TO_QUEUE_ITEM;
    }

    private static boolean isStateStrictlyPlaying(PlaybackState ps) {
        return ps != null && ps.getState() == PlaybackState.STATE_PLAYING;
    }

    private static long sanitizeDurationMs(long rawDurationMs) {
        if (rawDurationMs <= 0L || rawDurationMs > MAX_VALID_MEDIA_DURATION_MS) return 0L;
        return rawDurationMs;
    }

    private static MediaDescription findActiveQueueDescription(MediaController mc, PlaybackState ps) {
        if (mc == null || ps == null) return null;
        long activeId = ps.getActiveQueueItemId();
        if (activeId == MediaSession.QueueItem.UNKNOWN_ID) return null;
        try {
            List<MediaSession.QueueItem> q = mc.getQueue();
            if (q == null || q.isEmpty()) return null;
            for (int i = 0; i < q.size(); i++) {
                MediaSession.QueueItem item = q.get(i);
                if (item != null && item.getQueueId() == activeId) {
                    return item.getDescription();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String charSeqToStr(CharSequence cs) {
        return cs == null ? "" : cs.toString().trim();
    }

    private long computeLivePositionMs(PlaybackState ps, long duration, String trackKey) {
        if (ps == null) return 0L;
        long nowMono = SystemClock.elapsedRealtime();
        long lastUpdate = ps.getLastPositionUpdateTime();
        float speed = ps.getPlaybackSpeed();
        if (speed <= 0f) speed = 1f;
        boolean strictlyPlaying = (ps.getState() == PlaybackState.STATE_PLAYING);

        // 1. User Seek Grace Window: while streaming app buffers after seekTo(target) and hasn't emitted
        //    a fresh PlaybackState yet (lastUpdate < lastSeekElapsedMs), keep scrub bar locked accurately
        //    on user's target instead of snapping back to stale pre-seek position!
        if (lastSeekTargetMs >= 0L
                && trackKey != null && trackKey.equals(lastSeekTrackKey)
                && (nowMono - lastSeekElapsedMs) < SEEK_GRACE_WINDOW_MS) {
            if (lastUpdate <= 0L || lastUpdate < lastSeekElapsedMs) {
                long est = lastSeekTargetMs;
                if (strictlyPlaying) {
                    est += Math.round(Math.max(0L, nowMono - lastSeekElapsedMs) * speed);
                }
                if (duration > 0L) est = Math.min(est, duration);
                return Math.max(0L, est);
            } else {
                // App acknowledged seek with a fresh PlaybackState!
                lastSeekTargetMs = -1L;
            }
        }

        // 2. Stale-Previous-Track Guard: Spotify / YouTube Music / JOOX / Chrome often advance to Track 2
        //    via onMetadataChanged WITHOUT updating PlaybackState (leaving lastUpdate from Track 1 minutes ago!).
        //    Detect stale timestamp and extrapolate cleanly from Track 2's start instead of sticking at duration!
        if (currentTrackStartElapsedMs > 0L
                && trackKey != null && trackKey.equals(currentMediaTrackKey)
                && lastUpdate > 0L
                && lastUpdate < (currentTrackStartElapsedMs - 1_500L)) {
            long est = strictlyPlaying
                    ? Math.round(Math.max(0L, nowMono - currentTrackStartElapsedMs) * speed)
                    : 0L;
            if (duration > 0L) est = Math.min(est, duration);
            return Math.max(0L, est);
        }

        long rawPos = ps.getPosition();
        if (rawPos == PlaybackState.PLAYBACK_POSITION_UNKNOWN || rawPos < 0L) {
            long est = (strictlyPlaying && currentTrackStartElapsedMs > 0L)
                    ? Math.round(Math.max(0L, nowMono - currentTrackStartElapsedMs) * speed)
                    : 0L;
            if (duration > 0L) est = Math.min(est, duration);
            return Math.max(0L, est);
        }

        long pos = rawPos;
        if (strictlyPlaying && lastUpdate > 0L) {
            long elapsed = Math.max(0L, nowMono - lastUpdate);
            pos += Math.round(elapsed * speed);
        }
        if (duration > 0L) {
            pos = Math.min(pos, duration);
        }
        return Math.max(0L, pos);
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
                meta.getString(MediaMetadata.METADATA_KEY_WRITER),
                meta.getString(MediaMetadata.METADATA_KEY_COMPOSER));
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

    private void dispatchSystemMediaKey(int action) {
        if (audioManager == null) return;
        int keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
        if (action == NativeBridge.ACTION_MEDIA_PREV) keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
        else if (action == NativeBridge.ACTION_MEDIA_NEXT) keyCode = KeyEvent.KEYCODE_MEDIA_NEXT;
        long now = SystemClock.uptimeMillis();
        audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
        audioManager.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
    }

    private boolean sendPendingIntentSafe(PendingIntent pi, boolean allowActivityStart) {
        if (pi == null) return false;
        try {
            if (allowActivityStart && Build.VERSION.SDK_INT >= 34) {
                return Api34PendingIntentHelper.sendWithActivityStart(appCtx, pi);
            }
            pi.send();
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    public void mediaSeekTo(long positionMs) {
        long target = Math.max(0L, positionMs);
        if (displayedMediaSource == MEDIA_SRC_SESSION && activeMediaController != null) {
            try {
                lastSeekTrackKey = currentMediaTrackKey;
                lastSeekTargetMs = target;
                lastSeekElapsedMs = SystemClock.elapsedRealtime();

                MediaController.TransportControls tc = activeMediaController.getTransportControls();
                tc.seekTo(target);
                PlaybackState ps = activeMediaController.getPlaybackState();
                // If track/video had ended/stopped and user seeks back to replay, resume playback automatically
                if (ps != null && (ps.getState() == PlaybackState.STATE_STOPPED
                        || ps.getState() == PlaybackState.STATE_NONE)) {
                    tc.play();
                }
                // Immediate optimistic UI update + delayed syncs after streaming app settles seek buffer
                pushCurrentMediaState();
                mainHandler.postDelayed(this::pushCurrentMediaState, 650);
                mainHandler.postDelayed(this::pushCurrentMediaState, 1600);
                return;
            } catch (Throwable ignored) {}
        }
        // Fallback when only broadcast metadata exists
        bcPositionMs = target;
        bcUpdateElapsedMs = SystemClock.elapsedRealtime();
        pushCurrentMediaState();
    }

    private boolean controlActiveMediaController(
            MediaController mc,
            CarNotificationListener.MediaNotificationInfo notif,
            int action) {
        if (mc == null) return false;
        try {
            MediaController.TransportControls tc = mc.getTransportControls();
            PlaybackState ps = mc.getPlaybackState();
            MediaMetadata meta = mc.getMetadata();
            long actions = ps != null ? ps.getActions() : 0L;
            long dur = sanitizeDurationMs(meta != null ? meta.getLong(MediaMetadata.METADATA_KEY_DURATION) : 0L);
            long livePos = computeLivePositionMs(ps, dur, currentMediaTrackKey);

            if (action == NativeBridge.ACTION_MEDIA_PLAY_PAUSE) {
                boolean playing = isControllerEffectivelyPlaying(mc, notif, isSystemMediaAudioActive());
                if (playing) {
                    if (actions == 0L || (actions & PlaybackState.ACTION_PAUSE) != 0L) {
                        tc.pause();
                    } else if ((actions & PlaybackState.ACTION_PLAY_PAUSE) != 0L) {
                        long now = SystemClock.uptimeMillis();
                        mc.dispatchMediaButtonEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0));
                        mc.dispatchMediaButtonEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0));
                    } else if ((actions & PlaybackState.ACTION_STOP) != 0L) {
                        tc.stop();
                    } else if (notif != null && sendPendingIntentSafe(
                            notif.pauseIntent != null ? notif.pauseIntent : notif.playPauseIntent, false)) {
                        return true;
                    } else {
                        tc.pause();
                    }
                } else {
                    if (actions == 0L || (actions & PlaybackState.ACTION_PLAY) != 0L) {
                        tc.play();
                    } else if ((actions & PlaybackState.ACTION_PLAY_PAUSE) != 0L) {
                        long now = SystemClock.uptimeMillis();
                        mc.dispatchMediaButtonEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0));
                        mc.dispatchMediaButtonEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0));
                    } else if (notif != null && sendPendingIntentSafe(
                            notif.playIntent != null ? notif.playIntent : notif.playPauseIntent, false)) {
                        return true;
                    } else {
                        tc.play();
                    }
                }
                return true;
            }

            if (action == NativeBridge.ACTION_MEDIA_PREV) {
                if (actions != 0L && (actions & PlaybackState.ACTION_SKIP_TO_PREVIOUS) == 0L) {
                    if ((actions & PlaybackState.ACTION_REWIND) != 0L) {
                        tc.rewind();
                        return true;
                    }
                    if ((actions & PlaybackState.ACTION_SEEK_TO) != 0L && dur > 0L) {
                        tc.seekTo(Math.max(0L, livePos - 10_000L));
                        return true;
                    }
                    if (notif != null && sendPendingIntentSafe(notif.prevIntent, false)) {
                        return true;
                    }
                }
                tc.skipToPrevious();
                return true;
            }

            if (action == NativeBridge.ACTION_MEDIA_NEXT) {
                if (actions != 0L && (actions & PlaybackState.ACTION_SKIP_TO_NEXT) == 0L) {
                    if ((actions & PlaybackState.ACTION_FAST_FORWARD) != 0L) {
                        tc.fastForward();
                        return true;
                    }
                    if ((actions & PlaybackState.ACTION_SEEK_TO) != 0L && dur > 0L) {
                        tc.seekTo(Math.min(dur, livePos + 10_000L));
                        return true;
                    }
                    if (notif != null && sendPendingIntentSafe(notif.nextIntent, false)) {
                        return true;
                    }
                }
                tc.skipToNext();
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    public void mediaControl(int action) {
        if (action == NativeBridge.ACTION_MEDIA_PLAY_PAUSE) {
            callAudioRecovery.ensureAudioPathHealthyBeforePlay(phoneLinkFgFlag);
        }

        // 1. Displayed MediaSession (covers ALL active & recently-paused music & video apps:
        //    YouTube, ReVanced, SmartTube, NewPipe, Chrome, Brave, Firefox, VLC, MX Player,
        //    Netflix, Bilibili, Twitch, TikTok, Spotify, Apple Music, JOOX, Poweramp, etc.)
        if (displayedMediaSource == MEDIA_SRC_SESSION && activeMediaController != null) {
            if (controlActiveMediaController(activeMediaController, activeMediaNotification, action)) {
                mainHandler.postDelayed(this::pushCurrentMediaState, 320);
                return;
            }
        }

        // 2. Notification-only background video / music player (PendingIntent action buttons!)
        if (displayedMediaSource == MEDIA_SRC_NOTIFICATION && activeMediaNotification != null) {
            PendingIntent target = null;
            if (action == NativeBridge.ACTION_MEDIA_PLAY_PAUSE) {
                target = displayedMediaPlaying
                        ? (activeMediaNotification.pauseIntent != null
                                ? activeMediaNotification.pauseIntent : activeMediaNotification.playPauseIntent)
                        : (activeMediaNotification.playIntent != null
                                ? activeMediaNotification.playIntent : activeMediaNotification.playPauseIntent);
            } else if (action == NativeBridge.ACTION_MEDIA_PREV) {
                target = activeMediaNotification.prevIntent;
            } else if (action == NativeBridge.ACTION_MEDIA_NEXT) {
                target = activeMediaNotification.nextIntent;
            }
            if (sendPendingIntentSafe(target, false)) {
                mainHandler.postDelayed(this::refreshMediaController, 320);
                return;
            }
            dispatchSystemMediaKey(action);
            mainHandler.postDelayed(this::refreshMediaController, 320);
            return;
        }

        // 3. Native Car Stereo Bluetooth Audio (when BT Audio is the displayed source OR idle with BT ready)
        boolean btAvailable = carStereoBridge.isBtAudioAvailable();
        if (displayedMediaSource == MEDIA_SRC_BT_AUDIO
                || (displayedMediaSource == MEDIA_SRC_NONE && btAvailable)) {
            if (carStereoBridge.controlBluetoothAudio(action)) {
                return;
            }
            dispatchSystemMediaKey(action);
            mainHandler.postDelayed(this::refreshMediaController, 300);
            return;
        }

        // 4. Active Broadcast / Raw background audio/video stream (dispatch universal Android media keys
        //    so background video/browser/radio players receive control without BT Audio hijacking!)
        if (displayedMediaSource == MEDIA_SRC_BROADCAST || displayedMediaSource == MEDIA_SRC_RAW_AUDIO) {
            dispatchSystemMediaKey(action);
            mainHandler.postDelayed(this::refreshMediaController, 300);
            return;
        }

        // 5. Idle fallback: paused controller (if any), then OEM + universal Android media key dispatch;
        //    if completely idle on Play, open dedicated standalone BT Music app on Car Stereo.
        if (activeMediaController != null
                && controlActiveMediaController(activeMediaController, activeMediaNotification, action)) {
            mainHandler.postDelayed(this::pushCurrentMediaState, 320);
            return;
        }

        carStereoBridge.sendOemMediaControl(action);
        dispatchSystemMediaKey(action);

        if (action == NativeBridge.ACTION_MEDIA_PLAY_PAUSE && !isSystemMediaAudioActive()) {
            String btMusicPkg = carStereoBridge.getActiveBtMusicPackage();
            String btPhonePkg = carStereoBridge.getActiveBtPhonePackage();
            // ONLY auto-launch a dedicated standalone BT Music APK on idle Play press;
            // NEVER launch a unified BT Phone/Dialer or blacklisted 3D Car/Assistant app!
            if (btMusicPkg != null && !btMusicPkg.isEmpty()
                    && !btMusicPkg.equals(btPhonePkg)
                    && !isBlacklistedNonBtApp(btMusicPkg, getAppLabel(btMusicPkg))) {
                String lp = btMusicPkg.toLowerCase(Locale.US);
                if (lp.contains("btmusic") || lp.contains("bt.music") || lp.contains("bt_music")
                        || lp.contains("btaudio") || lp.contains("bt_audio") || lp.contains("btav")
                        || lp.contains("bluetoothmusic") || lp.contains("a2dp")) {
                    launchPackage(btMusicPkg);
                }
            }
        }

        mainHandler.postDelayed(this::refreshMediaController, 300);
    }

    public void openMediaApp(String pkg) {
        clearAccWakeGuard();
        String targetPkg = safeStr(pkg);

        // 1. Prefer MediaController.getSessionActivity() to jump straight back to the exact playing
        //    video / Chrome tab / podcast / player screen (supports Android 14+ BAL opt-in!).
        if (activeMediaController != null) {
            String mcPkg = safeStr(activeMediaController.getPackageName());
            if (targetPkg.isEmpty() || targetPkg.equals(mcPkg)) {
                try {
                    if (sendPendingIntentSafe(activeMediaController.getSessionActivity(), true)) {
                        return;
                    }
                } catch (Throwable ignored) {}
            }
        }

        // 2. Prefer active Notification.contentIntent (opens exact background video / browser tab)
        if (activeMediaNotification != null && activeMediaNotification.contentIntent != null
                && (targetPkg.isEmpty() || targetPkg.equals(activeMediaNotification.packageName))) {
            if (sendPendingIntentSafe(activeMediaNotification.contentIntent, true)) {
                return;
            }
        }
        if (!targetPkg.isEmpty()) {
            CarNotificationListener.MediaNotificationInfo ni =
                    CarNotificationListener.findMediaNotificationForPackage(appCtx, targetPkg);
            if (ni != null && sendPendingIntentSafe(ni.contentIntent, true)) {
                return;
            }
        }

        // 3. Direct package launch
        if (!targetPkg.isEmpty() && launchPackage(targetPkg)) return;
        if (activeMediaController != null) {
            String activePkg = safeStr(activeMediaController.getPackageName());
            if (!activePkg.isEmpty() && launchPackage(activePkg)) return;
        }
        String btMusicPkg = carStereoBridge.getActiveBtMusicPackage();
        if (carStereoBridge.isBtAudioAvailable() && btMusicPkg != null && !btMusicPkg.isEmpty()
                && launchPackage(btMusicPkg)) {
            return;
        }
        if (targetPkg.isEmpty() && !isNotificationAccessEnabled()) {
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

    /** Isolated API 26+ AudioPlaybackCallback helper (never class-loaded on Android 7.1 / API 25). */
    private static final class Api26MediaPlaybackHelper {
        interface Consumer {
            void onMediaAudioActiveChanged(boolean active);
        }

        static Object register(AudioManager am, Handler handler, final Consumer consumer) {
            if (Build.VERSION.SDK_INT < 26 || am == null) return null;
            AudioManager.AudioPlaybackCallback cb = new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    consumer.onMediaAudioActiveChanged(hasActiveMediaOrVideoStream(configs));
                }
            };
            am.registerAudioPlaybackCallback(cb, handler);
            try {
                consumer.onMediaAudioActiveChanged(hasActiveMediaOrVideoStream(am.getActivePlaybackConfigurations()));
            } catch (Throwable ignored) {}
            return cb;
        }

        static void unregister(AudioManager am, Object token) {
            if (Build.VERSION.SDK_INT < 26 || am == null || !(token instanceof AudioManager.AudioPlaybackCallback)) {
                return;
            }
            am.unregisterAudioPlaybackCallback((AudioManager.AudioPlaybackCallback) token);
        }

        private static boolean hasActiveMediaOrVideoStream(List<AudioPlaybackConfiguration> configs) {
            if (configs == null || configs.isEmpty()) return false;
            for (int i = 0; i < configs.size(); i++) {
                AudioPlaybackConfiguration cfg = configs.get(i);
                if (cfg == null) continue;
                AudioAttributes attr = cfg.getAudioAttributes();
                if (attr == null) continue;
                int usage = attr.getUsage();
                if (usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                        || usage == AudioAttributes.USAGE_VOICE_COMMUNICATION_SIGNALLING
                        || usage == AudioAttributes.USAGE_NOTIFICATION
                        || usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE
                        || usage == AudioAttributes.USAGE_NOTIFICATION_EVENT
                        || usage == AudioAttributes.USAGE_ALARM
                        || usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE
                        || usage == AudioAttributes.USAGE_ASSISTANCE_SONIFICATION) {
                    continue;
                }
                int content = attr.getContentType();
                if (usage == AudioAttributes.USAGE_MEDIA
                        || usage == AudioAttributes.USAGE_GAME
                        || usage == AudioAttributes.USAGE_UNKNOWN
                        || content == AudioAttributes.CONTENT_TYPE_MUSIC
                        || content == AudioAttributes.CONTENT_TYPE_MOVIE
                        || content == AudioAttributes.CONTENT_TYPE_SPEECH) {
                    return true;
                }
            }
            return false;
        }
    }

    /** Isolated API 34+ PendingIntent BAL helper (never class-loaded on Android 7.1-13). */
    private static final class Api34PendingIntentHelper {
        static boolean sendWithActivityStart(Context ctx, PendingIntent pi) {
            if (Build.VERSION.SDK_INT < 34 || pi == null) return false;
            try {
                ActivityOptions opts = ActivityOptions.makeBasic();
                opts.setPendingIntentBackgroundActivityStartMode(
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED);
                pi.send(ctx, 0, null, null, null, null, opts.toBundle());
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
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
        boolean hasExactBat = Boolean.TRUE.equals(btBatteryExactByAddr.get(addr));
        Long batMs = btBatteryUpdatedMsByAddr.get(addr);
        boolean freshExactBat = hasExactBat && batMs != null && (now - batMs) < 15_000L;
        boolean hasSig = btHfpSignalByAddr.containsKey(addr) || btRssiSignalByAddr.containsKey(addr);
        if (freshExactBat && hasSig && addr.equals(lastGattProbeAddr) && (now - lastGattProbeMs) < 20_000L) {
            return;
        }
        if (addr.equals(lastGattProbeAddr) && (now - lastGattProbeMs) < 15_000L) {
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
                                    recordBtBattery(addr, pct, true);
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
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (hasPerm && adapter != null) {
                    initBluetoothProfiles();
                }

                boolean adapterEnabled = false;
                try {
                    adapterEnabled = (adapter != null && adapter.isEnabled());
                } catch (Throwable ignored) {}

                boolean enabled = carBt.connected
                        || adapterEnabled
                        || !carStereoBridge.getActiveBtPhonePackage().isEmpty();
                boolean connected = carBt.connected;
                String devName = safeStr(carBt.deviceName);
                String devAddr = CarStereoBridge.normalizeMac(carBt.deviceAddress);
                BluetoothDevice connectedDev = carBt.device;
                int batPct = carBt.batteryPct;
                int sigBars = carBt.signalBars;

                // 1.5 Direct Android AudioManager BT route check (A2DP / SCO / BLE Audio — API 23+,
                //     requires ZERO Bluetooth runtime permission and works even on Android 12-14 before
                //     BLUETOOTH_CONNECT is granted or when OEM UART BT bypasses BluetoothAdapter!)
                if (audioManager != null && (!connected || CarStereoBridge.isPlaceholderBtName(devName) || devAddr.isEmpty())) {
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

                if (hasPerm && adapter != null && adapterEnabled) {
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
                boolean batIsFreshExact1Pct = false;
                if (!lookupAddr.isEmpty()) {
                    Integer cachedBat = btBatteryByAddr.get(lookupAddr);
                    boolean cachedExact = Boolean.TRUE.equals(btBatteryExactByAddr.get(lookupAddr));
                    Long cachedMs = btBatteryUpdatedMsByAddr.get(lookupAddr);
                    boolean cachedFresh = (cachedMs != null && (nowMono - cachedMs) < 120_000L);
                    if (cachedBat != null && (batPct < 0 || (cachedExact && cachedFresh))) {
                        batPct = cachedBat;
                        batIsFreshExact1Pct = cachedExact && (cachedMs != null && (nowMono - cachedMs) < 20_000L);
                    }
                    if (sigBars < 0) {
                        Integer hfpSig = btHfpSignalByAddr.get(lookupAddr);
                        Integer rssiSig = btRssiSignalByAddr.get(lookupAddr);
                        if (hfpSig != null) sigBars = hfpSig;
                        else if (rssiSig != null) sigBars = rssiSig;
                    }
                }
                if (!batIsFreshExact1Pct && connectedDev != null) {
                    int hiddenBat = CarStereoBridge.readHiddenDeviceBatteryLevel(connectedDev);
                    if (hiddenBat >= 0) batPct = hiddenBat;
                }
                PhoneBridgeReceiver.Snapshot brSnap = carStereoBridge.getPhoneBridgeSnapshot();
                if (brSnap.fresh) {
                    if (brSnap.batteryPct >= 0) {
                        batPct = brSnap.batteryPct;
                        batIsFreshExact1Pct = true;
                    }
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
                if (enabled && connectedDev != null && (!batIsFreshExact1Pct || sigBars < 0)) {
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
        if (localTelemetry != null) {
            localTelemetry.refreshBatteryNow();
        }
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
            if (connected && weatherSyncAllowed && !displayBlackout && isDeviceScreenInteractive()) {
                long elapsed = System.currentTimeMillis() - lastWeatherFetchMs;
                if (!weatherSyncedOnce || lastWeatherFetchMs == 0L || elapsed >= 120_000L) {
                    refreshWeatherAsync(!weatherSyncedOnce, false);
                }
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
            f.addAction("com.ts.MainUI.ACC_OFF");
            f.addAction("com.ts.MainUI.ACC_ON");
            f.addAction("com.autochips.acc.off");
            f.addAction("com.autochips.acc.on");
            f.addAction("com.android.ecar.recv.action.ACC_OFF");
            f.addAction("com.android.ecar.recv.action.ACC_ON");
            // Jancar (JCRK01 / JCAC / AC8227L / AC8257) ACC & wake broadcasts
            f.addAction(CarBootWakeReceiver.ACTION_JANCAR_ACC);
            f.addAction(CarBootWakeReceiver.ACTION_JANCAR_WAKE);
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
        mainHandler.removeCallbacks(artRetryRunnable);
        mainHandler.removeCallbacks(liveTelemetryTicker);
        mainHandler.removeCallbacks(gpsSpeedZeroWatchdogRunnable);
        mainHandler.removeCallbacks(otaAutoCheckRunnable);
        carStereoBridge.onLauncherPause();
        if (EditionConfig.IS_CAR_STEREO) {
            BtAudioKeepAliveService.onExternalAccOrScreenOff();
        }
        stopWeatherSync();
        pauseLocationUpdates();
        mainHandler.post(() -> listener.onPowerStateChanged(false));
    }

    private void onPowerOrScreenOn() {
        displayBlackout = false;
        weatherSyncAllowed = true;
        carStereoBridge.onLauncherResume();
        if (EditionConfig.IS_CAR_STEREO) {
            BtAudioKeepAliveService.onExternalAccOrScreenOn(appCtx);
        }
        startLocationUpdates();
        // Realtime weather sync on ignition/screen wake (15s anti-bounce) + schedule every 5 min
        long elapsed = System.currentTimeMillis() - lastWeatherFetchMs;
        if (lastWeatherFetchMs == 0L || elapsed >= WEATHER_WAKE_DEBOUNCE_MS) {
            refreshWeatherAsync(true, false);
        }
        scheduleNextWeatherSync();
        scheduleLiveTelemetryTicker();
        if (isResumed) {
            refreshMediaController();
            refreshBluetoothAsync();
            refreshWifiAsync();
            scheduleOtaAutoCheck(1_500L);
            mainHandler.post(() -> listener.onPowerStateChanged(true));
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
        mainHandler.removeCallbacks(gpsSpeedZeroWatchdogRunnable);
        smoothedGpsSpeedKmh = 0f;
        gpsLowDisplacementStreak = 0;
        prevGpsSpeedFixMs = 0L;
        try {
            if (locationManager != null) {
                locationManager.removeUpdates(gpsLocationListener);
                locationManager.removeUpdates(networkLocationListener);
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
            // CRITICAL: minDistance MUST be 0f for GPS_PROVIDER so stopped vehicles still receive
            // 0 km/h fixes instead of freezing on the last moving fix (e.g. 5 km/h)!
            if (fine && locationManager.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                locationManager.removeUpdates(gpsLocationListener);
                locationManager.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER, 500L, 0f, gpsLocationListener, Looper.getMainLooper());
            }
            locationManager.removeUpdates(networkLocationListener);
            if (locationManager.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) {
                locationManager.requestLocationUpdates(
                        LocationManager.NETWORK_PROVIDER, 20_000L, 100f, networkLocationListener, Looper.getMainLooper());
            }
            if (fine && locationManager.isProviderEnabled(LocationManager.PASSIVE_PROVIDER)) {
                locationManager.requestLocationUpdates(
                        LocationManager.PASSIVE_PROVIDER, 15_000L, 100f, networkLocationListener, Looper.getMainLooper());
            }
            // Seed weather lat/lon from last known location ONLY (NEVER feed stale cached speed to speedometer!)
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
                lastLat = bestLast.getLatitude();
                lastLon = bestLast.getLongitude();
                hasGpsCoords = true;
                maybeRefreshRealtimeWeatherFromLocation();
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
                    lastWeatherLat = lat;
                    lastWeatherLon = lon;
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
