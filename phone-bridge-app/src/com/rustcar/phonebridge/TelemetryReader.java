package com.rustcar.phonebridge;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.database.Cursor;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.telephony.PhoneStateListener;
import android.telephony.ServiceState;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.concurrent.Executor;

/**
 * Reads genuine Android phone telemetry across Android 7.1 (API 25) -> Android 16 (API 36),
 * including Dual-SIM active data/voice SIM selection and MagicOS/OEM screen-off signal polling.
 */
public final class TelemetryReader {

    public interface Listener {
        void onTelemetryChanged();
    }

    private final Context appCtx;
    private final Listener listener;
    private final BatteryManager batteryManager;
    private TelephonyManager activeTm;

    private volatile int batteryPct = -1;
    private volatile boolean charging = false;
    private volatile int rawSignalLevel = -1;
    private volatile boolean serviceInService = true;
    private volatile String deviceName = "";
    private volatile String latestCallDisplay = "";
    private volatile String latestCallDate = "";
    private volatile int latestCallType = 0;

    private boolean batteryReceiverRegistered = false;
    private boolean callLogObserverRegistered = false;
    private Object api31Helper; // Api31TelephonyHelper on API 31+, kept as Object for API 25-30 safety
    private int telephonyRegMode = 0; // 0 = none, 1 = signal-only, 2 = full signal+service
    private Executor lastTelephonyExec;
    @SuppressWarnings("deprecation")
    private PhoneStateListener legacyPhoneListener;

