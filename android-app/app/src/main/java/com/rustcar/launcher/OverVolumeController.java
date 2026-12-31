package com.rustcar.launcher;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.AudioManager;
import android.media.audiofx.LoudnessEnhancer;
import android.os.Build;

import java.util.Locale;

/**
 * Universal Per-Model Over-Volume Engine for DriveOS Standard Android Edition (API 25-36).
 *
 * Adapts automatically across phone/tablet models whose native Over-Volume ceiling differs
 * (e.g. 150%, 200%, 300%, 400%, or custom user ceiling in Settings):
 *   - 0%..100%: Pure native Android STREAM_MUSIC with 0 dB boost (zero overhead, zero distortion)
 *   - 101%..maxPct%: Psychoacoustic logarithmic gain (20 * log10(pct / 100), capped safely at +12 dB)
 *     routed through DynamicsProcessing soft-limiter (API 28+) or LoudnessEnhancer(0) (API 25-27 / fallback)
 *   - Safety: Automatically resets boost to 100% when wired headphones plug in or audio becomes noisy
 */
public final class OverVolumeController {

    private static final int BOOST_STEP_PCT = 25;
    private static final float MAX_SAFE_GAIN_DB = 12.0f;

    public interface Listener {
        void onOverVolumeReset(int currentNormalPct);
    }

    private final Context appCtx;
    private final AudioManager audioManager;
    private final Listener listener;
    private final int detectedMaxPct;

    private volatile int effectiveMaxPct;
    private volatile int boostPct = 0; // 0 .. (effectiveMaxPct - 100)
    private LoudnessEnhancer loudnessEnhancer;
    private boolean safetyReceiverRegistered = false;
    private Object eqHelperRef;

