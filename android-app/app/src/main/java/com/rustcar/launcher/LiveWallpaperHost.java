package com.rustcar.launcher;

import android.content.Context;
import android.view.View;
import android.widget.FrameLayout;

/**
 * Bottom-most in-app Live Wallpaper container inside MainActivity (zero WallpaperService overhead).
 *
 * Lifecycle & Memory Guarantees:
 * - OFF: completely detaches & destroys GL / Video views (0% CPU/GPU, 0 VRAM)
 * - onPause() / Display Blackout / ACC OFF: pauses rendering immediately (0% CPU/GPU)
 * - onStop(): on Low-RAM devices (<= 1200MB), tears down GL context / MediaPlayer completely
 *   and restores cleanly in onResume()
 * - onTrimMemory(TRIM_MEMORY_RUNNING_CRITICAL): pauses Live Wallpaper immediately and falls back
 *   to static cached first-frame JPEG (Video mode) or static launcher wallpaper (Shader mode)
 */
public final class LiveWallpaperHost extends FrameLayout {

    public interface StateCallback {
        void onLiveWallpaperVisibilityChanged(boolean liveLayerOpaque);
        void onLowMemoryFallbackTriggered();
    }

    private final WallpaperProfileManager.Profile profile;
    private final StateCallback callback;

    private ProceduralShaderWallpaperView shaderView;
    private VideoWallpaperView videoView;

    private boolean enabled = false;
    private int source = WallpaperProfileManager.SOURCE_VIDEO;
    private int targetFps;
    private int resPreset = WallpaperProfileManager.RES_AUTO;
    private boolean hostResumed = false;
    private boolean hostStopped = false;
    private boolean displayBlackout = false;
    private boolean trimFallbackActive = false;

    public LiveWallpaperHost(Context context, WallpaperProfileManager.Profile profile, StateCallback callback) {
        super(context);
        this.profile = profile;
        this.callback = callback;
        this.targetFps = profile.defaultFps;
        setVisibility(View.GONE);
    }

    public WallpaperProfileManager.Profile getProfile() {
        return profile;
    }

    public boolean isTrimFallbackActive() {
        return trimFallbackActive;
    }

    public boolean isLiveSurfaceVisible() {
        return enabled && !displayBlackout && !trimFallbackActive
                && (shaderView != null || videoView != null);
    }

    public void applyConfig(boolean enable, int src, int fps, int res) {
        // Video-only Live Wallpaper (HL8+): stay cleanly detached unless an optimized video file exists
        int clampedFps = (fps <= 30) ? 30 : 60;
        int clampedRes = Math.max(WallpaperProfileManager.RES_AUTO,
                Math.min(WallpaperProfileManager.RES_4K, res));
        boolean hasVideo = WallpaperProfileManager.hasOptimizedVideo(getContext());
        boolean effectiveEnable = enable && hasVideo;

        boolean changed = (this.enabled != effectiveEnable) || trimFallbackActive;
        this.enabled = effectiveEnable;
        this.source = WallpaperProfileManager.SOURCE_VIDEO;
        this.targetFps = clampedFps;
        this.resPreset = clampedRes;
        this.trimFallbackActive = false;

        WallpaperProfileManager.saveState(getContext(), enabled, WallpaperProfileManager.SOURCE_VIDEO, targetFps, resPreset);

        if (!enabled) {
            teardownAllViews();
            setVisibility(View.GONE);
            notifyVisibility(false);
            return;
        }

        if (changed) {
            rebuildActiveLayerIfAllowed();
        }
        syncPlaybackState();
    }

    public void onOptimizedVideoUpdated() {
        if (videoView != null) {
            videoView.reloadVideoSource();
        }
    }

    public void onHostResume() {
        hostResumed = true;
        hostStopped = false;
        if (!enabled) {
            setVisibility(View.GONE);
            notifyVisibility(false);
            return;
        }
        if (trimFallbackActive) {
            // Stay on safe static fallback until user explicitly re-enables or restarts after RAM pressure
            notifyVisibility(source == WallpaperProfileManager.SOURCE_VIDEO && videoView != null);
            return;
        }
        rebuildActiveLayerIfAllowed();
        syncPlaybackState();
    }

