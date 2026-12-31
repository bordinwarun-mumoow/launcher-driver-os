package com.rustcar.launcher;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.os.Build;

import java.io.File;
import java.util.Locale;

/**
 * Hardware RAM profile & MediaCodecList video decoder capability auto-detector (API 25+).
 *
 * Detects:
 * 1. Device RAM via ActivityManager.MemoryInfo & isLowRamDevice():
 *    - Low-RAM (<= 1200MB or isLowRamDevice): 30 FPS default, 0.25x GL scale, RGB_565 (5-6-5-0), Auto video 360p, onStop teardown.
 *    - Standard (1201..3499MB): 60 FPS default, 0.50x GL scale, RGB_888 (8-8-8-0), Auto video 720p.
 *    - High-RAM (>= 3500MB, i.e., 4GB+ head units): 60 FPS default, 0.50x GL scale, RGB_888, Auto video 1080p (capped by HW decode).
 * 2. Max Hardware Video Decoder Resolution via MediaCodecList(REGULAR_CODECS) + VideoCapabilities.isSizeSupported():
 *    - Queries real H.264 (AVC) and H.265 (HEVC) hardware decoders up to 4K (3840x2160).
 *
 * Source: https://developer.android.com/reference/android/media/MediaCodecList
 */
public final class WallpaperProfileManager {

    public static final int SOURCE_SHADER = 0;
    public static final int SOURCE_VIDEO = 1;

    public static final int RES_AUTO = 0;
    public static final int RES_ORIGINAL = 1;
    public static final int RES_360P = 2;
    public static final int RES_480P = 3;
    public static final int RES_720P = 4;
    public static final int RES_1080P = 5;
    public static final int RES_4K = 6;

    private static final long LOW_RAM_THRESHOLD_MB = 1200L;
    // 4GB Android devices report ~3600–3950MB usable totalMem after kernel/GPU carveouts
    private static final long HIGH_RAM_4GB_THRESHOLD_MB = 3500L;

    private static final String PREFS_NAME = "driveos_live_wallpaper_prefs";
    private static final String KEY_ENABLED = "live_wp_enabled";
    private static final String KEY_SOURCE = "live_wp_source";
    private static final String KEY_FPS = "live_wp_fps";
    private static final String KEY_RES = "live_wp_res";

    public static final class Profile {
        public final long totalRamMb;
        public final boolean isLowRam;
        public final int defaultFps;
        public final float glResolutionScale;
        public final boolean useRgb565;
        public final int videoWidth;
        public final int videoHeight;
        public final int videoFps;
        public final int videoBitrate;
        public final String autoResLabel;
        public final int maxHwDecodeWidth;
        public final int maxHwDecodeHeight;
        public final String maxHwDecodeLabel;
        public final boolean supportsHevcHwDecode;
        public final int maxHevcDecodeWidth;
        public final int maxHevcDecodeHeight;
        public final boolean destroyOnStop;
        public final String shortLabel;

        Profile(long totalRamMb,
                boolean isLowRam,
                int defaultFps,
                float glResolutionScale,
                boolean useRgb565,
                int videoWidth,
                int videoHeight,
                int videoFps,
                int videoBitrate,
                String autoResLabel,
                int maxHwDecodeWidth,
                int maxHwDecodeHeight,
                String maxHwDecodeLabel,
                boolean supportsHevcHwDecode,
                int maxHevcDecodeWidth,
                int maxHevcDecodeHeight,
                boolean destroyOnStop,
                String shortLabel) {
            this.totalRamMb = totalRamMb;
            this.isLowRam = isLowRam;
            this.defaultFps = defaultFps;
            this.glResolutionScale = glResolutionScale;
            this.useRgb565 = useRgb565;
            this.videoWidth = videoWidth;
            this.videoHeight = videoHeight;
            this.videoFps = videoFps;
            this.videoBitrate = videoBitrate;
            this.autoResLabel = autoResLabel;
            this.maxHwDecodeWidth = maxHwDecodeWidth;
            this.maxHwDecodeHeight = maxHwDecodeHeight;
            this.maxHwDecodeLabel = maxHwDecodeLabel;
            this.supportsHevcHwDecode = supportsHevcHwDecode;
            this.maxHevcDecodeWidth = maxHevcDecodeWidth;
            this.maxHevcDecodeHeight = maxHevcDecodeHeight;
            this.destroyOnStop = destroyOnStop;
            this.shortLabel = shortLabel;
        }

        public boolean isHwDecodeSupported(int width, int height, String mime) {
            int longSide = Math.max(width, height);
            int shortSide = Math.min(width, height);
            if (MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(mime)) {
                return supportsHevcHwDecode
                        && longSide <= maxHevcDecodeWidth
                        && shortSide <= maxHevcDecodeHeight;
            }
            return longSide <= maxHwDecodeWidth && shortSide <= maxHwDecodeHeight;
        }

