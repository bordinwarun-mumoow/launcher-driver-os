package com.rustcar.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import java.util.Locale;

/**
 * Brings DriveOS Launcher cleanly back to Home Page 1 on Cold Boot and ACC OFF -> ACC ON wake,
 * preventing stock car stereo apps (such as NWD's com.nwd.bt.music LEXIA blue screen) from
 * hijacking the foreground every time the ignition key is turned back on.
 */
public class CarBootWakeReceiver extends BroadcastReceiver {

    public static final String EXTRA_ACC_WAKE = "com.rustcar.launcher.EXTRA_ACC_WAKE";
    public static final String EXTRA_BT_BG_WARMUP = "com.rustcar.launcher.EXTRA_BT_BG_WARMUP";
    public static final String PREFS = "car_boot_wake";
    public static final String KEY_MCU_STATE = "mcu_state";
    public static final String KEY_KEEP_BT_AUDIO_BG = "keep_bt_audio_bg";
    public static final String KEY_CACHED_BT_MUSIC_PKG = "cached_bt_music_pkg";
    public static final String KEY_CACHED_BT_PHONE_PKG = "cached_bt_phone_pkg";

    public static final String ACTION_NWD_MCU_STATE = "com.nwd.action.ACTION_MCU_STATE_CHANGE";
    public static final String ACTION_NWD_BG_MEDIA = "com.nwd.ACTION_BACKGROUND_MEDIA_PLAY";
    public static final String ACTION_NWD_AUTO_WAKE_STATE = "com.nwd.ACTION_AUTO_SLEEP_WAKE_STATE";
    public static final String ACTION_NWD_SYS_AUTO_WAKEUP = "com.nwd.android.ACTION_SYSTEM_AUTO_WAKEUP";
    public static final String ACTION_NWD_OS_WAKE_UP = "com.nwd.ACTION_OS_WAKE_UP";
    public static final String ACTION_NWD_INIT_FINISH = "com.android.action.ACTION_INIT_FINISH";
    public static final String ACTION_NWD_KEY_VALUE = "com.nwd.action.ACTION_KEY_VALUE";
    public static final String ACTION_JANCAR_ACC = "com.jancar.services.action.acc";
    public static final String ACTION_JANCAR_WAKE = "com.jancar.services.action.notify_wake_up";
    private static final byte NWD_KEY_HOME = 20;

    @Override
    public void onReceive(Context context, Intent intent) {
        if (!EditionConfig.IS_CAR_STEREO) return;
        if (context == null || intent == null || intent.getAction() == null) return;
        final Context appCtx = context.getApplicationContext();
        String act = intent.getAction();
        String low = act.toLowerCase(Locale.US);

        if (ACTION_NWD_MCU_STATE.equals(act)) {
            int state = readNwdMcuState(intent);
            if (state < 0) return;
            SharedPreferences prefs = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
            int prev = prefs.getInt(KEY_MCU_STATE, 1);
            prefs.edit().putInt(KEY_MCU_STATE, state).apply();
            // On NWD K2401/K2501/K4811: 0 = ACC off (power down), 3 = ACC off (standby/sleep), 1 = ACC on!
            if ((prev == 0 || prev == 3) && state == 1) {
                launchAndFollowUp(appCtx, true);
            }
            return;
        }

        if (ACTION_JANCAR_ACC.equals(act)) {
            boolean accOn = intent.getBooleanExtra("acc", true);
            if (accOn) {
                BtAudioKeepAliveService.pokeFromBootOrAcc(appCtx, false);
                launchAndFollowUp(appCtx, false);
            } else {
                BtAudioKeepAliveService.onExternalAccOrScreenOff();
            }
            return;
        }
        if (ACTION_JANCAR_WAKE.equals(act)) {
            BtAudioKeepAliveService.pokeFromBootOrAcc(appCtx, false);
            launchAndFollowUp(appCtx, false);
            return;
        }

        boolean isNwdWake = ACTION_NWD_AUTO_WAKE_STATE.equals(act)
                || ACTION_NWD_SYS_AUTO_WAKEUP.equals(act)
                || ACTION_NWD_OS_WAKE_UP.equals(act)
                || ACTION_NWD_INIT_FINISH.equals(act)
                || ACTION_NWD_BG_MEDIA.equals(act);

        boolean isColdBoot = Intent.ACTION_BOOT_COMPLETED.equals(act)
                || Intent.ACTION_LOCKED_BOOT_COMPLETED.equals(act)
                || "android.intent.action.QUICKBOOT_POWERON".equals(act)
                || "com.htc.intent.action.QUICKBOOT_POWERON".equals(act)
                || "android.intent.action.ACTION_BOOT_IPO".equals(act)
                || "autochips.intent.action.QB_POWERON".equals(act);

        boolean isBootOrAcc = isColdBoot
                || low.contains("acc_on")
                || low.contains("acc.on")
                || low.endsWith(".accon");

        if (isNwdWake || isBootOrAcc) {
            if (isNwdWake) {
                appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                        .edit().putInt(KEY_MCU_STATE, 1).apply();
            }
            BtAudioKeepAliveService.pokeFromBootOrAcc(appCtx, isColdBoot);
            launchAndFollowUp(appCtx, isNwdWake);
        }
    }

