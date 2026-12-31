package com.rustcar.launcher;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.AudioManager;
import android.media.audiofx.AudioEffect;
import android.os.Build;
import android.provider.Settings;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * Universal Hardware & Software DSP Auto-Detector for DriveOS (Car Stereo + Standard Android).
 *
 * Detects:
 *   1. Car Head-Unit Hardware / MCU DSP chips & platforms (Q11, TQ9, AKM AK7604/AK7738,
 *      ROHM BD37033/BD37534/BU32107, ST TDA7719/TDA7419, FYT/SYU, Topway TS10/TS18,
 *      NWD K2401/K4811, XYAuto/AC8227L, Microntek/HCT, QF, Jancar, Allwinner, Qualcomm).
 *   2. Android Vendor / System AudioEffect DSP descriptors (Dolby Atmos, DTS:X, Dirac,
 *      Samsung SoundAlive, HONOR/Huawei Histen, Xiaomi Mi Sound, OReality/RealSound,
 *      Sony DSEE, ASUS AudioWizard, Harman/Kardon, B&O, Waves MaxxAudio, Arkamys, etc.).
 *   3. Dedicated OEM Car DSP & Audiophile DSP apps (Wavelet, Viper4Android, JamesDSP,
 *      Poweramp Equalizer, OEM car DSP apps).
 *
 * Strictly ignores generic stock AOSP AudioEffects and stock MusicFX so devices with NO
 * dedicated DSP cleanly report detected = false and omit DSP indicators from the UI.
 */
public final class DspDetector {

    public static final class Result {
        public final boolean detected;
        public final String name;
        public final String detail;
        public final String packageName;

        public Result(boolean detected, String name, String detail, String packageName) {
            this.detected = detected;
            this.name = name == null ? "" : name;
            this.detail = detail == null ? "" : detail;
            this.packageName = packageName == null ? "" : packageName;
        }
    }

    private static final String[] HW_DSP_PROP_KEYS = {
            "ro.sys.dsp", "persist.sys.dsp", "sys.dsp.type", "ro.dsp.type",
            "ro.car.dsp", "ro.mcu.dsp", "ro.audio.dsp", "ro.board.dsp",
            "ro.vendor.audio.dsp", "persist.vendor.audio.dsp", "ro.vendor.dsp.type",
            "ro.syu.dsp", "persist.syu.dsp", "sys.fyt.dsp", "ro.fyt.dsp", "ro.fyt.dsp_type",
            "ro.tw.dsp", "ro.ts.dsp", "persist.ts.dsp", "ro.topway.dsp",
            "ro.nwd.dsp", "persist.nwd.dsp", "ro.nwd.audio.dsp",
            "ro.xyauto.dsp", "persist.xyauto.dsp", "ro.atc.dsp", "ro.ac8227l.dsp",
            "ro.hct.dsp", "ro.mtc.dsp", "ro.qf.dsp", "ro.jancar.dsp",
            "ro.ksw.dsp", "ro.tq.dsp", "ro.q11.dsp", "ro.dsp.chip", "sys.audio.dsp"
    };

    private static final String[] HW_DSP_SETTINGS_KEYS = {
            "has_dsp", "dsp_type", "audio_dsp", "mcu_dsp", "dsp_enable",
            "nwd_dsp", "syu_dsp", "ts_dsp", "xy_dsp", "eq_dsp_type", "car_dsp_type"
    };

    private static final String[] HW_DSP_AUDIO_PARAMS = {
            "dsp_type", "audio_dsp", "has_dsp", "dsp_chip", "eq_dsp",
            "dolby_enable", "dts_enable", "dirac_enable"
    };