    public void onHostPause() {
        hostResumed = false;
        pauseActiveLayer();
    }

    public void onHostStop() {
        hostResumed = false;
        hostStopped = true;
        if (!enabled) return;
        if (profile.destroyOnStop) {
            // <= 1200MB Low-RAM head unit: release GL context or MediaPlayer resources in onStop()
            if (shaderView != null) {
                destroyShaderView();
            }
            if (videoView != null) {
                videoView.releaseForStop();
            }
        } else {
            pauseActiveLayer();
        }
    }

    public void onDisplayBlackoutChanged(boolean blackout) {
        this.displayBlackout = blackout;
        if (blackout) {
            pauseActiveLayer();
        } else if (hostResumed && enabled && !trimFallbackActive) {
            rebuildActiveLayerIfAllowed();
            syncPlaybackState();
        }
    }

    /**
     * Low-Memory Failsafe: triggered on ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL.
     * Immediately pauses Live Wallpaper and drops to static cached first-frame JPEG / static wallpaper
     * so Android's Low Memory Killer (LMK) never kills the launcher.
     */
    public void enterLowMemoryFallback() {
        if (!enabled || trimFallbackActive) return;
        trimFallbackActive = true;
        if (shaderView != null) {
            destroyShaderView();
        }
        if (videoView != null) {
            videoView.enterStaticFallback();
            setVisibility(View.VISIBLE);
            notifyVisibility(true); // Cached static JPEG still covers background cleanly
        } else {
            setVisibility(View.GONE);
            notifyVisibility(false); // LauncherView draws static background cleanly
        }
        if (callback != null) {
            callback.onLowMemoryFallbackTriggered();
        }
    }

    public void onHostDestroy() {
        hostResumed = false;
        hostStopped = true;
        teardownAllViews();
    }

    private void rebuildActiveLayerIfAllowed() {
        if (!enabled || trimFallbackActive) {
            teardownAllViews();
            setVisibility(View.GONE);
            notifyVisibility(false);
            return;
        }
        if (hostStopped && profile.destroyOnStop) {
            return;
        }
        if (WallpaperProfileManager.hasOptimizedVideo(getContext())) {
            destroyShaderView();
            if (videoView == null) {
                videoView = new VideoWallpaperView(getContext());
                addView(videoView, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT));
            } else {
                videoView.exitStaticFallback();
            }
            setVisibility(View.VISIBLE);
            notifyVisibility(true);
        } else {
            teardownAllViews();
            setVisibility(View.GONE);
            notifyVisibility(false);
        }
    }

    private void syncPlaybackState() {
        if (!enabled || trimFallbackActive || !hostResumed || displayBlackout) {
            pauseActiveLayer();
            return;
        }
        if (shaderView != null) {
            shaderView.setTargetFps(targetFps);
            shaderView.startRendering();
        }
        if (videoView != null) {
            videoView.resumePlayback();
        }
        notifyVisibility(true);
    }

    private void pauseActiveLayer() {
        if (shaderView != null) {
            shaderView.pauseRendering();
        }
        if (videoView != null) {
            videoView.pausePlayback();
        }
    }

    private void teardownAllViews() {
        destroyShaderView();
        destroyVideoView();
        removeAllViews();
    }

    private void destroyShaderView() {
        if (shaderView != null) {
            shaderView.pauseRendering();
            removeView(shaderView);
            shaderView = null;
        }
    }

    private void destroyVideoView() {
        if (videoView != null) {
            videoView.destroy();
            removeView(videoView);
            videoView = null;
        }
    }

    private void notifyVisibility(boolean opaque) {
        if (callback != null) {
            callback.onLiveWallpaperVisibilityChanged(opaque);
        }
    }
}
