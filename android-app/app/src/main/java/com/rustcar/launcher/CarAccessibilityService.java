package com.rustcar.launcher;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;
import android.view.accessibility.AccessibilityEvent;

/**
 * Minimal zero-overhead AccessibilityService used exclusively to trigger
 * Android's native Recent Apps (Overview) screen via GLOBAL_ACTION_RECENTS.
 * Subscribes to zero accessibility events and never inspects screen content.
 */
public class CarAccessibilityService extends AccessibilityService {

    public interface ConnectionListener {
        void onAccessibilityConnected();
    }

    private static volatile CarAccessibilityService sInstance;
    private static volatile ConnectionListener sConnectionListener;

    public static void setConnectionListener(ConnectionListener listener) {
        sConnectionListener = listener;
    }

    public static boolean isConnected() {
        return sInstance != null;
    }

    public static boolean isEnabledInSettings(Context ctx) {
        if (ctx == null) return false;
        try {
            String flat = Settings.Secure.getString(
                    ctx.getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (flat == null || flat.isEmpty()) return false;
            String pkg = ctx.getPackageName();
            return flat.contains(pkg + "/") && flat.contains("CarAccessibilityService");
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean openRecents() {
        CarAccessibilityService inst = sInstance;
        if (inst == null) return false;
        try {
            return inst.performGlobalAction(GLOBAL_ACTION_RECENTS);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean openHome() {
        CarAccessibilityService inst = sInstance;
        if (inst == null) return false;
        try {
            return inst.performGlobalAction(GLOBAL_ACTION_HOME);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        sInstance = this;
        ConnectionListener cb = sConnectionListener;
        if (cb != null) {
            try { cb.onAccessibilityConnected(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Intentionally unused (no event types subscribed)
    }

    @Override
    public void onInterrupt() {
        // Intentionally unused
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (sInstance == this) {
            sInstance = null;
        }
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (sInstance == this) {
            sInstance = null;
        }
        super.onDestroy();
    }
}
