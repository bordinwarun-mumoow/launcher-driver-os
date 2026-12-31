package com.rustcar.launcher;

import android.content.Context;
import android.graphics.PixelFormat;
import android.opengl.GLES20;
import android.opengl.GLSurfaceView;
import android.os.SystemClock;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;

/**
 * Mode A: Ultra-lightweight OpenGL ES 2.0 Procedural Automotive Ambient Shader Wallpaper.
 *
 * Optimizations for 512MB–1GB Android 7.1+ car head units:
 * - Zero bitmap textures (pure fragment shader math with mediump floats)
 * - Surface resolution scaled down via SurfaceHolder.setFixedSize() (0.25x Low-RAM, 0.50x Standard)
 * - RGB_565 (5-6-5-0) on Low-RAM devices vs RGB_888 (8-8-8-0) on Standard devices
 * - RENDERMODE_WHEN_DIRTY driven exclusively by ChoreographerFpsController (30 or 60 FPS)
 * - Zero allocations inside onDrawFrame() (0 GC churn)
 */
public final class ProceduralShaderWallpaperView extends GLSurfaceView {

    private final WallpaperProfileManager.Profile profile;
    private final AmbientShaderRenderer renderer;
    private final ChoreographerFpsController fpsController;
    private int fixedW = 0;
    private int fixedH = 0;
    private boolean paused = true;

    public ProceduralShaderWallpaperView(Context context, WallpaperProfileManager.Profile profile, int targetFps) {
        super(context);
        this.profile = profile;
        this.renderer = new AmbientShaderRenderer();

        setEGLContextClientVersion(2);
        if (profile.useRgb565) {
            getHolder().setFormat(PixelFormat.RGB_565);
            setEGLConfigChooser(5, 6, 5, 0, 0, 0);
        } else {
            getHolder().setFormat(PixelFormat.RGB_888);
            setEGLConfigChooser(8, 8, 8, 0, 0, 0);
        }
        setPreserveEGLContextOnPause(!profile.isLowRam);
        setRenderer(renderer);
        setRenderMode(GLSurfaceView.RENDERMODE_WHEN_DIRTY);

        this.fpsController = new ChoreographerFpsController(this, targetFps);
    }

    public void setTargetFps(int fps) {
        fpsController.setTargetFps(fps);
    }

    public void startRendering() {
        if (!paused) {
            fpsController.start();
            return;
        }
        paused = false;
        renderer.resetFrameClock();
        super.onResume();
        fpsController.start();
    }

    public void pauseRendering() {
        fpsController.stop();
        if (!paused) {
            paused = true;
            super.onPause();
        }
    }

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        if (w <= 0 || h <= 0) return;
        int scaledW = Math.max(64, Math.round(w * profile.glResolutionScale) & ~1);
        int scaledH = Math.max(64, Math.round(h * profile.glResolutionScale) & ~1);
        if (scaledW != fixedW || scaledH != fixedH) {
            fixedW = scaledW;
            fixedH = scaledH;
            try {
                getHolder().setFixedSize(scaledW, scaledH);
            } catch (Throwable ignored) {}
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        fpsController.stop();
        super.onDetachedFromWindow();
    }

    // =========================================================================
    // Zero-Allocation GLES 2.0 Renderer (Dark Pioneer Automotive Speed Waves)
    // =========================================================================

    private static final class AmbientShaderRenderer implements Renderer {

        private static final String VERTEX_SHADER =
                "attribute vec2 aPos;\n"
                + "varying vec2 vUv;\n"
                + "void main() {\n"
                + "  vUv = aPos * 0.5 + 0.5;\n"
                + "  gl_Position = vec4(aPos, 0.0, 1.0);\n"
                + "}\n";

