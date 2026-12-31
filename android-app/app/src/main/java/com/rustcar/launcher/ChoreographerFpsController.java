package com.rustcar.launcher;

import android.opengl.GLSurfaceView;
import android.view.Choreographer;

/**
 * VSync-locked 30 / 60 FPS frame pacer using Android Choreographer.FrameCallback
 * paired with GLSurfaceView.RENDERMODE_WHEN_DIRTY (zero Thread.sleep, zero wasted renders).
 *
 * Source: https://developer.android.com/reference/android/view/Choreographer
 */
public final class ChoreographerFpsController implements Choreographer.FrameCallback {

    // Slightly under exact 1/30s (33.33ms) and 1/60s (16.67ms) so VSync jitter never drops cadence
    private static final long INTERVAL_30_FPS_NS = 31_000_000L;
    private static final long INTERVAL_60_FPS_NS = 14_500_000L;

    private final GLSurfaceView targetView;
    private boolean running = false;
    private long minIntervalNs = INTERVAL_30_FPS_NS;
    private long lastRenderTimeNanos = 0L;

    public ChoreographerFpsController(GLSurfaceView targetView, int initialFps) {
        this.targetView = targetView;
        setTargetFps(initialFps);
    }

    public void setTargetFps(int fps) {
        this.minIntervalNs = (fps <= 30) ? INTERVAL_30_FPS_NS : INTERVAL_60_FPS_NS;
    }

    public void start() {
        if (running || targetView == null) return;
        running = true;
        lastRenderTimeNanos = 0L;
        Choreographer.getInstance().removeFrameCallback(this);
        Choreographer.getInstance().postFrameCallback(this);
    }

    public void stop() {
        if (!running) return;
        running = false;
        try {
            Choreographer.getInstance().removeFrameCallback(this);
        } catch (Throwable ignored) {}
    }

    public boolean isRunning() {
        return running;
    }

    @Override
    public void doFrame(long frameTimeNanos) {
        if (!running) return;
        if (lastRenderTimeNanos == 0L || (frameTimeNanos - lastRenderTimeNanos) >= minIntervalNs) {
            lastRenderTimeNanos = frameTimeNanos;
            targetView.requestRender();
        }
        Choreographer.getInstance().postFrameCallback(this);
    }
}
