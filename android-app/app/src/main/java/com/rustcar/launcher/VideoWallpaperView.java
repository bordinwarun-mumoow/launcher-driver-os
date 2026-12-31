package com.rustcar.launcher;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaPlayer;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.ImageView;

import java.io.File;

/**
 * Mode B: Ultra-lightweight Video Live Wallpaper rendered strictly via hardware SurfaceView
 * (NEVER TextureView) with a cached first-frame JPEG backdrop underneath to eliminate
 * black-screen flicker during startup, resume, or low-memory teardown.
 *
 * Audio track is stripped at transcode time and MediaPlayer volume is locked to (0f, 0f)
 * with ZERO AudioFocus request so music/radio/navigation audio is never interrupted.
 */
public final class VideoWallpaperView extends FrameLayout implements SurfaceHolder.Callback {

    private final SurfaceView surfaceView;
    private final ImageView thumbView;
    private final File videoFile;
    private final File thumbFile;

    private MediaPlayer mediaPlayer;
    private Bitmap thumbBitmap;
    private boolean surfaceReady = false;
    private boolean prepared = false;
    private boolean wantPlaying = false;
    private boolean staticFallbackOnly = false;

    public VideoWallpaperView(Context context) {
        super(context);
        this.videoFile = WallpaperProfileManager.getOptimizedVideoFile(context);
        this.thumbFile = WallpaperProfileManager.getThumbnailFile(context);

        // Layer 1 (hardware video plane behind window): SurfaceView (NEVER TextureView)
        surfaceView = new SurfaceView(context);
        surfaceView.setZOrderMediaOverlay(false);
        surfaceView.getHolder().addCallback(this);
        addView(surfaceView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        // Layer 2 (covers SurfaceView until first video frame renders, and during low-RAM fallback)
        thumbView = new ImageView(context);
        thumbView.setScaleType(ImageView.ScaleType.CENTER_CROP);
        addView(thumbView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));

        reloadThumbnail();
    }

    public void reloadThumbnail() {
        Bitmap prev = thumbBitmap;
        thumbBitmap = null;
        if (thumbFile.isFile() && thumbFile.length() > 0L) {
            try {
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inPreferredConfig = Bitmap.Config.RGB_565;
                thumbBitmap = BitmapFactory.decodeFile(thumbFile.getAbsolutePath(), opts);
            } catch (Throwable ignored) {}
        }
        thumbView.setImageBitmap(thumbBitmap);
        thumbView.setVisibility(View.VISIBLE);
        if (prev != null && prev != thumbBitmap && !prev.isRecycled()) {
            prev.recycle();
        }
    }

    public void reloadVideoSource() {
        reloadThumbnail();
        releasePlayer();
        staticFallbackOnly = false;
        surfaceView.setVisibility(View.VISIBLE);
        if (wantPlaying && surfaceReady) {
            prepareAndStart();
        }
    }

    public void resumePlayback() {
        wantPlaying = true;
        if (staticFallbackOnly) {
            thumbView.setVisibility(View.VISIBLE);
            return;
        }
        surfaceView.setVisibility(View.VISIBLE);
        if (!surfaceReady) return;
        if (mediaPlayer != null && prepared) {
            try {
                if (!mediaPlayer.isPlaying()) {
                    mediaPlayer.start();
                }
            } catch (Throwable ignored) {
                releasePlayer();
                prepareAndStart();
            }
        } else if (mediaPlayer == null) {
            prepareAndStart();
        }
    }

    public void pausePlayback() {
        wantPlaying = false;
        if (mediaPlayer != null && prepared) {
            try {
                if (mediaPlayer.isPlaying()) {
                    mediaPlayer.pause();
                }
            } catch (Throwable ignored) {}
        }
    }

    /**
     * Full native decoder & buffer release for low-RAM devices (<= 1200MB) in onStop()
     * while preserving the cached first-frame JPEG backdrop.
     */
    public void releaseForStop() {
        wantPlaying = false;
        releasePlayer();
        thumbView.setVisibility(View.VISIBLE);
    }

    public void enterStaticFallback() {
        staticFallbackOnly = true;
        wantPlaying = false;
        releasePlayer();
        surfaceView.setVisibility(View.GONE);
        thumbView.setVisibility(View.VISIBLE);
    }

    public void exitStaticFallback() {
        if (!staticFallbackOnly) return;
        staticFallbackOnly = false;
        surfaceView.setVisibility(View.VISIBLE);
    }

    public void destroy() {
        wantPlaying = false;
        releasePlayer();
        thumbView.setImageDrawable(null);
        if (thumbBitmap != null && !thumbBitmap.isRecycled()) {
            thumbBitmap.recycle();
            thumbBitmap = null;
        }
    }

    private void prepareAndStart() {
        if (staticFallbackOnly || !surfaceReady || !videoFile.isFile() || videoFile.length() < 4096L) {
            thumbView.setVisibility(View.VISIBLE);
            return;
        }
        releasePlayer();
        thumbView.setVisibility(View.VISIBLE);
        try {
            MediaPlayer mp = new MediaPlayer();
            mp.setDisplay(surfaceView.getHolder());
            mp.setDataSource(videoFile.getAbsolutePath());
            mp.setVolume(0f, 0f);
            mp.setLooping(true);
            mp.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
            mp.setOnPreparedListener(player -> {
                if (player != mediaPlayer) return;
                prepared = true;
                try {
                    player.setVolume(0f, 0f);
                    player.setLooping(true);
                    player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING);
                    if (wantPlaying && !staticFallbackOnly) {
                        player.start();
                    }
                } catch (Throwable ignored) {}
            });
            mp.setOnInfoListener((player, what, extra) -> {
                if (player == mediaPlayer && what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START) {
                    // Reveal live hardware video plane seamlessly once first frame hits SurfaceView
                    thumbView.setVisibility(View.GONE);
                }
                return false;
            });
            mp.setOnErrorListener((player, what, extra) -> {
                releasePlayer();
                thumbView.setVisibility(View.VISIBLE);
                return true;
            });
            mediaPlayer = mp;
            mp.prepareAsync();
        } catch (Throwable ignored) {
            releasePlayer();
            thumbView.setVisibility(View.VISIBLE);
        }
    }

    private void releasePlayer() {
        prepared = false;
        MediaPlayer mp = mediaPlayer;
        mediaPlayer = null;
        if (mp != null) {
            try { mp.setOnPreparedListener(null); } catch (Throwable ignored) {}
            try { mp.setOnInfoListener(null); } catch (Throwable ignored) {}
            try { mp.setOnErrorListener(null); } catch (Throwable ignored) {}
            try { mp.setDisplay(null); } catch (Throwable ignored) {}
            try { mp.stop(); } catch (Throwable ignored) {}
            try { mp.release(); } catch (Throwable ignored) {}
        }
    }

    @Override
    public void surfaceCreated(SurfaceHolder holder) {
        surfaceReady = true;
        if (wantPlaying && !staticFallbackOnly) {
            prepareAndStart();
        }
    }

    @Override
    public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {}

    @Override
    public void surfaceDestroyed(SurfaceHolder holder) {
        surfaceReady = false;
        releasePlayer();
        thumbView.setVisibility(View.VISIBLE);
    }
}