    private void launchAndFollowUp(final Context appCtx, final boolean includeNwdHomeKey) {
        bringDriveOsHome(appCtx, includeNwdHomeKey);
        try {
            final PendingResult pending = goAsync();
            final Handler h = new Handler(Looper.getMainLooper());
            h.postDelayed(() -> {
                try {
                    bringDriveOsHome(appCtx, includeNwdHomeKey);
                } finally {
                    try {
                        pending.finish();
                    } catch (Throwable ignored) {}
                }
            }, 2600L);
        } catch (Throwable ignored) {}
    }

    public static int readNwdMcuState(Intent intent) {
        if (intent == null) return -1;
        Bundle b = intent.getExtras();
        if (b == null) return -1;
        int v = readNumberExtra(b, "extra_mcu_state", -1);
        if (v >= 0) return v;
        return readNumberExtra(b, "mcu_state", -1);
    }

    public static int readNumberExtra(Bundle b, String key, int fallback) {
        if (b == null || !b.containsKey(key)) return fallback;
        Object o = b.get(key);
        if (o instanceof Byte) return ((Byte) o).intValue() & 0xFF;
        if (o instanceof Number) return ((Number) o).intValue();
        try {
            return Integer.parseInt(String.valueOf(o).trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    public static boolean isDefaultHomeLauncher(Context ctx) {
        try {
            Intent home = new Intent(Intent.ACTION_MAIN);
            home.addCategory(Intent.CATEGORY_HOME);
            ResolveInfo ri = ctx.getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
            return ri != null && ri.activityInfo != null
                    && ctx.getPackageName().equals(ri.activityInfo.packageName);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Multi-path return to DriveOS Home Page 1 that works across Android 7.1 -> Android 16,
     * including Android 10+ Background Activity Launch (BAL) restrictions on NWD K2401/K4811.
     */
    public static void bringDriveOsHome(Context context, boolean includeNwdHomeKey) {
        if (context == null) return;
        Context appCtx = context.getApplicationContext();
        boolean isDefaultHome = isDefaultHomeLauncher(appCtx);

        // 1. Direct Activity launch into DriveOS Home Page 1 (arms the 16s wake guard via EXTRA_ACC_WAKE)
        boolean launchedDirect = false;
        try {
            Intent home = new Intent(appCtx, MainActivity.class);
            home.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_SINGLE_TOP
                    | Intent.FLAG_ACTIVITY_CLEAR_TOP
                    | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            home.putExtra(EXTRA_ACC_WAKE, true);
            home.putExtra(EXTRA_BT_BG_WARMUP, true);
            appCtx.startActivity(home);
            launchedDirect = true;
        } catch (Throwable ignored) {}

        // 2. When DriveOS is the default Home launcher, also use system-level HOME mechanisms
        //    that are 100% exempt from Android 10+ Background Activity Launch restrictions!
        if (isDefaultHome) {
            if (includeNwdHomeKey) {
                try {
                    Intent keyHome = new Intent(ACTION_NWD_KEY_VALUE);
                    keyHome.putExtra("extra_key_value", NWD_KEY_HOME);
                    keyHome.addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
                    appCtx.sendBroadcast(keyHome);
                } catch (Throwable ignored) {}
            }
            CarAccessibilityService.openHome();
            if (!launchedDirect) {
                try {
                    Intent catHome = new Intent(Intent.ACTION_MAIN);
                    catHome.addCategory(Intent.CATEGORY_HOME);
                    catHome.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                    appCtx.startActivity(catHome);
                } catch (Throwable ignored) {}
            }
        }
    }
}