    // Known dedicated DSP / Car EQ packages: [packageName, friendlyName, detail]
    private static final String[][] KNOWN_DSP_PACKAGES = {
            // Car Head-Unit Factory DSP APKs
            {"com.syu.eq", "FYT / SYU Car DSP", "Factory Head-Unit DSP"},
            {"com.fyt.eq", "FYT Car DSP", "Factory Head-Unit DSP"},
            {"com.ts.eq", "Topway TS Car DSP", "Factory Head-Unit DSP"},
            {"com.tw.eq", "Topway Car DSP", "Factory Head-Unit DSP"},
            {"com.nwd.audioset", "NWD Car DSP", "Factory Head-Unit DSP"},
            {"com.nwd.eq", "NWD Car DSP", "Factory Head-Unit DSP"},
            {"com.nwd.dsp", "NWD Hardware DSP", "Factory Head-Unit DSP"},
            {"com.xyauto.eq", "XYAuto Car DSP", "Factory Head-Unit DSP"},
            {"com.xyauto.dsp", "XYAuto Hardware DSP", "Factory Head-Unit DSP"},
            {"com.microntek.eq", "Microntek Car DSP", "Factory Head-Unit DSP"},
            {"com.hct.eq", "HCT Car DSP", "Factory Head-Unit DSP"},
            {"com.jancar.audiosettings", "Jancar Audio DSP", "Factory Head-Unit DSP"},
            {"com.jancar.eq", "Jancar Car DSP", "Factory Head-Unit DSP"},
            {"com.qf.eq", "Qianfeng Car DSP", "Factory Head-Unit DSP"},
            {"com.autochips.eq", "AutoChips Car DSP", "Factory Head-Unit DSP"},
            {"com.atc.eq", "ATC Car DSP", "Factory Head-Unit DSP"},
            {"com.car.eq", "Car Hardware DSP", "Factory Head-Unit DSP"},
            {"com.car.dsp", "Car Hardware DSP", "Factory Head-Unit DSP"},
            {"com.wt.eq", "Car Stereo DSP", "Factory Head-Unit DSP"},
            {"com.zx.eq", "Car Stereo DSP", "Factory Head-Unit DSP"},
            {"com.tq.dsp", "TQ9 Hardware DSP", "Factory Head-Unit DSP"},
            {"com.q11.dsp", "Q11 Hardware DSP", "Factory Head-Unit DSP"},
            {"com.dsp.eq", "Car Hardware DSP", "Factory Head-Unit DSP"},
            {"com.android.dsp", "Android Car DSP", "Factory Head-Unit DSP"},
            {"com.szchoiceway.eq", "Choiceway Car DSP", "Factory Head-Unit DSP"},
            {"com.roadrover.eq", "RoadRover Car DSP", "Factory Head-Unit DSP"},
            {"com.ecar.eq", "Car Stereo DSP", "Factory Head-Unit DSP"},
            {"com.wits.ksw.eq", "KSW Car DSP", "Factory Head-Unit DSP"},
            // Phone & Tablet OEM System DSP Suites
            {"com.dolby.daxappui", "Dolby Atmos", "System Audio DSP"},
            {"com.dolby.daxservice", "Dolby Atmos", "System Audio DSP"},
            {"com.motorola.dolby.dolbyui", "Dolby Atmos", "System Audio DSP"},
            {"com.oplus.dolby", "Dolby Atmos", "System Audio DSP"},
            {"com.oneplus.dolby", "Dolby Atmos", "System Audio DSP"},
            {"com.xiaomi.dolby", "Dolby Atmos", "System Audio DSP"},
            {"com.lenovo.dolby", "Dolby Atmos", "System Audio DSP"},
            {"com.asus.dolby", "Dolby Atmos", "System Audio DSP"},
            {"com.sec.android.app.soundalive", "Samsung SoundAlive", "System Audio DSP"},
            {"com.dts.dtsxultra", "DTS:X Ultra", "System Audio DSP"},
            {"com.dts.dtsaudio", "DTS Audio", "System Audio DSP"},
            {"com.dts.freebird", "DTS Sound", "System Audio DSP"},
            {"com.dirac.acs", "Dirac Audio DSP", "System Audio DSP"},
            {"com.dirac.audio", "Dirac Audio DSP", "System Audio DSP"},
            {"com.hihonor.histen", "HONOR Histen", "System Audio DSP"},
            {"com.huawei.histen", "Huawei Histen", "System Audio DSP"},
            {"com.hihonor.audioeffectcenter", "HONOR Histen Audio", "System Audio DSP"},
            {"com.huawei.audioeffectcenter", "Huawei Histen Audio", "System Audio DSP"},
            {"com.miui.misound", "Xiaomi Mi Sound", "System Audio DSP"},
            {"com.oplus.audio.effectcenter", "OReality Audio DSP", "System Audio DSP"},
            {"com.sonyericsson.soundenhancement", "Sony DSEE Audio", "System Audio DSP"},
            {"com.asus.audiowizard", "ASUS AudioWizard", "System Audio DSP"},
            // Audiophile & Third-Party DSP Engines
            {"com.pittvandewitt.wavelet", "Wavelet DSP", "External EQ / DSP"},
            {"com.pittvandewitt.viperfx", "ViPER4Android DSP", "External Audio DSP"},
            {"me.timschneeberger.rootlessjamesdsp", "JamesDSP", "External Audio DSP"},
            {"james.dsp", "JamesDSP", "External Audio DSP"},
            {"com.maxmpz.equalizer", "Poweramp Equalizer", "External Audio DSP"}
    };

