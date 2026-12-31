package com.rustcar.launcher;

import android.Manifest;
import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.os.BatteryManager;
import android.os.Build;
import android.provider.Settings;
import android.telephony.PhoneStateListener;
import android.telephony.ServiceState;
import android.telephony.SignalStrength;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;

import java.util.concurrent.Executor;

/**
 * Reads live Battery % and Dual-SIM 4G/5G Cellular Signal bars directly from the host
 * Android phone or tablet (Android 7.1 API 25 -> Android 16 API 36).
 * Used exclusively by DriveOS Standard Android Edition.
 */
public final class LocalDeviceTelemetry {

    public interface Listener {
        void onLocalTelemetryChanged();
    }

    private final Context appCtx;
    private final Listener listener;
    private final BatteryManager batteryManager;
    private TelephonyManager activeTm;

    private volatile int batteryPct = -1;
    private volatile int rawSignalLevel = -1;
    private volatile boolean serviceInService = true;

    private boolean batteryReceiverRegistered = false;
    private Object api31Helper; // Api31DeviceTelephonyHelper on API 31+
    private int telephonyRegMode = 0;
    private Executor lastExec;
    @SuppressWarnings("deprecation")
    private PhoneStateListener legacyPhoneListener;

    private final BroadcastReceiver batteryReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            boolean changed;
            if (intent != null && Intent.ACTION_BATTERY_CHANGED.equals(intent.getAction())) {
                changed = parseBatteryIntent(intent);
            } else {
                changed = refreshBatteryNow();
            }
            if (changed && listener != null) {
                listener.onLocalTelemetryChanged();
            }
        }
    };

    public LocalDeviceTelemetry(Context context, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.listener = listener;
        this.batteryManager = (BatteryManager) this.appCtx.getSystemService(Context.BATTERY_SERVICE);
    }

    public void start(Executor telephonyExecutor) {
        registerBatteryReceiver();
        refreshBatteryNow();
        registerTelephony(telephonyExecutor);
        pollSignalNow();
    }

    public boolean refreshNow() {
        boolean batChanged = refreshBatteryNow();
        if (telephonyRegMode < 2 && lastExec != null
                && appCtx.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) == PackageManager.PERMISSION_GRANTED) {
            registerTelephony(lastExec);
        }
        int prevSig = getSignalBars();
        pollSignalNow();
        return batChanged || (getSignalBars() != prevSig);
    }

    public void stop() {
        unregisterBatteryReceiver();
        unregisterTelephony();
    }

    public int getBatteryPct() {
        return batteryPct;
    }

    public int getSignalBars() {
        if (!serviceInService) return 0;
        return rawSignalLevel;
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

    /**
     * Reads exact live integer battery percentage matching Android SystemUI status bar.
     * Prefers BatteryManager.BATTERY_PROPERTY_CAPACITY (real-time fuel-gauge %) with sticky fallback.
     */
    public boolean refreshBatteryNow() {
        int prev = batteryPct;
        int liveCap = -1;
        if (batteryManager != null) {
            try {
                int cap = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (cap >= 0 && cap <= 100) {
                    liveCap = cap;
                }
            } catch (Throwable ignored) {}
        }
        if (liveCap >= 0) {
            batteryPct = liveCap;
            return batteryPct != prev;
        }
        try {
            Intent sticky = appCtx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (sticky != null) {
                return parseBatteryIntent(sticky);
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private boolean parseBatteryIntent(Intent intent) {
        if (intent == null) return false;
        int prev = batteryPct;
        // Prefer exact fuel-gauge integer capacity when present so percentage matches status bar 1:1
        if (batteryManager != null) {
            try {
                int cap = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (cap >= 0 && cap <= 100) {
                    batteryPct = cap;
                    return batteryPct != prev;
                }
            } catch (Throwable ignored) {}
        }
        int level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
        int scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
        if (level >= 0 && scale > 0) {
            int pct = Math.max(0, Math.min(100, (level * 100) / scale));
            batteryPct = pct;
            return batteryPct != prev;
        }
        return false;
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
        lastExec = exec;
        activeTm = resolveActiveTelephonyManager();
        if (activeTm == null) return;

        if (Build.VERSION.SDK_INT >= 31) {
            Api31DeviceTelephonyHelper helper = new Api31DeviceTelephonyHelper();
            int mode = helper.register(activeTm, exec, new Api31DeviceTelephonyHelper.Callback() {
                @Override
                public void onSignalLevel(int level0to4) {
                    if (level0to4 != rawSignalLevel) {
                        rawSignalLevel = level0to4;
                        if (listener != null) listener.onLocalTelemetryChanged();
                    }
                }

                @Override
                public void onServiceInService(boolean inService) {
                    if (inService != serviceInService) {
                        serviceInService = inService;
                        if (listener != null) listener.onLocalTelemetryChanged();
                    }
                }
            });
            if (mode > Api31DeviceTelephonyHelper.MODE_NONE) {
                api31Helper = helper;
                telephonyRegMode = mode;
                return;
            }
        }

        PhoneStateListener psl = new PhoneStateListener() {
            @Override
            public void onSignalStrengthsChanged(SignalStrength signalStrength) {
                if (signalStrength != null) {
                    int lvl = Math.max(0, Math.min(4, signalStrength.getLevel()));
                    if (lvl != rawSignalLevel) {
                        rawSignalLevel = lvl;
                        if (listener != null) listener.onLocalTelemetryChanged();
                    }
                }
            }

            @Override
            public void onServiceStateChanged(ServiceState serviceState) {
                if (serviceState != null) {
                    boolean inSvc = (serviceState.getState() == ServiceState.STATE_IN_SERVICE);
                    if (inSvc != serviceInService) {
                        serviceInService = inSvc;
                        if (listener != null) listener.onLocalTelemetryChanged();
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
            try { ((Api31DeviceTelephonyHelper) api31Helper).unregister(); } catch (Throwable ignored) {}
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
                    rawSignalLevel = Math.max(0, Math.min(4, ss.getLevel()));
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
}