    private final ContentObserver callLogObserver = new ContentObserver(new Handler(Looper.getMainLooper())) {
        @Override
        public void onChange(boolean selfChange) {
            Executor ex = lastTelephonyExec;
            if (ex != null) {
                ex.execute(() -> {
                    if (refreshLatestCallNow()) {
                        listener.onTelemetryChanged();
                    }
                });
            }
        }
    };

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (parseBatteryIntent(intent)) {
                listener.onTelemetryChanged();
            }
        }
    };

    public TelemetryReader(Context context, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.listener = listener;
        this.batteryManager = (BatteryManager) this.appCtx.getSystemService(Context.BATTERY_SERVICE);
        this.deviceName = resolvePhoneName();
    }

    public void start(Executor telephonyExecutor) {
        deviceName = resolvePhoneName();
        registerBatteryReceiver();
        refreshBatteryNow();
        registerTelephony(telephonyExecutor);
        pollSignalNow();
        registerCallLogObserverIfPermitted();
        refreshLatestCallNow();
    }

    public void stop() {
        unregisterBatteryReceiver();
        unregisterTelephony();
        unregisterCallLogObserver();
    }

    public int getBatteryPct() {
        return batteryPct;
    }

    public boolean isCharging() {
        return charging;
    }

    public int getSignalBars() {
        if (!serviceInService) return 0;
        return rawSignalLevel;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public String getLatestCallDisplay() {
        return latestCallDisplay;
    }

    public String getLatestCallDate() {
        return latestCallDate;
    }

    public int getLatestCallType() {
        return latestCallType;
    }

    /** Fast zero-SQLite refresh for active car keepalives (battery + cellular signal only). */
    public void refreshLightweightNow() {
        if (!BridgeProtocol.isValidDeviceName(deviceName)) {
            deviceName = resolvePhoneName();
        }
        refreshBatteryNow();
        pollSignalNow();
    }

    public void refreshAllNow() {
        deviceName = resolvePhoneName();
        refreshBatteryNow();
        if (telephonyRegMode < 2 && lastTelephonyExec != null
                && appCtx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            registerTelephony(lastTelephonyExec);
        }
        pollSignalNow();
        if (!callLogObserverRegistered) {
            registerCallLogObserverIfPermitted();
        }
        refreshLatestCallNow();
    }

    private void registerCallLogObserverIfPermitted() {
        if (callLogObserverRegistered) return;
        if (appCtx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            appCtx.getContentResolver().registerContentObserver(CallLog.Calls.CONTENT_URI, true, callLogObserver);
            callLogObserverRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterCallLogObserver() {
        if (!callLogObserverRegistered) return;
        try {
            appCtx.getContentResolver().unregisterContentObserver(callLogObserver);
        } catch (Throwable ignored) {}
        callLogObserverRegistered = false;
    }

    @SuppressLint("MissingPermission")
    public boolean refreshLatestCallNow() {
        if (appCtx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        String foundDisp = "";
        String foundDate = "";
        int foundType = 0;
        Cursor c = null;
        try {
            // Strictly ONLY the most recent RECEIVED (answered) or OUTGOING (dialed) call!
            String selection = CallLog.Calls.TYPE + " IN ("
                    + CallLog.Calls.INCOMING_TYPE + "," + CallLog.Calls.OUTGOING_TYPE + ")";
            c = appCtx.getContentResolver().query(
                    CallLog.Calls.CONTENT_URI,
                    new String[]{
                            CallLog.Calls.CACHED_NAME,
                            CallLog.Calls.NUMBER,
                            CallLog.Calls.DATE,
                            CallLog.Calls.TYPE
                    },
                    selection,
                    null,
                    CallLog.Calls.DATE + " DESC");
            if (c != null) {
                int scanned = 0;
                while (scanned < 20 && c.moveToNext()) {
                    scanned++;
                    String cachedName = c.getString(0);
                    String num = c.getString(1);
                    long dateMs = c.getLong(2);
                    int rawType = c.getInt(3);

                    String name = (cachedName != null) ? BridgeProtocol.sanitizeDeviceName(cachedName) : "";
                    String cleanNum = (num != null) ? BridgeProtocol.sanitizeDeviceName(num) : "";
                    if (!BridgeProtocol.isValidCallDisplay(name) && !cleanNum.isEmpty()) {
                        name = lookupSavedContactName(cleanNum);
                    }
                    String cand = BridgeProtocol.isValidCallDisplay(name) ? name : cleanNum;
                    if (BridgeProtocol.isValidCallDisplay(cand)) {
                        foundDisp = cand;
                        foundDate = (dateMs > 0L)
                                ? new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(new Date(dateMs))
                                : "";
                        foundType = (rawType == CallLog.Calls.OUTGOING_TYPE) ? 2 : 1;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }

        boolean changed = !foundDisp.equals(latestCallDisplay)
                || !foundDate.equals(latestCallDate)
                || foundType != latestCallType;
        latestCallDisplay = foundDisp;
        latestCallDate = foundDate;
        latestCallType = foundType;
        return changed;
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
                    null,
                    null,
                    null);
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null && !n.trim().isEmpty()) {
                    return BridgeProtocol.sanitizeDeviceName(n);
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.close();
        }
        return "";
    }

    private void registerBatteryReceiver() {
        if (batteryReceiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
            f.addAction(Intent.ACTION_POWER_CONNECTED);
            f.addAction(Intent.ACTION_POWER_DISCONNECTED);
            Intent sticky = appCtx.registerReceiver(batteryReceiver, f);
            batteryReceiverRegistered = true;
            if (sticky != null) {
                parseBatteryIntent(sticky);
            }
        } catch (Throwable ignored) {}
    }

    private void unregisterBatteryReceiver() {
        if (!batteryReceiverRegistered) return;
        try {
            appCtx.unregisterReceiver(batteryReceiver);
        } catch (Throwable ignored) {}
        batteryReceiverRegistered = false;
    }

    private void refreshBatteryNow() {
        if (batteryManager != null) {
            try {
                int cap = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (cap >= 0 && cap <= 100) {
                    batteryPct = cap;
                }
            } catch (Throwable ignored) {}
        }
        try {
            Intent sticky = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) {
                parseBatteryIntent(sticky);
            }
        } catch (Throwable ignored) {}
    }

    private boolean parseBatteryIntent(Intent intent) {
        if (intent == null) return false;
        int pct = batteryPct;
        if (batteryManager != null) {
            try {
                int cap = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (cap >= 0 && cap <= 100) {
                    pct = cap;
                }
            } catch (Throwable ignored) {}
        }
        if (pct < 0 || Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
            int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            if (level >= 0 && scale > 0 && pct < 0) {
                pct = Math.max(0, Math.min(100, (level * 100) / scale));
            }
        }
        int status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1);
        boolean chg = charging;
        if (status >= 0) {
            chg = (status == BatteryManager.BATTERY_STATUS_CHARGING
                    || status == BatteryManager.BATTERY_STATUS_FULL);
        } else if (Intent.ACTION_POWER_CONNECTED.equals(intent.getAction())) {
            chg = true;
        } else if (Intent.ACTION_POWER_DISCONNECTED.equals(intent.getAction())) {
            chg = false;
        }

        boolean changed = (pct != batteryPct) || (chg != charging);
        batteryPct = pct;
        charging = chg;
        return changed;
    }

    private TelephonyManager resolveActiveTelephonyManager() {
        TelephonyManager base = (TelephonyManager) appCtx.getSystemService(Context.TELEPHONY_SERVICE);
        if (base == null) return null;
        if (Build.VERSION.SDK_INT >= 24) {
            try {
                int subId = SubscriptionManager.getDefaultDataSubscriptionId();
                if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    subId = SubscriptionManager.getDefaultVoiceSubscriptionId();
                }
                if (subId != SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    TelephonyManager subTm = base.createForSubscriptionId(subId);
                    if (subTm != null) return subTm;
                }
            } catch (Throwable ignored) {}
        }
        return base;
    }

    @SuppressWarnings("deprecation")
    private void registerTelephony(Executor exec) {
        unregisterTelephony();
        lastTelephonyExec = exec;
        activeTm = resolveActiveTelephonyManager();
        if (activeTm == null) return;

        if (Build.VERSION.SDK_INT >= 31) {
            Api31TelephonyHelper helper = new Api31TelephonyHelper();
            int mode = helper.register(activeTm, exec, new Api31TelephonyHelper.Callback() {
                @Override
                public void onSignalLevel(int level0to4) {
                    if (level0to4 != rawSignalLevel) {
                        rawSignalLevel = level0to4;
                        listener.onTelemetryChanged();
                    }
                }

                @Override
                public void onServiceInService(boolean inService) {
                    if (inService != serviceInService) {
                        serviceInService = inService;
                        listener.onTelemetryChanged();
                    }
                }
            });
            if (mode > Api31TelephonyHelper.MODE_NONE) {
                api31Helper = helper;
                telephonyRegMode = mode;
                return;
            }
        }

        // Android 7.1–11 (API 25–30) or fallback if API 31 callback was rejected
        PhoneStateListener psl = new PhoneStateListener() {
            @Override
            public void onSignalStrengthsChanged(SignalStrength signalStrength) {
                if (signalStrength != null) {
                    int lvl = Math.max(0, Math.min(4, signalStrength.getLevel()));
                    if (lvl != rawSignalLevel) {
                        rawSignalLevel = lvl;
                        listener.onTelemetryChanged();
                    }
                }
            }

            @Override
            public void onServiceStateChanged(ServiceState serviceState) {
                if (serviceState != null) {
                    boolean inSvc = (serviceState.getState() == ServiceState.STATE_IN_SERVICE);
                    if (inSvc != serviceInService) {
                        serviceInService = inSvc;
                        listener.onTelemetryChanged();
                    }
                }
            }
        };
        try {
            activeTm.listen(psl, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS | PhoneStateListener.LISTEN_SERVICE_STATE);
            legacyPhoneListener = psl;
            telephonyRegMode = 2;
            return;
        } catch (Throwable ignored) {}
        try {
            activeTm.listen(psl, PhoneStateListener.LISTEN_SIGNAL_STRENGTHS);
            legacyPhoneListener = psl;
            telephonyRegMode = 1;
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private void unregisterTelephony() {
        telephonyRegMode = 0;
        if (api31Helper != null && Build.VERSION.SDK_INT >= 31) {
            try { ((Api31TelephonyHelper) api31Helper).unregister(); } catch (Throwable ignored) {}
            api31Helper = null;
        }
        if (activeTm != null && legacyPhoneListener != null) {
            try { activeTm.listen(legacyPhoneListener, PhoneStateListener.LISTEN_NONE); } catch (Throwable ignored) {}
            legacyPhoneListener = null;
        }
    }

    @SuppressLint("MissingPermission")
    public void pollSignalNow() {
        TelephonyManager tm = resolveActiveTelephonyManager();
        if (tm == null) return;
        activeTm = tm;

        // Check Airplane Mode / SIM absent cleanly
        try {
            int airplane = Settings.Global.getInt(appCtx.getContentResolver(), Settings.Global.AIRPLANE_MODE_ON, 0);
            if (airplane == 1) {
                serviceInService = false;
                rawSignalLevel = 0;
                return;
            }
            int simState = tm.getSimState();
            if (simState == TelephonyManager.SIM_STATE_ABSENT) {
                serviceInService = false;
                rawSignalLevel = 0;
                return;
            }
        } catch (Throwable ignored) {}

        if (Build.VERSION.SDK_INT >= 28) {
            try {
                SignalStrength ss = tm.getSignalStrength();
                if (ss != null) {
                    int lvl = Math.max(0, Math.min(4, ss.getLevel()));
                    rawSignalLevel = lvl;
                    serviceInService = true;
                }
            } catch (Throwable ignored) {}
        }

        if (Build.VERSION.SDK_INT >= 26
                && appCtx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            try {
                ServiceState st = tm.getServiceState();
                if (st != null) {
                    serviceInService = (st.getState() == ServiceState.STATE_IN_SERVICE);
                }
            } catch (Throwable ignored) {}
        }
    }

    @SuppressLint("MissingPermission")
    private String resolvePhoneName() {
        // 1. User's actual Bluetooth adapter name (when BLUETOOTH_CONNECT is granted)
        try {
            boolean hasBt = Build.VERSION.SDK_INT < 31
                    || appCtx.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
            if (hasBt) {
                BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
                if (adapter != null) {
                    String btName = adapter.getName();
                    if (BridgeProtocol.isValidDeviceName(btName)) {
                        return BridgeProtocol.sanitizeDeviceName(btName);
                    }
                }
            }
        } catch (Throwable ignored) {}

        // 2. HONOR / Huawei MagicOS official Device Name ("unified_device_name") + standard Android settings
        String[] globalKeys = {"unified_device_name", "device_name"};
        for (String key : globalKeys) {
            try {
                String n = Settings.Global.getString(appCtx.getContentResolver(), key);
                if (BridgeProtocol.isValidDeviceName(n)) {
                    return BridgeProtocol.sanitizeDeviceName(n);
                }
            } catch (Throwable ignored) {}
        }
        try {
            String n = Settings.Secure.getString(appCtx.getContentResolver(), "bluetooth_name");
            if (BridgeProtocol.isValidDeviceName(n)) {
                return BridgeProtocol.sanitizeDeviceName(n);
            }
        } catch (Throwable ignored) {}

        // 3. OEM marketing name system property (e.g. "HONOR 600 Lite")
        String[] propKeys = {"ro.config.marketing_name", "persist.sys.device_name", "ro.product.marketname"};
        for (String pk : propKeys) {
            String v = readSystemProp(pk);
            if (BridgeProtocol.isValidDeviceName(v)) {
                return BridgeProtocol.sanitizeDeviceName(v);
            }
        }

        // 4. Guaranteed non-empty Manufacturer + Model fallback
        String model = (Build.MODEL != null && !Build.MODEL.trim().isEmpty()) ? Build.MODEL.trim() : "Android Phone";
        if (Build.MANUFACTURER != null && !Build.MANUFACTURER.trim().isEmpty()) {
            String mfg = Build.MANUFACTURER.trim();
            if (!model.toLowerCase(Locale.US).startsWith(mfg.toLowerCase(Locale.US))) {
                return BridgeProtocol.sanitizeDeviceName(mfg + " " + model);
            }
        }
        return BridgeProtocol.sanitizeDeviceName(model);
    }

    private static String readSystemProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object val = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return val != null ? val.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