        public int[] resolvePresetTarget(int resPreset) {
            switch (resPreset) {
                case RES_360P:
                    return new int[]{640, 360, 900_000, isLowRam ? 24 : 30};
                case RES_480P:
                    return new int[]{854, 480, 1_400_000, 30};
                case RES_720P:
                    return new int[]{1280, 720, 2_500_000, 30};
                case RES_1080P:
                    return new int[]{1920, 1080, 5_000_000, 30};
                case RES_4K:
                    return new int[]{3840, 2160, 12_000_000, 30};
                case RES_AUTO:
                default:
                    return new int[]{videoWidth, videoHeight, videoBitrate, videoFps};
            }
        }

        public int[] safeDownscaleDims() {
            if (isLowRam) {
                return new int[]{640, 360, 900_000, 24};
            }
            int w = Math.min(maxHwDecodeWidth, 1920);
            int h = Math.min(maxHwDecodeHeight, 1080);
            if (maxHwDecodeHeight >= 2160 && totalRamMb >= HIGH_RAM_4GB_THRESHOLD_MB) {
                w = 1920;
                h = 1080;
            }
            if (h >= 1080 && totalRamMb >= HIGH_RAM_4GB_THRESHOLD_MB) {
                return new int[]{1920, 1080, 5_000_000, 30};
            }
            if (h >= 720) {
                return new int[]{1280, 720, 2_500_000, 30};
            }
            if (h >= 480) {
                return new int[]{854, 480, 1_400_000, 30};
            }
            return new int[]{640, 360, 900_000, 24};
        }

        public String safeDownscaleLabel() {
            int[] d = safeDownscaleDims();
            return resolutionHeightLabel(d[1]);
        }
    }

    private WallpaperProfileManager() {}

    public static Profile detect(Context context) {
        long totalRamMb = 1024L;
        boolean lowRamFlag = false;
        try {
            ActivityManager am = (ActivityManager) context.getApplicationContext()
                    .getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
                am.getMemoryInfo(mi);
                if (mi.totalMem > 0L) {
                    totalRamMb = mi.totalMem / (1024L * 1024L);
                }
                lowRamFlag = am.isLowRamDevice();
            }
        } catch (Throwable ignored) {}

        int[] avcMax = detectMaxHwDecoderSize(MediaFormat.MIMETYPE_VIDEO_AVC);
        int[] hevcMax = detectMaxHwDecoderSize(MediaFormat.MIMETYPE_VIDEO_HEVC);

        int maxHwW = Math.max(avcMax[0], hevcMax[0]);
        int maxHwH = Math.max(avcMax[1], hevcMax[1]);
        if (maxHwW <= 0 || maxHwH <= 0) {
            // Conservative fallback if OEM codec list fails
            maxHwW = 1280;
            maxHwH = 720;
        }
        String maxHwLabel = resolutionHeightLabel(maxHwH);
        boolean hasHevcHw = hevcMax[0] >= 640 && hevcMax[1] >= 360;

        boolean isLowRam = lowRamFlag || totalRamMb <= LOW_RAM_THRESHOLD_MB;
        if (isLowRam) {
            String label = "Low-RAM (" + formatRam(totalRamMb) + ") | Max HW: " + maxHwLabel;
            return new Profile(
                    totalRamMb,
                    true,
                    30,
                    0.25f,
                    true,
                    640,
                    360,
                    24,
                    900_000,
                    "360p",
                    maxHwW,
                    maxHwH,
                    maxHwLabel,
                    hasHevcHw,
                    hevcMax[0],
                    hevcMax[1],
                    true,
                    label
            );
        }

        // Standard (> 1200MB): 1080p if >= 4GB RAM and HW decoder supports 1080p, otherwise 720p
        boolean use1080pAuto = (totalRamMb >= HIGH_RAM_4GB_THRESHOLD_MB) && (maxHwH >= 1080);
        int autoW = use1080pAuto ? 1920 : Math.min(1280, maxHwW);
        int autoH = use1080pAuto ? 1080 : Math.min(720, maxHwH);
        int autoBr = use1080pAuto ? 5_000_000 : 2_500_000;
        String autoLbl = resolutionHeightLabel(autoH);
        String label = "Standard (" + formatRam(totalRamMb) + ") | Max HW: " + maxHwLabel;

