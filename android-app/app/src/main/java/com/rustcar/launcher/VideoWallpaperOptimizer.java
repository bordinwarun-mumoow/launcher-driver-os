package com.rustcar.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.SurfaceTexture;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.Surface;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Zero-FFmpeg hardware-accelerated Video Wallpaper Optimizer (360p – 4K & Original Fast-Path).
 *
 * Smart Processing & Safety Rules (API 25+):
 * 1. Always strips audio track 100% (zero audio decode/mux, never steals AudioFocus)
 * 2. Strict No-Upscaling: never upscales above the source video's native resolution
 * 3. Hardware Decoder Capability & Low-RAM Inspection: warns before applying 1080p/4K/high-res
 *    videos exceeding MediaCodecList hardware limits or <= 1200MB RAM
 * 4. Instant Lossless Fast-Path for Original (or target == source): remuxes compatible H.264/HEVC
 *    video track directly without re-encoding (100% original quality, near-instant processing)
 * 5. Adaptive H.264 Profile/Level transcode (Baseline L3.1 <= 720p, Main L4.0 1080p, High L5.1 4K)
 * 6. Saves optimized MP4 to context.filesDir & caches first-frame JPEG behind SurfaceView
 */
public final class VideoWallpaperOptimizer {

    public static final long MAX_DURATION_MS = 30_000L;
    private static final long MAX_DURATION_US = MAX_DURATION_MS * 1000L;
    private static final int EGL_RECORDABLE_ANDROID = 0x3142;

    public static final class VideoInspection {
        public final long durationMs;
        public final int sourceW;
        public final int sourceH;
        public final int rotation;
        public final String videoMime;
        public final int effW;
        public final int effH;
        public final boolean fastPathRemux;
        public final boolean exceedsHwDecode;
        public final boolean lowRamRisk;
        public final String safeDownscaleLabel;
        public final String targetDesc;

        VideoInspection(long durationMs,
                        int sourceW,
                        int sourceH,
                        int rotation,
                        String videoMime,
                        int effW,
                        int effH,
                        boolean fastPathRemux,
                        boolean exceedsHwDecode,
                        boolean lowRamRisk,
                        String safeDownscaleLabel,
                        String targetDesc) {
            this.durationMs = durationMs;
            this.sourceW = sourceW;
            this.sourceH = sourceH;
            this.rotation = rotation;
            this.videoMime = videoMime;
            this.effW = effW;
            this.effH = effH;
            this.fastPathRemux = fastPathRemux;
            this.exceedsHwDecode = exceedsHwDecode;
            this.lowRamRisk = lowRamRisk;
            this.safeDownscaleLabel = safeDownscaleLabel;
            this.targetDesc = targetDesc;
        }

        public boolean needsSafetyWarning() {
            return exceedsHwDecode || lowRamRisk;
        }
    }

    public interface InspectCallback {
        void onInspected(VideoInspection inspection);
        void onError(String message);
    }

    public interface ProgressCallback {
        void onProgress(int percent, String statusText);
        void onCompleted(boolean trimmedTo30s, boolean usedFastPath, String resultLabel);
        void onError(String message);
    }

    private VideoWallpaperOptimizer() {}

