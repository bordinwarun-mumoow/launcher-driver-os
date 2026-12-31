package com.rustcar.launcher;

import android.annotation.TargetApi;
import android.media.audiofx.DynamicsProcessing;

/**
 * True Stereo 13-band Graphic EQ Engine for Android 9+ (API 28+) using DynamicsProcessing.
 * Isolated in its own class so Android 7.1-8.1 (API 25-27) ART never resolves API 28 symbols.
 *
 * v1.3.5 H2 Acoustic & Buffer Tuning (Both Car Stereo + Standard Android):
 *   - 40ms preferred audio frame buffer/delay (`setPreferredFrameDuration(40f)`, fallback 20ms -> default):
 *     4x larger STFT processing buffer (~25 Hz bin step vs stock 10ms ~86-100 Hz) eliminates hollow,
 *     phase-smeared / blurry sound ("เสียงพร่าๆ โปร่งๆ") and tightens 50Hz-200Hz bass focus.
 *   - 0.0 dB headroom (NO negative preamp cut when raising Bass Boost or EQ bands -> overall loudness
 *     never drops!).
 *   - 0.0 dB Peak Limiter (`threshold = 0.0f dB`, `ratio = 20.0f`, `attack = 5.0ms`, `release = 160ms`,
 *     linked stereo `linkGroup = 0`) catches only float32 peaks crossing 0 dBFS cleanly at the ceiling
 *     while keeping full vocal & mid-range volume intact.
 *
 * Exact 13 target center frequencies:
 *   50Hz, 80Hz, 125Hz, 200Hz, 315Hz, 630Hz, 1kHz, 1.6kHz, 2.5kHz, 4kHz, 6.3kHz, 10kHz, 16kHz
 */
@TargetApi(28)
final class Api28EqHelper {

    static final int BAND_COUNT = 13;

    private static final float[] CUTOFFS_HZ = {
            63f, 100f, 158f, 251f, 445f, 794f, 1265f,
            2000f, 3162f, 5020f, 7937f, 12649f, 20000f
    };

    // Deeper STFT processing buffer durations (ms) tried in priority order for crisp, focused sound
    private static final float[] PREFERRED_BUFFER_MS = { 40.0f, 20.0f, 0.0f };

    private final DynamicsProcessing dp;
    private final DynamicsProcessing.Eq postEq;
    private float overVolGainDb = 0f;

    private Api28EqHelper(DynamicsProcessing dp, DynamicsProcessing.Eq postEq) {
        this.dp = dp;
        this.postEq = postEq;
    }

    static Api28EqHelper tryCreate(boolean carStereoMode) {
        for (float frameMs : PREFERRED_BUFFER_MS) {
            Api28EqHelper helper = tryCreateWithFrameDuration(frameMs);
            if (helper != null) {
                return helper;
            }
        }
        return null;
    }

    private static Api28EqHelper tryCreateWithFrameDuration(float frameDurationMs) {
        try {
            DynamicsProcessing.Config.Builder builder = new DynamicsProcessing.Config.Builder(
                    DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                    2,
                    false, 0,
                    false, 0,
                    true, BAND_COUNT,
                    true);

            if (frameDurationMs > 0f) {
                builder.setPreferredFrameDuration(frameDurationMs);
            }

            DynamicsProcessing.Eq postEq = new DynamicsProcessing.Eq(true, true, BAND_COUNT);
            for (int i = 0; i < BAND_COUNT; i++) {
                DynamicsProcessing.EqBand band = postEq.getBand(i);
                band.setEnabled(true);
                band.setCutoffFrequency(CUTOFFS_HZ[i]);
                band.setGain(0f);
            }
            builder.setPostEqAllChannelsTo(postEq);

            // 0.0 dB Peak Limiter ceiling: preserves 100% loudness below 0 dBFS while catching
            // only float32 peaks that cross 0 dBFS with smooth 5ms/160ms stereo-linked limiting.
            DynamicsProcessing.Limiter limiter = new DynamicsProcessing.Limiter(
                    true, true, 0, 5.0f, 160.0f, 20.0f, 0.0f, 0.0f);
            builder.setLimiterAllChannelsTo(limiter);

            DynamicsProcessing dp = new DynamicsProcessing(0, 0, builder.build());
            dp.setInputGainAllChannelsTo(0.0f);
            dp.setEnabled(true);
            return new Api28EqHelper(dp, postEq);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Applies 13-band gains + rich low-shelf Bass Boost at 0.0 dB headroom (zero volume drop!)
     * feeding cleanly into the 0.0 dB stereo-linked peak limiter.
     */
    void applyGainsAndBass(float[] gainsDb, int bassPct) {
        if (dp == null || postEq == null || gainsDb == null || gainsDb.length < BAND_COUNT) return;
        try {
            int clampedBass = Math.max(0, Math.min(100, bassPct));
            for (int i = 0; i < BAND_COUNT; i++) {
                float db = gainsDb[i];
                // Warm musical low-shelf Bass Boost integrated cleanly into Post-EQ (up to +6.0 dB at 100%)
                if (clampedBass > 0) {
                    if (i == 0) db += clampedBass * 0.060f;      // 50Hz
                    else if (i == 1) db += clampedBass * 0.050f; // 80Hz
                    else if (i == 2) db += clampedBass * 0.030f; // 125Hz
                    else if (i == 3) db += clampedBass * 0.010f; // 200Hz
                }
                db = Math.max(-12.0f, Math.min(12.0f, db));
                postEq.getBand(i).setGain(db);
            }
            dp.setInputGainAllChannelsTo(overVolGainDb);
            dp.setPostEqAllChannelsTo(postEq);
        } catch (Throwable ignored) {}
    }

    /**
     * Applies Over-Volume input gain (0..+12 dB) cleanly ahead of the 0.0 dB peak limiter.
     */
    boolean setInputGainDb(float gainDb) {
        if (dp == null) return false;
        try {
            overVolGainDb = Math.max(0f, Math.min(12f, gainDb));
            dp.setInputGainAllChannelsTo(overVolGainDb);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    void release() {
        try {
            if (dp != null) {
                try { dp.setEnabled(false); } catch (Throwable ignored) {}
                dp.release();
            }
        } catch (Throwable ignored) {}
    }
}