        return new Profile(
                totalRamMb,
                false,
                60,
                0.50f,
                false,
                autoW,
                autoH,
                30,
                autoBr,
                autoLbl,
                maxHwW,
                maxHwH,
                maxHwLabel,
                hasHevcHw,
                hevcMax[0],
                hevcMax[1],
                false,
                label
        );
    }

    private static int[] detectMaxHwDecoderSize(String targetMime) {
        final int[][] tiers = {
                {3840, 2160},
                {1920, 1080},
                {1280, 720},
                {854, 480},
                {640, 360}
        };
        int bestW = 0;
        int bestH = 0;
        try {
            MediaCodecList list = new MediaCodecList(MediaCodecList.REGULAR_CODECS);
            MediaCodecInfo[] infos = list.getCodecInfos();
            if (infos == null) return new int[]{0, 0};
            for (MediaCodecInfo info : infos) {
                if (info == null || info.isEncoder()) continue;
                if (!isHardwareDecoder(info)) continue;
                String[] types = info.getSupportedTypes();
                if (types == null) continue;
                for (String t : types) {
                    if (!targetMime.equalsIgnoreCase(t)) continue;
                    try {
                        MediaCodecInfo.CodecCapabilities caps = info.getCapabilitiesForType(t);
                        MediaCodecInfo.VideoCapabilities vc = (caps != null) ? caps.getVideoCapabilities() : null;
                        if (vc == null) continue;
                        for (int[] tier : tiers) {
                            if (tier[1] <= bestH) break;
                            if (vc.isSizeSupported(tier[0], tier[1]) || vc.isSizeSupported(tier[1], tier[0])) {
                                bestW = tier[0];
                                bestH = tier[1];
                                break;
                            }
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {}
        return new int[]{bestW, bestH};
    }

    private static boolean isHardwareDecoder(MediaCodecInfo info) {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                return info.isHardwareAccelerated() && !info.isSoftwareOnly();
            } catch (Throwable ignored) {}
        }
        String name = (info.getName() != null) ? info.getName().toLowerCase(Locale.US) : "";
        if (name.isEmpty()) return false;
        if (name.startsWith("omx.google.")
                || name.startsWith("c2.android.")
                || name.startsWith("omx.ffmpeg.")
                || name.contains(".sw.")
                || name.contains("software")) {
            return false;
        }
        return true;
    }

    public static String resolutionHeightLabel(int height) {
        if (height >= 2100) return "4K";
        if (height >= 1000) return "1080p";
        if (height >= 700) return "720p";
        if (height >= 460) return "480p";
        return "360p";
    }

    public static String presetShortLabel(int resPreset) {
        switch (resPreset) {
            case RES_ORIGINAL: return "Original";
            case RES_360P: return "360p";
            case RES_480P: return "480p";
            case RES_720P: return "720p";
            case RES_1080P: return "1080p";
            case RES_4K: return "4K";
            case RES_AUTO:
            default: return "Auto";
        }
    }

    private static String formatRam(long mb) {
        if (mb < 1024L) {
            return mb + "MB";
        }
        double gb = mb / 1024.0;
        if (gb < 1.95) {
            return String.format(Locale.US, "%.1fGB", gb);
        }
        return Math.round(gb) + "GB";
    }

    public static File getOptimizedVideoFile(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), "live_wp_video.mp4");
    }

    public static File getThumbnailFile(Context context) {
        return new File(context.getApplicationContext().getFilesDir(), "live_wp_thumb.jpg");
    }

    public static boolean hasOptimizedVideo(Context context) {
        File f = getOptimizedVideoFile(context);
        return f.isFile() && f.length() > 4096L;
    }

    public static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    public static void saveState(Context context, boolean enabled, int source, int fps, int resPreset) {
        try {
            prefs(context).edit()
                    .putBoolean(KEY_ENABLED, enabled)
                    .putInt(KEY_SOURCE, source == SOURCE_VIDEO ? SOURCE_VIDEO : SOURCE_SHADER)
                    .putInt(KEY_FPS, fps <= 30 ? 30 : 60)
                    .putInt(KEY_RES, Math.max(RES_AUTO, Math.min(RES_4K, resPreset)))
                    .apply();
        } catch (Throwable ignored) {}
    }

    public static boolean loadEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ENABLED, false);
    }

    public static int loadSource(Context context) {
        return prefs(context).getInt(KEY_SOURCE, SOURCE_SHADER);
    }

    public static int loadFps(Context context, Profile profile) {
        int def = (profile != null) ? profile.defaultFps : 30;
        int saved = prefs(context).getInt(KEY_FPS, def);
        return (saved == 30 || saved == 60) ? saved : def;
    }

    public static int loadResPreset(Context context) {
        int saved = prefs(context).getInt(KEY_RES, RES_AUTO);
        return (saved >= RES_AUTO && saved <= RES_4K) ? saved : RES_AUTO;
    }
}