    private DspDetector() {}

    public static Result detect(Context ctx, AudioManager audioManager) {
        if (ctx == null) return new Result(false, "", "", "");

        // Probe installed DSP package first so we always know if a launchable DSP UI exists
        String[] pkgHit = detectInstalledDspPackage(ctx);
        String launchPkg = (pkgHit != null) ? pkgHit[0] : "";
        String pkgName = (pkgHit != null) ? pkgHit[1] : "";
        String pkgDetail = (pkgHit != null) ? pkgHit[2] : "";

        // Layer 1: Hardware / MCU Car Stereo DSP chip & OEM props/settings/HAL/ALSA
        String hwName = detectHardwareDsp(ctx, audioManager);
        if (!hwName.isEmpty()) {
            return new Result(true, hwName, "Hardware DSP · Built-in EQ Safe", launchPkg);
        }

        // Layer 2: Android Vendor / Hardware AudioEffect DSP descriptors
        String fxName = detectVendorAudioEffectDsp();
        if (!fxName.isEmpty()) {
            return new Result(true, fxName, "System AudioEffect DSP", launchPkg);
        }

        // Layer 3: Dedicated Installed OEM Car DSP / System DSP / Audiophile DSP App
        if (!pkgName.isEmpty()) {
            return new Result(true, pkgName, pkgDetail, launchPkg);
        }

        // Clean negative result: NO dedicated DSP detected -> UI omits DSP rows completely!
        return new Result(false, "", "", "");
    }

    private static String detectHardwareDsp(Context ctx, AudioManager am) {
        // 1A. OEM SystemProperties
        for (String key : HW_DSP_PROP_KEYS) {
            String raw = readSystemProp(key);
            if (!isPositiveDspValue(raw)) continue;
            String chip = identifyChipOrBrand(raw);
            if (!chip.isEmpty()) return chip;
            return formatModelAwareCarDspName(key);
        }

        // 1B. OEM Settings.System & Settings.Global
        for (String key : HW_DSP_SETTINGS_KEYS) {
            String raw = readSettingStr(ctx, key);
            if (!isPositiveDspValue(raw)) continue;
            String chip = identifyChipOrBrand(raw);
            if (!chip.isEmpty()) return chip;
            return formatModelAwareCarDspName(key);
        }

        // 1C. AudioManager HAL parameters
        if (am != null) {
            for (String param : HW_DSP_AUDIO_PARAMS) {
                try {
                    String raw = am.getParameters(param);
                    String val = extractParamValue(raw, param);
                    if (!isPositiveDspValue(val)) continue;
                    String chip = identifyChipOrBrand(param + " " + val);
                    if (!chip.isEmpty()) return chip;
                    return formatModelAwareCarDspName(param);
                } catch (Throwable ignored) {}
            }
        }

        // 1D. NWD K4811 / AKM ARM DSP kernel sysfs nodes (AK7604 / AK7735)
        try {
            if (new File("/sys/devices/virtual/misc/ak7604-dsp/user_dsp_exist").exists()) {
                return "AKM AK7604 Hardware DSP";
            }
            if (new File("/sys/devices/virtual/misc/ak7735-dsp/user_dsp_exist").exists()) {
                return "AKM AK7735 Hardware DSP";
            }
        } catch (Throwable ignored) {}

        // 1E. Read-only /proc/asound/cards hardware DSP chip probe
        String asoundChip = probeProcAsoundCards();
        if (!asoundChip.isEmpty()) {
            return asoundChip;
        }

        return "";
    }