        // Ultra-fast dark-UI automotive cockpit shader: zero loops, zero texture fetches, mediump ALU only
        private static final String FRAGMENT_SHADER =
                "precision mediump float;\n"
                + "varying vec2 vUv;\n"
                + "uniform float uTime;\n"
                + "uniform vec2 uRes;\n"
                + "void main() {\n"
                + "  vec2 uv = vUv;\n"
                + "  float t = uTime * 0.42;\n"
                + "  // Deep obsidian automotive cockpit base\n"
                + "  vec3 col = mix(vec3(0.010, 0.018, 0.036), vec3(0.022, 0.052, 0.105), smoothstep(0.0, 1.0, uv.y));\n"
                + "  // Flowing sapphire & cyan speed ribbons\n"
                + "  float w1 = 0.46 + 0.12 * sin(uv.x * 3.8 + t * 1.15) + 0.05 * cos(uv.x * 7.2 - t * 0.85);\n"
                + "  float d1 = abs(uv.y - w1);\n"
                + "  float band1 = exp(-d1 * 13.5);\n"
                + "  float core1 = exp(-d1 * 48.0);\n"
                + "  float w2 = 0.62 + 0.10 * cos(uv.x * 2.9 - t * 0.90) + 0.04 * sin(uv.x * 6.1 + t * 1.30);\n"
                + "  float d2 = abs(uv.y - w2);\n"
                + "  float band2 = exp(-d2 * 16.0);\n"
                + "  float w3 = 0.28 + 0.07 * sin(uv.x * 4.5 + t * 0.65 + 1.4);\n"
                + "  float band3 = exp(-abs(uv.y - w3) * 18.0);\n"
                + "  col += vec3(0.035, 0.190, 0.420) * band1 * 0.72;\n"
                + "  col += vec3(0.110, 0.520, 0.820) * core1 * 0.42;\n"
                + "  col += vec3(0.040, 0.260, 0.440) * band2 * 0.52;\n"
                + "  col += vec3(0.080, 0.120, 0.340) * band3 * 0.45;\n"
                + "  // Soft subtle horizon glow & edge vignette for smoked-glass widget contrast\n"
                + "  vec2 dv = uv - vec2(0.5, 0.48);\n"
                + "  float vig = clamp(1.08 - dot(dv, dv) * 1.15, 0.42, 1.0);\n"
                + "  gl_FragColor = vec4(col * vig, 1.0);\n"
                + "}\n";

        private final FloatBuffer quadBuf;
        private int program = 0;
        private int aPosLoc = -1;
        private int uTimeLoc = -1;
        private int uResLoc = -1;
        private float surfW = 256f;
        private float surfH = 144f;
        private float elapsedSec = 0f;
        private long lastUptimeMs = 0L;

        AmbientShaderRenderer() {
            final float[] verts = {
                    -1f, -1f,
                     1f, -1f,
                    -1f,  1f,
                     1f,  1f
            };
            quadBuf = ByteBuffer.allocateDirect(verts.length * 4)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer();
            quadBuf.put(verts).position(0);
        }

        void resetFrameClock() {
            lastUptimeMs = 0L;
        }

        @Override
        public void onSurfaceCreated(GL10 gl, EGLConfig config) {
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_BLEND);
            GLES20.glDisable(GLES20.GL_CULL_FACE);
            GLES20.glClearColor(0.008f, 0.015f, 0.030f, 1.0f);

            int vs = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
            int fs = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER);
            if (vs != 0 && fs != 0) {
                program = GLES20.glCreateProgram();
                GLES20.glAttachShader(program, vs);
                GLES20.glAttachShader(program, fs);
                GLES20.glLinkProgram(program);
                GLES20.glDeleteShader(vs);
                GLES20.glDeleteShader(fs);
                aPosLoc = GLES20.glGetAttribLocation(program, "aPos");
                uTimeLoc = GLES20.glGetUniformLocation(program, "uTime");
                uResLoc = GLES20.glGetUniformLocation(program, "uRes");
            }
            lastUptimeMs = 0L;
        }

        @Override
        public void onSurfaceChanged(GL10 gl, int width, int height) {
            surfW = Math.max(1, width);
            surfH = Math.max(1, height);
            GLES20.glViewport(0, 0, Math.max(1, width), Math.max(1, height));
        }

        @Override
        public void onDrawFrame(GL10 gl) {
            // Strictly zero allocations per frame
            long now = SystemClock.uptimeMillis();
            if (lastUptimeMs > 0L) {
                float dt = (now - lastUptimeMs) * 0.001f;
                if (dt > 0f && dt < 0.12f) {
                    elapsedSec += dt;
                    if (elapsedSec > 6283.185f) {
                        elapsedSec -= 6283.185f;
                    }
                }
            }
            lastUptimeMs = now;

            if (program == 0 || aPosLoc < 0) {
                GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                return;
            }
            GLES20.glUseProgram(program);
            if (uTimeLoc >= 0) GLES20.glUniform1f(uTimeLoc, elapsedSec);
            if (uResLoc >= 0) GLES20.glUniform2f(uResLoc, surfW, surfH);
            GLES20.glEnableVertexAttribArray(aPosLoc);
            GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuf);
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);
            GLES20.glDisableVertexAttribArray(aPosLoc);
        }

        private static int compileShader(int type, String src) {
            int sh = GLES20.glCreateShader(type);
            if (sh == 0) return 0;
            GLES20.glShaderSource(sh, src);
            GLES20.glCompileShader(sh);
            int[] compiled = new int[1];
            GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, compiled, 0);
            if (compiled[0] == 0) {
                GLES20.glDeleteShader(sh);
                return 0;
            }
            return sh;
        }
    }
}