    private final BroadcastReceiver audioSafetyReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (intent == null || intent.getAction() == null) return;
            String act = intent.getAction();
            if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(act)) {
                resetBoostForSafety(eqHelperRef);
            } else if (Intent.ACTION_HEADSET_PLUG.equals(act)) {
                int state = intent.getIntExtra("state", 0);
                if (state == 1) {
                    // Wired headphones just plugged in -> drop speaker boost immediately for hearing safety
                    resetBoostForSafety(eqHelperRef);
                }
            }
        }
    };

    public OverVolumeController(Context context, AudioManager audioManager, Listener listener) {
        this.appCtx = context.getApplicationContext();
        this.audioManager = audioManager;
        this.listener = listener;
        this.detectedMaxPct = detectDeviceOverVolumeCapPct(audioManager);
        this.effectiveMaxPct = this.detectedMaxPct;
    }

    public int getDetectedMaxPct() {
        return detectedMaxPct;
    }

    public int getEffectiveMaxPct() {
        return effectiveMaxPct;
    }

    public void start(Object eq13Engine) {
        this.eqHelperRef = eq13Engine;
        registerSafetyReceiver();
    }

    public void setEqHelper(Object eq13Engine) {
        this.eqHelperRef = eq13Engine;
        if (boostPct > 0) {
            applyBoostAudio(eq13Engine, 100 + boostPct);
        }
    }

    public void setEffectiveMaxPct(int maxPct, Object eq13Engine) {
        this.eqHelperRef = eq13Engine;
        int clamped = Math.max(100, Math.min(400, maxPct));
        this.effectiveMaxPct = clamped;
        int maxBoost = Math.max(0, clamped - 100);
        if (boostPct > maxBoost) {
            boostPct = maxBoost;
            applyBoostAudio(eq13Engine, 100 + boostPct);
        }
    }

    public int getCurrentTotalVolumePct() {
        if (audioManager == null) return 50;
        try {
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            if (cur < max) {
                if (boostPct > 0) {
                    boostPct = 0;
                    applyBoostAudio(eqHelperRef, 100);
                }
                return Math.round((cur * 100f) / max);
            }
            return Math.min(effectiveMaxPct, 100 + boostPct);
        } catch (Throwable ignored) {
            return 50;
        }
    }

    /**
     * Steps volume up/down silently (flag 0 hides Android System UI volume popup).
     * Smoothly transitions across 0%..100% native STREAM_MUSIC and 100%..effectiveMaxPct% Over-Volume.
     */
    public int adjustVolume(boolean up, Object eq13Engine) {
        this.eqHelperRef = eq13Engine;
        if (audioManager == null) return -1;
        try {
            int cur = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = Math.max(1, audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC));

            if (up) {
                if (cur < max) {
                    if (boostPct > 0) {
                        boostPct = 0;
                        applyBoostAudio(eq13Engine, 100);
                    }
                    audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, 0);
                    int after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                    return Math.round((after * 100f) / max);
                }
                // Already at 100% native max -> step smoothly into Over-Volume zone up to effectiveMaxPct
                int maxBoost = Math.max(0, effectiveMaxPct - 100);
                if (maxBoost <= 0) {
                    return 100;
                }
                int nextBoost = Math.min(maxBoost, boostPct + BOOST_STEP_PCT);
                boostPct = nextBoost;
                int totalPct = 100 + boostPct;
                applyBoostAudio(eq13Engine, totalPct);
                return totalPct;
            } else {
                // Stepping down: bleed off Over-Volume cleanly back to 100% first, then lower STREAM_MUSIC
                if (cur >= max && boostPct > 0) {
                    int nextBoost = Math.max(0, boostPct - BOOST_STEP_PCT);
                    boostPct = nextBoost;
                    int totalPct = 100 + boostPct;
                    applyBoostAudio(eq13Engine, totalPct);
                    return totalPct;
                }
                if (boostPct > 0) {
                    boostPct = 0;
                    applyBoostAudio(eq13Engine, 100);
                }
                audioManager.adjustStreamVolume(AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, 0);
                int after = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                return Math.round((after * 100f) / max);
            }
        } catch (Throwable ignored) {
            return -1;
        }
    }

    public void resetBoostForSafety(Object eq13Engine) {
        if (boostPct <= 0) return;
        boostPct = 0;
        applyBoostAudio(eq13Engine, 100);
        if (listener != null) {
            listener.onOverVolumeReset(getCurrentTotalVolumePct());
        }
    }

    public void release() {
        unregisterSafetyReceiver();
        boostPct = 0;
        applyBoostAudio(eqHelperRef, 100);
        releaseLoudnessEnhancer();
    }

    private void releaseLoudnessEnhancer() {
        if (loudnessEnhancer != null) {
            try { loudnessEnhancer.setTargetGain(0); } catch (Throwable ignored) {}
            try { loudnessEnhancer.setEnabled(false); } catch (Throwable ignored) {}
            try { loudnessEnhancer.release(); } catch (Throwable ignored) {}
            loudnessEnhancer = null;
        }
    }

    private void applyBoostAudio(Object eq13Engine, int totalPct) {
        float gainDb = 0f;
        if (totalPct > 100) {
            double db = 20.0 * Math.log10(totalPct / 100.0);
            gainDb = (float) Math.max(0.0, Math.min(MAX_SAFE_GAIN_DB, db));
        }

        // Prefer API 28+ DynamicsProcessing input gain (feeds directly into built-in -0.5 dB soft limiter!)
        boolean appliedViaDp = false;
        if (Build.VERSION.SDK_INT >= 28 && eq13Engine instanceof Api28EqHelper) {
            appliedViaDp = ((Api28EqHelper) eq13Engine).setInputGainDb(gainDb);
        }

        if (appliedViaDp) {
            // Ensure LoudnessEnhancer is fully released so boost is never double-applied or holding session 0
            releaseLoudnessEnhancer();
            return;
        }

        // Universal Android 7.1-16 fallback: LoudnessEnhancer on global output mix ONLY when > 100% volume!
        // At 0..100% volume, release completely so external/system DSPs are 100% untouched.
        if (gainDb <= 0.05f) {
            releaseLoudnessEnhancer();
            return;
        }
        try {
            if (loudnessEnhancer == null) {
                loudnessEnhancer = new LoudnessEnhancer(0);
            }
            int gainMb = Math.max(0, Math.min(1200, Math.round(gainDb * 100f)));
            loudnessEnhancer.setTargetGain(gainMb);
            loudnessEnhancer.setEnabled(true);
        } catch (Throwable ignored) {
            loudnessEnhancer = null;
        }
    }

    private void registerSafetyReceiver() {
        if (safetyReceiverRegistered) return;
        try {
            IntentFilter f = new IntentFilter();
            f.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
            f.addAction(Intent.ACTION_HEADSET_PLUG);
            if (Build.VERSION.SDK_INT >= 33) {
                appCtx.registerReceiver(audioSafetyReceiver, f, Context.RECEIVER_EXPORTED);
            } else {
                appCtx.registerReceiver(audioSafetyReceiver, f);
            }
            safetyReceiverRegistered = true;
        } catch (Throwable ignored) {}
    }

    private void unregisterSafetyReceiver() {
        if (!safetyReceiverRegistered) return;
        try {
            appCtx.unregisterReceiver(audioSafetyReceiver);
        } catch (Throwable ignored) {}
        safetyReceiverRegistered = false;
    }

    /**
     * Probes OEM properties & AudioManager parameters to discover this model's native
     * Over-Volume ceiling (e.g. 200%, 300%, 400%), with a universal 200% safe fallback for
     * every Android phone/tablet so Over-Volume works out-of-the-box on all models.
     */
    private static int detectDeviceOverVolumeCapPct(AudioManager am) {
        // 1. Explicit OEM properties exposing model-specific super-volume ceiling
        String[] propKeys = {
                "ro.config.super_volume_max",
                "ro.config.hw_super_volume_max",
                "ro.config.hw_super_volume",
                "ro.config.super_volume",
                "ro.oplus.audio.super_volume",
                "ro.vendor.audio.super_volume_max",
                "ro.vendor.audio.super_volume",
                "persist.vendor.audio.super_volume",
                "ro.transsion.super_volume",
                "ro.miui.super_volume",
                "persist.sys.super_volume"
        };
        for (String key : propKeys) {
            int parsed = parseOverVolumeHint(readSystemProp(key));
            if (parsed >= 150) return parsed;
        }

        // 2. Audio HAL parameters (some HONOR / OPLUS / Qualcomm / MTK HALs report super volume max here)
        if (am != null) {
            String[] paramKeys = {
                    "super_volume_max",
                    "ultra_volume_max",
                    "extra_volume_max",
                    "hw_super_volume"
            };
            for (String pk : paramKeys) {
                try {
                    int parsed = parseOverVolumeHint(am.getParameters(pk));
                    if (parsed >= 150) return parsed;
                } catch (Throwable ignored) {}
            }
        }

        // 3. Known brand tiers where 300% speaker super-volume is standard on modern models
        String mfg = (Build.MANUFACTURER != null) ? Build.MANUFACTURER.toLowerCase(Locale.US) : "";
        String brand = (Build.BRAND != null) ? Build.BRAND.toLowerCase(Locale.US) : "";
        if (mfg.contains("honor") || brand.contains("honor")
                || mfg.contains("realme") || brand.contains("realme")
                || mfg.contains("oppo") || brand.contains("oppo")
                || mfg.contains("oneplus") || brand.contains("oneplus")
                || mfg.contains("tecno") || brand.contains("tecno")
                || mfg.contains("infinix") || brand.contains("infinix")) {
            return 300;
        }

        // 4. Universal safe default for every other Android phone/tablet (user can change 100%..400% in Settings)
        return 200;
    }

    private static int parseOverVolumeHint(String raw) {
        if (raw == null) return 0;
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) return 0;
        int eq = s.indexOf('=');
        if (eq >= 0 && eq + 1 < s.length()) {
            s = s.substring(eq + 1).trim();
        }
        if ("true".equals(s) || "on".equals(s) || "1".equals(s)) {
            return 200;
        }
        // Extract first integer token (e.g. "300", "300%", "200;...", "2" -> 200%, "3" -> 300%)
        StringBuilder num = new StringBuilder(6);
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c >= '0' && c <= '9') {
                num.append(c);
            } else if (num.length() > 0) {
                break;
            }
        }
        if (num.length() == 0) return 0;
        try {
            int v = Integer.parseInt(num.toString());
            if (v >= 2 && v <= 4) return v * 100; // multiplier notation (e.g. 2x -> 200%, 3x -> 300%)
            if (v >= 125 && v <= 400) return v;
        } catch (Throwable ignored) {}
        return 0;
    }

    private static String readSystemProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Object val = sp.getMethod("get", String.class, String.class).invoke(null, key, "");
            return (val != null) ? val.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }
}