    private static String detectVendorAudioEffectDsp() {
        try {
            AudioEffect.Descriptor[] list = AudioEffect.queryEffects();
            if (list == null || list.length == 0) return "";
            for (AudioEffect.Descriptor d : list) {
                if (d == null) continue;
                String name = safeStr(d.name);
                String impl = safeStr(d.implementor);
                String lowN = name.toLowerCase(Locale.US);
                String lowI = impl.toLowerCase(Locale.US);
                String combined = lowN + " " + lowI;

                // Explicitly skip stock AOSP / generic framework effects (zero false positives)
                if (isGenericStockEffect(lowN, lowI)) {
                    continue;
                }

                if (combined.contains("dolby") || combined.contains("dax") || combined.contains("atmos")) {
                    return "Dolby Atmos DSP";
                }
                if (combined.contains("dts:x") || combined.contains("dtsx") || lowN.contains("dts") || lowI.contains("dts")) {
                    return "DTS Audio DSP";
                }
                if (combined.contains("dirac")) {
                    return "Dirac Audio DSP";
                }
                if (combined.contains("soundalive")) {
                    return "Samsung SoundAlive DSP";
                }
                if (combined.contains("histen")) {
                    return "Histen Audio DSP";
                }
                if (combined.contains("misound") || combined.contains("mi sound")) {
                    return "Xiaomi Mi Sound DSP";
                }
                if (combined.contains("oreality") || combined.contains("realsound")) {
                    return "OReality Audio DSP";
                }
                if (combined.contains("audiowizard") || combined.contains("icepower")) {
                    return "AudioWizard DSP";
                }
                if (combined.contains("harman")) {
                    return "Harman/Kardon DSP";
                }
                if (combined.contains("bang") || combined.contains("b&o")) {
                    return "Bang & Olufsen DSP";
                }
                if (combined.contains("dsee") || combined.contains("clearaudio")) {
                    return "Sony DSEE Audio DSP";
                }
                if (combined.contains("arkamys")) {
                    return "Arkamys Car DSP";
                }
                if (combined.contains("maxxaudio") || combined.contains("waves")) {
                    return "Waves MaxxAudio DSP";
                }
                if (combined.contains("nahimic")) {
                    return "Nahimic Audio DSP";
                }
                if (combined.contains("viper")) {
                    return "ViPER4Android DSP";
                }
                if (combined.contains("jamesdsp") || combined.contains("jdsp")) {
                    return "JamesDSP";
                }
                String hwChip = identifyChipOrBrand(combined);
                if (!hwChip.isEmpty()) {
                    return hwChip;
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static boolean isGenericStockEffect(String lowN, String lowI) {
        boolean stockImpl = lowI.contains("android open source")
                || lowI.contains("aosp")
                || lowI.equals("google")
                || lowI.contains("google inc")
                || lowI.contains("google llc")
                || lowI.contains("nxp software");
        boolean stockName = lowN.equals("equalizer")
                || lowN.equals("bass boost")
                || lowN.equals("bassboost")
                || lowN.equals("virtualizer")
                || lowN.equals("dynamics processing")
                || lowN.equals("dynamicsprocessing")
                || lowN.equals("loudness enhancer")
                || lowN.equals("loudnessenhancer")
                || lowN.contains("reverb")
                || lowN.contains("visualizer")
                || lowN.equals("volume")
                || lowN.contains("downmix")
                || lowN.contains("automatic gain")
                || lowN.contains("noise suppress")
                || lowN.contains("echo cancel")
                || lowN.contains("haptic");
        return stockName || (stockImpl && !lowN.contains("dsp") && !lowN.contains("dolby") && !lowN.contains("dts"));
    }

    private static String[] detectInstalledDspPackage(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        if (pm == null) return null;

        // 1. Exact known Car OEM / Phone OEM / Audiophile DSP APKs
        for (String[] entry : KNOWN_DSP_PACKAGES) {
            try {
                pm.getPackageInfo(entry[0], 0);
                String name = entry[1];
                // Enrich generic Car Stereo DSP label with detected Q11/TQ9 model if applicable
                if (EditionConfig.IS_CAR_STEREO && name.startsWith("Car ")) {
                    String modelTag = detectHeadUnitModelTag();
                    if (!modelTag.isEmpty()) {
                        name = modelTag + " Hardware DSP";
                    }
                }
                return new String[]{entry[0], name, entry[2]};
            } catch (Throwable ignored) {}
        }

        // 2. Fallback scan for OEM system DSP APKs (e.g., vendor-branded .dsp / .audioset / .soundfield)
        //    Explicitly skips stock AOSP com.android.musicfx / com.android.audiofx and DriveOS itself!
        try {
            List<PackageInfo> pkgs = pm.getInstalledPackages(0);
            if (pkgs != null) {
                for (PackageInfo pi : pkgs) {
                    if (pi == null || pi.packageName == null || pi.applicationInfo == null) continue;
                    String pkg = pi.packageName;
                    String low = pkg.toLowerCase(Locale.US);
                    if (low.contains("rustcar.launcher")
                            || low.equals("com.android.musicfx")
                            || low.equals("com.android.audiofx")
                            || low.equals("com.android.settings")
                            || low.startsWith("com.android.providers")) {
                        continue;
                    }
                    boolean isSystem = (pi.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
                    boolean looksLikeCarDsp = (isSystem && (low.contains(".dsp")
                            || low.endsWith("dsp")
                            || low.contains("dsp.")
                            || low.contains("audioset")
                            || low.contains("soundfield")
                            || low.contains("amplifier")))
                            || (EditionConfig.IS_CAR_STEREO && isSystem && (low.endsWith(".eq") || low.contains(".car.eq")));
                    if (!looksLikeCarDsp) continue;

                    String label = "";
                    try {
                        CharSequence cs = pm.getApplicationLabel(pi.applicationInfo);
                        if (cs != null) label = cs.toString().trim();
                    } catch (Throwable ignored) {}
                    if (label.isEmpty() || label.equalsIgnoreCase("eq") || label.equalsIgnoreCase("dsp")) {
                        String modelTag = detectHeadUnitModelTag();
                        label = modelTag.isEmpty() ? "Hardware Car DSP" : (modelTag + " Car DSP");
                    }
                    return new String[]{pkg, label, "Factory System DSP"};
                }
            }
        } catch (Throwable ignored) {}

        return null;
    }

    private static String probeProcAsoundCards() {
        File f = new File("/proc/asound/cards");
        if (!f.exists() || !f.canRead()) return "";
        BufferedReader br = null;
        try {
            br = new BufferedReader(new FileReader(f));
            String line;
            int lines = 0;
            while ((line = br.readLine()) != null && lines++ < 32) {
                String chip = identifyChipOrBrand(line);
                if (!chip.isEmpty()) return chip;
            }
        } catch (Throwable ignored) {
        } finally {
            try { if (br != null) br.close(); } catch (Throwable ignored) {}
        }
        return "";
    }

    private static String identifyChipOrBrand(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String low = raw.toLowerCase(Locale.US);
        if (low.contains("ak7604")) return "AKM AK7604 Hardware DSP";
        if (low.contains("ak7738")) return "AKM AK7738 Hardware DSP";
        if (low.contains("ak7735")) return "AKM AK7735 Hardware DSP";
        if (low.contains("akm")) return "AKM Hardware DSP";
        if (low.contains("bd37033")) return "ROHM BD37033 DSP";
        if (low.contains("bd37534")) return "ROHM BD37534 DSP";
        if (low.contains("bu32107")) return "ROHM BU32107 Hardware DSP";
        if (low.contains("bu37534")) return "ROHM BU37534 Hardware DSP";
        if (low.contains("bd37") || low.contains("rohm")) return "ROHM Hardware DSP";
        if (low.contains("tda7719")) return "ST TDA7719 Audio DSP";
        if (low.contains("tda7419")) return "ST TDA7419 Audio DSP";
        if (low.contains("tda7851")) return "ST TDA7851 Audio DSP";
        if (low.contains("adau")) return "Analog Devices ADAU DSP";
        if (low.contains("saf775")) return "NXP SAF775x Car DSP";
        if (low.contains("si479")) return "Silicon Labs Car DSP";
        if (low.contains("cs47")) return "Cirrus Logic Audio DSP";
        if (low.contains("dolby")) return "Dolby Atmos DSP";
        if (low.contains("dts")) return "DTS Audio DSP";
        if (low.contains("dirac")) return "Dirac Audio DSP";
        if (low.contains("dsp32")) return "32-Band Car DSP";
        if (low.contains("dsp36")) return "36-Band Car DSP";
        if (low.contains("dsp48")) return "48-Band Car DSP";
        if (low.contains("dsp64")) return "64-Band Car DSP";
        return "";
    }

    private static String formatModelAwareCarDspName(String sourceKey) {
        String modelTag = detectHeadUnitModelTag();
        if (!modelTag.isEmpty()) {
            return modelTag + " Hardware DSP";
        }
        String lk = sourceKey == null ? "" : sourceKey.toLowerCase(Locale.US);
        if (lk.contains("syu") || lk.contains("fyt")) return "FYT / SYU Hardware DSP";
        if (lk.contains("ts") || lk.contains("tw") || lk.contains("topway")) return "Topway Hardware DSP";
        if (lk.contains("nwd")) return "NWD Hardware DSP";
        if (lk.contains("xyauto") || lk.contains("atc")) return "XYAuto Hardware DSP";
        if (lk.contains("hct") || lk.contains("mtc")) return "Microntek Hardware DSP";
        return "Hardware Audio DSP";
    }

    private static String detectHeadUnitModelTag() {
        String combined = (safeStr(Build.MODEL) + " " + safeStr(Build.DEVICE) + " "
                + safeStr(Build.PRODUCT) + " " + safeStr(Build.DISPLAY)).toUpperCase(Locale.US);
        if (combined.contains("Q11")) return "Q11";
        if (combined.contains("TQ9")) return "TQ9";
        if (combined.contains("TS18")) return "TS18";
        if (combined.contains("TS10")) return "TS10";
        if (combined.contains("UIS7862") || combined.contains("UMS512")) return "UIS7862";
        if (combined.contains("UIS8581")) return "UIS8581";
        if (combined.contains("JCRK01") || combined.contains("JANCAR")) return "Jancar";
        if (combined.contains("K2401") || combined.contains("K4811")) return "NWD";
        return "";
    }

    private static boolean isPositiveDspValue(String raw) {
        if (raw == null) return false;
        String s = raw.trim().toLowerCase(Locale.US);
        if (s.isEmpty()) return false;
        if ("0".equals(s) || "false".equals(s) || "none".equals(s) || "null".equals(s)
                || "off".equals(s) || "no".equals(s) || "disable".equals(s) || "disabled".equals(s)
                || "-1".equals(s) || "unknown".equals(s) || "n/a".equals(s)) {
            return false;
        }
        return true;
    }

    private static String extractParamValue(String raw, String key) {
        if (raw == null || raw.trim().isEmpty()) return "";
        String s = raw.trim();
        int eq = s.indexOf('=');
        if (eq >= 0) {
            String v = s.substring(eq + 1).trim();
            int semi = v.indexOf(';');
            if (semi >= 0) v = v.substring(0, semi).trim();
            return v;
        }
        if (s.equalsIgnoreCase(key)) return "";
        return s;
    }

    private static String readSettingStr(Context ctx, String key) {
        try {
            String s = Settings.System.getString(ctx.getContentResolver(), key);
            if (s != null && !s.trim().isEmpty()) return s.trim();
        } catch (Throwable ignored) {}
        try {
            String s = Settings.Global.getString(ctx.getContentResolver(), key);
            if (s != null && !s.trim().isEmpty()) return s.trim();
        } catch (Throwable ignored) {}
        return "";
    }

    private static String readSystemProp(String key) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Object val = get.invoke(null, key, "");
            return val != null ? val.toString().trim() : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }
}