    /**
     * Quickly inspects the selected video's resolution, codec, and safety against
     * MediaCodecList hardware decoder capabilities before starting optimization.
     */
    public static void inspectAsync(
            final Context context,
            final Uri sourceUri,
            final WallpaperProfileManager.Profile profile,
            final int resPreset,
            final InspectCallback callback) {
        final Context appCtx = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            try {
                VideoInspection insp = inspectSync(appCtx, sourceUri, profile, resPreset);
                callback.onInspected(insp);
            } catch (Throwable e) {
                String msg = (e.getMessage() != null && !e.getMessage().trim().isEmpty())
                        ? e.getMessage().trim()
                        : "Unable to read selected video";
                callback.onError(msg);
            }
        }, "DriveOS-VidInspect");
        worker.start();
    }

    private static VideoInspection inspectSync(
            Context ctx,
            Uri uri,
            WallpaperProfileManager.Profile profile,
            int resPreset) throws IOException {
        long durationMs = 0L;
        int metaW = 0;
        int metaH = 0;
        int rotation = 0;
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(ctx, uri);
            durationMs = parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0L);
            metaW = (int) parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 0L);
            metaH = (int) parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 0L);
            rotation = (int) parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0L);
        } finally {
            try { retriever.release(); } catch (Throwable ignored) {}
        }

        String videoMime = MediaFormat.MIMETYPE_VIDEO_AVC;
        int rawW = metaW;
        int rawH = metaH;
        MediaExtractor extractor = new MediaExtractor();
        try {
            extractor.setDataSource(ctx, uri, null);
            int vt = findVideoTrack(extractor);
            if (vt < 0) throw new IOException("No video track found in selected file");
            MediaFormat fmt = extractor.getTrackFormat(vt);
            String m = fmt.getString(MediaFormat.KEY_MIME);
            if (m != null && !m.isEmpty()) videoMime = m;
            if (fmt.containsKey(MediaFormat.KEY_WIDTH)) rawW = fmt.getInteger(MediaFormat.KEY_WIDTH);
            if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) rawH = fmt.getInteger(MediaFormat.KEY_HEIGHT);
        } finally {
            try { extractor.release(); } catch (Throwable ignored) {}
        }

        if (rawW <= 0) rawW = 1280;
        if (rawH <= 0) rawH = 720;
        int normRot = ((rotation % 360) + 360) % 360;
        int dispW = (normRot == 90 || normRot == 270) ? rawH : rawW;
        int dispH = (normRot == 90 || normRot == 270) ? rawW : rawH;

        int effW;
        int effH;
        boolean fastPath;
        boolean compatibleStream = isFastPathCompatibleStream(videoMime, dispW, dispH, profile);

        if (resPreset == WallpaperProfileManager.RES_ORIGINAL) {
            effW = dispW;
            effH = dispH;
            fastPath = compatibleStream;
        } else {
            int[] target = profile.resolvePresetTarget(resPreset);
            // STRICT NO-UPSCALING: if source already fits inside target box, keep source dims!
            if (fitsWithoutUpscaling(dispW, dispH, target[0], target[1])) {
                effW = dispW;
                effH = dispH;
                fastPath = compatibleStream;
            } else {
                int[] scaled = computeScaledEvenDims(dispW, dispH, target[0], target[1]);
                effW = scaled[0];
                effH = scaled[1];
                fastPath = false;
            }
        }

        String decodeMime = fastPath ? videoMime : MediaFormat.MIMETYPE_VIDEO_AVC;
        boolean exceedsHw = !profile.isHwDecodeSupported(effW, effH, decodeMime);
        // Warn on Low-RAM (<=1200MB) devices whenever effective video is >= 720p (long side >= 1200)
        boolean lowRamRisk = profile.isLowRam && (Math.max(effW, effH) >= 1200);
        String targetDesc = effW + "x" + effH + (fastPath ? " (Original Fast-Path)" : "");

        return new VideoInspection(
                durationMs, dispW, dispH, normRot, videoMime,
                effW, effH, fastPath, exceedsHw, lowRamRisk,
                profile.safeDownscaleLabel(), targetDesc);
    }

    public static void optimizeAsync(
            final Context context,
            final Uri sourceUri,
            final WallpaperProfileManager.Profile profile,
            final int resPreset,
            final boolean forceSafeDownscale,
            final AtomicBoolean cancelled,
            final ProgressCallback callback) {
        final Context appCtx = context.getApplicationContext();
        Thread worker = new Thread(() -> {
            try {
                runOptimize(appCtx, sourceUri, profile, resPreset, forceSafeDownscale, cancelled, callback);
            } catch (Throwable e) {
                if (!cancelled.get()) {
                    String msg = (e.getMessage() != null && !e.getMessage().trim().isEmpty())
                            ? e.getMessage().trim()
                            : "Video optimization failed";
                    callback.onError(msg);
                }
            }
        }, "DriveOS-VideoOpt");
        worker.setPriority(Thread.NORM_PRIORITY - 1);
        worker.start();
    }

    private static void runOptimize(
            Context ctx,
            Uri uri,
            WallpaperProfileManager.Profile profile,
            int resPreset,
            boolean forceSafeDownscale,
            AtomicBoolean cancelled,
            ProgressCallback cb) throws Exception {
        cb.onProgress(2, "Analyzing video...");

        long durationMs = 0L;
        int metaW = 0;
        int metaH = 0;
        int rotation = 0;
        Bitmap firstFrame = null;

        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(ctx, uri);
            durationMs = parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION), 0L);
            metaW = (int) parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH), 0L);
            metaH = (int) parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT), 0L);
            rotation = (int) parseLongSafe(retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION), 0L);
            firstFrame = retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
            if (firstFrame == null) {
                firstFrame = retriever.getFrameAtTime(-1L);
            }
        } finally {
            try { retriever.release(); } catch (Throwable ignored) {}
        }

        if (cancelled.get()) return;

        boolean trimmed = durationMs > MAX_DURATION_MS;
        long effectiveDurationUs = (durationMs > 0L)
                ? Math.min(durationMs * 1000L, MAX_DURATION_US)
                : MAX_DURATION_US;

        // 1. Save lightweight cached first-frame JPEG (capped to 640x360 Low-RAM / 1280x720 Standard)
        File thumbFile = WallpaperProfileManager.getThumbnailFile(ctx);
        if (firstFrame != null) {
            int thumbMaxW = profile.isLowRam ? 640 : 1280;
            int thumbMaxH = profile.isLowRam ? 360 : 720;
            saveThumbnailAtomic(firstFrame, thumbFile, thumbMaxW, thumbMaxH);
            firstFrame.recycle();
        }

        if (cancelled.get()) return;

        // Inspect track format to decide Fast-Path Remux vs Hardware MediaCodec Transcode
        String videoMime = MediaFormat.MIMETYPE_VIDEO_AVC;
        int rawW = metaW;
        int rawH = metaH;
        MediaExtractor probe = new MediaExtractor();
        try {
            probe.setDataSource(ctx, uri, null);
            int vt = findVideoTrack(probe);
            if (vt < 0) throw new IOException("No video track found in selected file");
            MediaFormat fmt = probe.getTrackFormat(vt);
            String m = fmt.getString(MediaFormat.KEY_MIME);
            if (m != null && !m.isEmpty()) videoMime = m;
            if (fmt.containsKey(MediaFormat.KEY_WIDTH)) rawW = fmt.getInteger(MediaFormat.KEY_WIDTH);
            if (fmt.containsKey(MediaFormat.KEY_HEIGHT)) rawH = fmt.getInteger(MediaFormat.KEY_HEIGHT);
        } finally {
            try { probe.release(); } catch (Throwable ignored) {}
        }
        if (rawW <= 0) rawW = 1280;
        if (rawH <= 0) rawH = 720;
        int normRot = ((rotation % 360) + 360) % 360;
        int dispW = (normRot == 90 || normRot == 270) ? rawH : rawW;
        int dispH = (normRot == 90 || normRot == 270) ? rawW : rawH;

        int[] targetSpec;
        if (forceSafeDownscale) {
            targetSpec = profile.safeDownscaleDims();
        } else if (resPreset == WallpaperProfileManager.RES_ORIGINAL) {
            targetSpec = new int[]{dispW, dispH, bitrateForDims(dispW, dispH), 30};
        } else {
            targetSpec = profile.resolvePresetTarget(resPreset);
        }

        boolean noDownscaleNeeded = !forceSafeDownscale
                && (resPreset == WallpaperProfileManager.RES_ORIGINAL
                || fitsWithoutUpscaling(dispW, dispH, targetSpec[0], targetSpec[1]));
        boolean compatibleStream = isFastPathCompatibleStream(videoMime, dispW, dispH, profile);
        boolean useFastPath = noDownscaleNeeded && compatibleStream;

        File outFile = WallpaperProfileManager.getOptimizedVideoFile(ctx);
        File tmpFile = new File(ctx.getFilesDir(), "live_wp_video.mp4.tmp");
        if (tmpFile.exists()) tmpFile.delete();

        String resultLabel;
        if (useFastPath) {
            resultLabel = dispW + "x" + dispH + " Original";
            cb.onProgress(15, "Fast-path remux (" + resultLabel + ", stripping audio)...");
            remuxVideoOnlyFastPath(ctx, uri, tmpFile, normRot, effectiveDurationUs, cancelled, cb);
        } else {
            int[] outDims = fitsWithoutUpscaling(dispW, dispH, targetSpec[0], targetSpec[1])
                    ? alignEvenDimsNoUpscale(dispW, dispH)
                    : computeScaledEvenDims(dispW, dispH, targetSpec[0], targetSpec[1]);
            int outW = outDims[0];
            int outH = outDims[1];
            int outBitrate = Math.min(targetSpec[2], bitrateForDims(outW, outH));
            int outFps = targetSpec[3];
            resultLabel = outW + "x" + outH + " (" + WallpaperProfileManager.resolutionHeightLabel(Math.min(outW, outH)) + ")";
            String baseMsg = trimmed
                    ? ("Trimming >30s & optimizing " + resultLabel + "...")
                    : ("Optimizing " + resultLabel + " (audio stripped)...");
            cb.onProgress(8, baseMsg);

            try {
                transcodeHardwareSurface(
                        ctx, uri, tmpFile, outW, outH, outBitrate, outFps, normRot,
                        effectiveDurationUs, baseMsg, cancelled, cb);
            } catch (Throwable transcodeErr) {
                if (cancelled.get()) {
                    if (tmpFile.exists()) tmpFile.delete();
                    return;
                }
                if (tmpFile.exists()) tmpFile.delete();
                cb.onProgress(20, "Using direct video-only remux fallback...");
                remuxVideoOnlyFastPath(ctx, uri, tmpFile, normRot, effectiveDurationUs, cancelled, cb);
                useFastPath = true;
                resultLabel = dispW + "x" + dispH + " Direct";
            }
        }

        if (cancelled.get()) {
            if (tmpFile.exists()) tmpFile.delete();
            return;
        }
        if (!tmpFile.isFile() || tmpFile.length() < 4096L) {
            if (tmpFile.exists()) tmpFile.delete();
            throw new IOException("Optimized video output was empty");
        }
        if (outFile.exists() && !outFile.delete()) {
            // Best-effort replace
        }
        if (!tmpFile.renameTo(outFile)) {
            if (tmpFile.exists()) tmpFile.delete();
            throw new IOException("Failed to save optimized video");
        }

        cb.onProgress(100, "Saved " + resultLabel);
        cb.onCompleted(trimmed, useFastPath, resultLabel);
    }

    private static boolean isFastPathCompatibleStream(
            String mime, int dispW, int dispH, WallpaperProfileManager.Profile profile) {
        if (MediaFormat.MIMETYPE_VIDEO_AVC.equalsIgnoreCase(mime)) {
            return true;
        }
        if (MediaFormat.MIMETYPE_VIDEO_HEVC.equalsIgnoreCase(mime)) {
            return profile.supportsHevcHwDecode
                    && Math.max(dispW, dispH) <= profile.maxHevcDecodeWidth;
        }
        return false;
    }

    private static boolean fitsWithoutUpscaling(int srcW, int srcH, int targetW, int targetH) {
        int srcLong = Math.max(srcW, srcH);
        int srcShort = Math.min(srcW, srcH);
        int tgtLong = Math.max(targetW, targetH);
        int tgtShort = Math.min(targetW, targetH);
        return srcLong <= tgtLong && srcShort <= tgtShort;
    }

    private static int bitrateForDims(int w, int h) {
        int shortSide = Math.min(w, h);
        if (shortSide >= 2000) return 12_000_000;
        if (shortSide >= 1000) return 5_000_000;
        if (shortSide >= 680) return 2_500_000;
        if (shortSide >= 460) return 1_400_000;
        return 900_000;
    }

    private static void transcodeHardwareSurface(
            Context ctx,
            Uri uri,
            File tmpOut,
            int outW,
            int outH,
            int bitrate,
            int maxTargetFps,
            int normRot,
            long maxDurationUs,
            String statusPrefix,
            AtomicBoolean cancelled,
            ProgressCallback cb) throws Exception {

        MediaExtractor extractor = new MediaExtractor();
        MediaCodec decoder = null;
        MediaCodec encoder = null;
        MediaMuxer muxer = null;
        Surface encoderInputSurface = null;
        Surface decoderOutputSurface = null;
        SurfaceTexture surfaceTexture = null;
        HandlerThread frameThread = null;
        GlTranscodeSurface gl = null;
        boolean muxerStarted = false;

        try {
            extractor.setDataSource(ctx, uri, null);
            int videoTrack = findVideoTrack(extractor);
            if (videoTrack < 0) {
                throw new IOException("No video track found in selected file");
            }
            extractor.selectTrack(videoTrack);
            MediaFormat srcFormat = extractor.getTrackFormat(videoTrack);
            String srcMime = srcFormat.getString(MediaFormat.KEY_MIME);
            if (srcMime == null || !srcMime.startsWith("video/")) {
                throw new IOException("Unsupported video format");
            }

            int targetFps = maxTargetFps;
            if (srcFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
                try {
                    int srcFps = srcFormat.getInteger(MediaFormat.KEY_FRAME_RATE);
                    if (srcFps >= 15 && srcFps < targetFps) {
                        targetFps = srcFps;
                    }
                } catch (Throwable ignored) {}
            }

            // Configure H.264 hardware encoder with resolution-appropriate AVC Profile & Level
            encoder = configureAvcEncoder(outW, outH, bitrate, targetFps);
            encoderInputSurface = encoder.createInputSurface();
            encoder.start();

            gl = new GlTranscodeSurface(encoderInputSurface, outW, outH, normRot);

            frameThread = new HandlerThread("DriveOS-VidFrame");
            frameThread.start();
            Handler frameHandler = new Handler(frameThread.getLooper());
            final Object frameSync = new Object();
            final boolean[] frameReady = new boolean[]{false};

            surfaceTexture = new SurfaceTexture(gl.getExternalTexId());
            surfaceTexture.setOnFrameAvailableListener(st -> {
                synchronized (frameSync) {
                    frameReady[0] = true;
                    frameSync.notifyAll();
                }
            }, frameHandler);
            decoderOutputSurface = new Surface(surfaceTexture);

            decoder = MediaCodec.createDecoderByType(srcMime);
            decoder.configure(srcFormat, decoderOutputSurface, null, 0);
            decoder.start();

            muxer = new MediaMuxer(tmpOut.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            int muxerTrack = -1;

            MediaCodec.BufferInfo decInfo = new MediaCodec.BufferInfo();
            MediaCodec.BufferInfo encInfo = new MediaCodec.BufferInfo();
            boolean inputDone = false;
            boolean decoderDone = false;
            boolean encoderDone = false;
            long minFrameStepUs = (targetFps > 0) ? (1_000_000L / targetFps) : 33_333L;
            long lastEncodedPtsUs = Long.MIN_VALUE;
            long firstPtsUs = -1L;
            int lastReportedPct = 8;

            while (!encoderDone) {
                if (cancelled.get()) return;

                if (!inputDone) {
                    int inIdx = decoder.dequeueInputBuffer(10_000L);
                    if (inIdx >= 0) {
                        ByteBuffer inBuf = decoder.getInputBuffer(inIdx);
                        if (inBuf != null) {
                            int sampleSize = extractor.readSampleData(inBuf, 0);
                            long samplePtsUs = extractor.getSampleTime();
                            if (sampleSize < 0) {
                                decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                inputDone = true;
                            } else {
                                if (firstPtsUs < 0L && samplePtsUs >= 0L) {
                                    firstPtsUs = samplePtsUs;
                                }
                                long relPtsUs = (firstPtsUs >= 0L) ? Math.max(0L, samplePtsUs - firstPtsUs) : samplePtsUs;
                                if (relPtsUs > maxDurationUs) {
                                    decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                                    inputDone = true;
                                } else {
                                    decoder.queueInputBuffer(inIdx, 0, sampleSize, relPtsUs, 0);
                                    extractor.advance();
                                }
                            }
                        }
                    }
                }

                if (!decoderDone) {
                    int decStatus = decoder.dequeueOutputBuffer(decInfo, 10_000L);
                    if (decStatus >= 0) {
                        boolean isEos = (decInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                        boolean beyondTrim = decInfo.presentationTimeUs > maxDurationUs;
                        boolean renderFrame = (decInfo.size > 0) && !beyondTrim;
                        if (renderFrame && lastEncodedPtsUs != Long.MIN_VALUE
                                && (decInfo.presentationTimeUs - lastEncodedPtsUs) < (minFrameStepUs - 4_000L)) {
                            renderFrame = false;
                        }

                        if (renderFrame) {
                            synchronized (frameSync) {
                                frameReady[0] = false;
                            }
                        }
                        decoder.releaseOutputBuffer(decStatus, renderFrame);

                        if (renderFrame) {
                            boolean gotFrame = false;
                            synchronized (frameSync) {
                                long deadline = System.currentTimeMillis() + 2500L;
                                while (!frameReady[0]) {
                                    long rem = deadline - System.currentTimeMillis();
                                    if (rem <= 0L) break;
                                    frameSync.wait(rem);
                                }
                                gotFrame = frameReady[0];
                            }
                            if (gotFrame) {
                                surfaceTexture.updateTexImage();
                                gl.drawFrame(surfaceTexture, decInfo.presentationTimeUs * 1000L);
                                lastEncodedPtsUs = decInfo.presentationTimeUs;
                                if (maxDurationUs > 0L) {
                                    int pct = 10 + (int) Math.min(86L, (decInfo.presentationTimeUs * 86L) / maxDurationUs);
                                    if (pct >= lastReportedPct + 2) {
                                        lastReportedPct = pct;
                                        cb.onProgress(pct, statusPrefix);
                                    }
                                }
                            }
                        }

                        if (isEos || beyondTrim) {
                            decoderDone = true;
                            encoder.signalEndOfInputStream();
                        }
                    }
                }

                while (true) {
                    int encStatus = encoder.dequeueOutputBuffer(encInfo, decoderDone ? 10_000L : 0L);
                    if (encStatus == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        break;
                    } else if (encStatus == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            muxerTrack = muxer.addTrack(encoder.getOutputFormat());
                            muxer.start();
                            muxerStarted = true;
                        }
                    } else if (encStatus >= 0) {
                        ByteBuffer encBuf = encoder.getOutputBuffer(encStatus);
                        if (encBuf != null) {
                            if ((encInfo.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                encInfo.size = 0;
                            }
                            if (encInfo.size > 0 && muxerStarted) {
                                encBuf.position(encInfo.offset);
                                encBuf.limit(encInfo.offset + encInfo.size);
                                muxer.writeSampleData(muxerTrack, encBuf, encInfo);
                            }
                        }
                        encoder.releaseOutputBuffer(encStatus, false);
                        if ((encInfo.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            encoderDone = true;
                            break;
                        }
                    }
                }
            }
        } finally {
            if (decoder != null) {
                try { decoder.stop(); } catch (Throwable ignored) {}
                try { decoder.release(); } catch (Throwable ignored) {}
            }
            if (encoder != null) {
                try { encoder.stop(); } catch (Throwable ignored) {}
                try { encoder.release(); } catch (Throwable ignored) {}
            }
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop(); } catch (Throwable ignored) {}
                }
                try { muxer.release(); } catch (Throwable ignored) {}
            }
            try { extractor.release(); } catch (Throwable ignored) {}
            if (decoderOutputSurface != null) {
                try { decoderOutputSurface.release(); } catch (Throwable ignored) {}
            }
            if (surfaceTexture != null) {
                try { surfaceTexture.release(); } catch (Throwable ignored) {}
            }
            if (gl != null) {
                gl.release();
            }
            if (encoderInputSurface != null) {
                try { encoderInputSurface.release(); } catch (Throwable ignored) {}
            }
            if (frameThread != null) {
                try { frameThread.quitSafely(); } catch (Throwable ignored) {}
            }
        }
    }

    private static MediaCodec configureAvcEncoder(int width, int height, int bitrate, int fps) throws IOException {
        int shortSide = Math.min(width, height);
        int avcProfile;
        int avcLevel;
        if (shortSide >= 2000) {
            avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileHigh;
            avcLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel51;
        } else if (shortSide >= 1000) {
            avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileMain;
            avcLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel4;
        } else {
            avcProfile = MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline;
            avcLevel = MediaCodecInfo.CodecProfileLevel.AVCLevel31;
        }

        // Attempt 1: Explicit resolution-appropriate AVC Profile & Level
        MediaFormat fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
        fmt.setInteger(MediaFormat.KEY_PROFILE, avcProfile);
        fmt.setInteger(MediaFormat.KEY_LEVEL, avcLevel);

        MediaCodec codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        try {
            codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            return codec;
        } catch (Throwable ignored) {
            try { codec.release(); } catch (Throwable ignored2) {}
        }

        // Attempt 2: OMX fallback without explicit profile/level tags for vendor encoders
        MediaFormat fallbackFmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
        fallbackFmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
        fallbackFmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
        fallbackFmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
        fallbackFmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);

        MediaCodec fallbackCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
        fallbackCodec.configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
        return fallbackCodec;
    }

    /**
     * Lossless instant fast-path: strips audio track completely via MediaExtractor -> MediaMuxer
     * with ZERO video re-encoding (preserves 100% original 360p–4K quality).
     */
    private static void remuxVideoOnlyFastPath(
            Context ctx,
            Uri uri,
            File tmpOut,
            int rotation,
            long maxDurationUs,
            AtomicBoolean cancelled,
            ProgressCallback cb) throws Exception {
        MediaExtractor extractor = new MediaExtractor();
        MediaMuxer muxer = null;
        boolean started = false;
        try {
            extractor.setDataSource(ctx, uri, null);
            int videoTrack = findVideoTrack(extractor);
            if (videoTrack < 0) {
                throw new IOException("No video track found");
            }
            extractor.selectTrack(videoTrack);
            MediaFormat fmt = extractor.getTrackFormat(videoTrack);
            int maxInputSz = 1024 * 1024;
            if (fmt.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                try {
                    int hint = fmt.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE);
                    if (hint > maxInputSz && hint <= 8 * 1024 * 1024) {
                        maxInputSz = hint;
                    }
                } catch (Throwable ignored) {}
            }
            muxer = new MediaMuxer(tmpOut.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
            if (rotation == 90 || rotation == 180 || rotation == 270) {
                muxer.setOrientationHint(rotation);
            }
            int dstTrack = muxer.addTrack(fmt);
            muxer.start();
            started = true;

            ByteBuffer buf = ByteBuffer.allocate(maxInputSz);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long firstPts = -1L;
            int lastPct = 15;
            while (!cancelled.get()) {
                int n = extractor.readSampleData(buf, 0);
                if (n < 0) break;
                long pts = extractor.getSampleTime();
                if (firstPts < 0L && pts >= 0L) firstPts = pts;
                long relPts = (firstPts >= 0L) ? Math.max(0L, pts - firstPts) : pts;
                if (relPts > maxDurationUs) break;

                info.offset = 0;
                info.size = n;
                info.presentationTimeUs = relPts;
                info.flags = ((extractor.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0)
                        ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                muxer.writeSampleData(dstTrack, buf, info);
                extractor.advance();

                if (maxDurationUs > 0L) {
                    int pct = 15 + (int) Math.min(82L, (relPts * 82L) / maxDurationUs);
                    if (pct >= lastPct + 5) {
                        lastPct = pct;
                        cb.onProgress(pct, "Fast-path remux (100% original quality, audio stripped)...");
                    }
                }
            }
        } finally {
            if (muxer != null) {
                if (started) {
                    try { muxer.stop(); } catch (Throwable ignored) {}
                }
                try { muxer.release(); } catch (Throwable ignored) {}
            }
            try { extractor.release(); } catch (Throwable ignored) {}
        }
    }

    private static int findVideoTrack(MediaExtractor extractor) {
        int count = extractor.getTrackCount();
        for (int i = 0; i < count; i++) {
            MediaFormat f = extractor.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mime != null && mime.startsWith("video/")) {
                return i;
            }
        }
        return -1;
    }

    private static int[] alignEvenDimsNoUpscale(int srcW, int srcH) {
        int w = Math.max(160, (srcW / 16) * 16);
        int h = Math.max(160, (srcH / 16) * 16);
        return new int[]{w, h};
    }

    private static int[] computeScaledEvenDims(int srcW, int srcH, int maxW, int maxH) {
        // Respect orientation: match long-to-long & short-to-short so portrait 1080x1920 scales cleanly too
        boolean srcPortrait = srcH > srcW;
        int boxW = srcPortrait ? Math.min(maxW, maxH) : Math.max(maxW, maxH);
        int boxH = srcPortrait ? Math.max(maxW, maxH) : Math.min(maxW, maxH);
        float scale = Math.min((float) boxW / Math.max(1, srcW), (float) boxH / Math.max(1, srcH));
        if (scale > 1.0f) scale = 1.0f; // Strict no-upscaling guard
        int w = Math.max(160, (Math.round(srcW * scale) / 16) * 16);
        int h = Math.max(160, (Math.round(srcH * scale) / 16) * 16);
        return new int[]{w, h};
    }

    private static void saveThumbnailAtomic(Bitmap src, File outFile, int maxW, int maxH) {
        File tmp = new File(outFile.getParentFile(), outFile.getName() + ".tmp");
        Bitmap scaled = src;
        FileOutputStream fos = null;
        try {
            int bw = src.getWidth();
            int bh = src.getHeight();
            if (bw > maxW || bh > maxH) {
                float sc = Math.min((float) maxW / Math.max(1, bw), (float) maxH / Math.max(1, bh));
                int tw = Math.max(64, Math.round(bw * sc));
                int th = Math.max(64, Math.round(bh * sc));
                scaled = Bitmap.createScaledBitmap(src, tw, th, true);
            }
            fos = new FileOutputStream(tmp);
            scaled.compress(Bitmap.CompressFormat.JPEG, 85, fos);
            fos.flush();
            fos.close();
            fos = null;
            if (outFile.exists()) outFile.delete();
            tmp.renameTo(outFile);
        } catch (Throwable ignored) {
            if (tmp.exists()) tmp.delete();
        } finally {
            if (fos != null) {
                try { fos.close(); } catch (Throwable ignored) {}
            }
            if (scaled != src && scaled != null && !scaled.isRecycled()) {
                scaled.recycle();
            }
        }
    }

    private static long parseLongSafe(String s, long fallback) {
        if (s == null || s.trim().isEmpty()) return fallback;
        try {
            return Long.parseLong(s.trim());
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    // =========================================================================
    // Minimal EGL14 + GLES 2.0 Surface-to-Surface Blitter (Bakes Rotation Upright)
    // =========================================================================

    private static final class GlTranscodeSurface {
        private static final String VS =
                "uniform mat4 uStMatrix;\n"
                + "attribute vec2 aPos;\n"
                + "attribute vec2 aTex;\n"
                + "varying vec2 vTex;\n"
                + "void main() {\n"
                + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
                + "  vTex = (uStMatrix * vec4(aTex, 0.0, 1.0)).xy;\n"
                + "}\n";

        private static final String FS =
                "#extension GL_OES_EGL_image_external : require\n"
                + "precision mediump float;\n"
                + "varying vec2 vTex;\n"
                + "uniform samplerExternalOES sTex;\n"
                + "void main() {\n"
                + "  gl_FragColor = texture2D(sTex, vTex);\n"
                + "}\n";

        private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        private EGLContext context = EGL14.EGL_NO_CONTEXT;
        private EGLSurface surface = EGL14.EGL_NO_SURFACE;
        private final int outW;
        private final int outH;
        private int program;
        private int texId;
        private int aPosLoc;
        private int aTexLoc;
        private int uStMatrixLoc;
        private final FloatBuffer posBuf;
        private final FloatBuffer texBuf;
        private final float[] stMatrix = new float[16];

        GlTranscodeSurface(Surface encoderSurface, int width, int height, int rotationDeg) throws IOException {
            this.outW = width;
            this.outH = height;

            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) throw new IOException("EGL display unavailable");
            int[] ver = new int[2];
            if (!EGL14.eglInitialize(display, ver, 0, ver, 1)) throw new IOException("EGL init failed");

            int[] cfgAttribs = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL_RECORDABLE_ANDROID, 1,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] numCfg = new int[1];
            if (!EGL14.eglChooseConfig(display, cfgAttribs, 0, configs, 0, 1, numCfg, 0) || numCfg[0] <= 0) {
                throw new IOException("No recordable EGLConfig");
            }
            int[] ctxAttribs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0);
            if (context == EGL14.EGL_NO_CONTEXT) throw new IOException("EGL context creation failed");

            int[] surfAttribs = {EGL14.EGL_NONE};
            surface = EGL14.eglCreateWindowSurface(display, configs[0], encoderSurface, surfAttribs, 0);
            if (surface == EGL14.EGL_NO_SURFACE) throw new IOException("EGL window surface failed");

            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw new IOException("eglMakeCurrent failed");
            }

            float[] pos = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
            float[] tex;
            if (rotationDeg == 90) {
                tex = new float[]{1f, 0f, 1f, 1f, 0f, 0f, 0f, 1f};
            } else if (rotationDeg == 180) {
                tex = new float[]{1f, 1f, 0f, 1f, 1f, 0f, 0f, 0f};
            } else if (rotationDeg == 270) {
                tex = new float[]{0f, 1f, 0f, 0f, 1f, 1f, 1f, 0f};
            } else {
                tex = new float[]{0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f};
            }
            posBuf = ByteBuffer.allocateDirect(pos.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            posBuf.put(pos).position(0);
            texBuf = ByteBuffer.allocateDirect(tex.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
            texBuf.put(tex).position(0);

            int vs = compile(GLES20.GL_VERTEX_SHADER, VS);
            int fs = compile(GLES20.GL_FRAGMENT_SHADER, FS);
            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vs);
            GLES20.glAttachShader(program, fs);
            GLES20.glLinkProgram(program);
            GLES20.glDeleteShader(vs);
            GLES20.glDeleteShader(fs);
            aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
            aTexLoc = GLES20.glGetAttribLocation(program, "aTex");
            uStMatrixLoc = GLES20.glGetUniformLocation(program, "uStMatrix");

            int[] texIds = new int[1];
            GLES20.glGenTextures(1, texIds, 0);
            texId = texIds[0];
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
        }

        int getExternalTexId() {
            return texId;
        }

        void drawFrame(SurfaceTexture st, long ptsNanos) {
            st.getTransformMatrix(stMatrix);
            GLES20.glViewport(0, 0, outW, outH);
            GLES20.glClearColor(0f, 0f, 0f, 1f);
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
            GLES20.glUseProgram(program);
            GLES20.glUniformMatrix4fv(uStMatrixLoc, 1, false, stMatrix, 0);
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId);
            GLES20.glEnableVertexAttribArray(aPosLoc);
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, posBuf);
            GLES20.glEnableVertexAttribArray(aTexLoc);
            GLES20.glVertexAttribPointer(aTexLoc, 2, GLES20.GL_FLOAT, false, 0, texBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosLoc);
            GLES20.glDisableVertexAttribArray(aTexLoc);
            EGLExt.eglPresentationTimeANDROID(display, surface, ptsNanos);
            EGL14.eglSwapBuffers(display, surface);
        }

        void release() {
            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
                if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                EGL14.eglTerminate(display);
            }
            display = EGL14.EGL_NO_DISPLAY;
            context = EGL14.EGL_NO_CONTEXT;
            surface = EGL14.EGL_NO_SURFACE;
        }

        private static int compile(int type, String src) throws IOException {
            int s = GLES20.glCreateShader(type);
            GLES20.glShaderSource(s, src);
            GLES20.glCompileShader(s);
            int[] ok = new int[1];
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
            if (ok[0] == 0) {
                String log = GLES20.glGetShaderInfoLog(s);
                GLES20.glDeleteShader(s);
                throw new IOException("Shader compile failed: " + log);
            }
            return s;
        }
    }
}
