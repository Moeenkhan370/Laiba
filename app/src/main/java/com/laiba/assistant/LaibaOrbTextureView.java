package com.laiba.assistant;

import android.content.Context;
import android.graphics.SurfaceTexture;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.util.Log;
import android.view.TextureView;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;

public final class LaibaOrbTextureView extends TextureView
        implements TextureView.SurfaceTextureListener {

    private static final String TAG = "LaibaOrbRenderer";
    private static final String VERTEX_SHADER =
            "attribute vec2 aPosition;\n" +
            "void main() { gl_Position = vec4(aPosition, 0.0, 1.0); }\n";

    private volatile boolean rendering;
    private volatile boolean animationEnabled;
    private volatile boolean motionEnabled;
    private volatile boolean orbVisible = true;
    private volatile boolean transparentBackground;
    private volatile long motionStartNanos;
    private volatile float frozenShaderTime;
    private volatile float audioLevel;
    private volatile int visualState = STATE_LISTENING;

    public static final int STATE_LISTENING = 0;
    public static final int STATE_THINKING = 1;
    public static final int STATE_SEARCHING = 2;
    public static final int STATE_SPEAKING = 3;
    private volatile int surfaceWidth = 1;
    private volatile int surfaceHeight = 1;
    private volatile int generation;
    private Thread renderThread;

    public LaibaOrbTextureView(Context context) {
        super(context);
        setSurfaceTextureListener(this);
        setFocusable(false);
    }

    public void setOrbVisible(boolean visible) {
        orbVisible = visible;
    }

    public void setTransparentBackground(boolean transparent) {
        transparentBackground = transparent;
    }

    public void setAudioLevel(float level) {
        audioLevel = Math.max(0f, Math.min(1f, level));
    }

    public void setVisualState(int state) {
        if (state < STATE_LISTENING || state > STATE_SPEAKING) {
            state = STATE_LISTENING;
        }
        visualState = state;
    }

    // Keep EGL rendering alive while freezing all shader motion outside a call.
    public synchronized void setMotionEnabled(boolean enabled) {
        if (motionEnabled == enabled) return;

        long now = System.nanoTime();
        if (enabled) {
            motionStartNanos = now - (long) (frozenShaderTime * 1_000_000_000L);
        } else {
            frozenShaderTime = Math.max(0f,
                    (now - motionStartNanos) / 1_000_000_000f);
        }
        motionEnabled = enabled;
        notifyAll();
    }

    @Override
    public void onSurfaceTextureAvailable(
            SurfaceTexture texture, int width, int height) {
        surfaceWidth = Math.max(1, width);
        surfaceHeight = Math.max(1, height);
        if (animationEnabled) startRenderer(texture);
    }

    @Override
    public void onSurfaceTextureSizeChanged(
            SurfaceTexture texture, int width, int height) {
        surfaceWidth = Math.max(1, width);
        surfaceHeight = Math.max(1, height);
    }

    @Override
    public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        stopRenderer();
        return true;
    }

    @Override
    public void onSurfaceTextureUpdated(SurfaceTexture texture) {
        // The EGL thread continuously renders the fragment shader.
    }

    @Override
    protected void onWindowVisibilityChanged(int visibility) {
        super.onWindowVisibilityChanged(visibility);
        if (visibility == VISIBLE && animationEnabled) {
            SurfaceTexture texture = getSurfaceTexture();
            Thread thread = renderThread;
            if (texture != null && (thread == null || !thread.isAlive())) {
                startRenderer(texture);
            }
        } else {
            stopRenderer();
        }
    }

    public void setAnimationEnabled(boolean enabled) {
        if (animationEnabled == enabled) return;
        animationEnabled = enabled;

        if (!enabled) {
            stopRenderer();
            return;
        }

        if (isAttachedToWindow() && getWindowVisibility() == VISIBLE) {
            SurfaceTexture texture = getSurfaceTexture();
            if (texture != null) startRenderer(texture);
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopRenderer();
        super.onDetachedFromWindow();
    }

    private synchronized void startRenderer(SurfaceTexture texture) {
        if (!animationEnabled) return;
        Thread active = renderThread;
        if (active != null && active.isAlive()) return;

        stopRenderer();
        final int myGeneration = ++generation;
        rendering = true;
        renderThread = new Thread(
                () -> renderLoop(texture, myGeneration),
                "Laiba-Orb-GL");
        renderThread.start();
    }

    private void stopRenderer() {
        Thread active;
        synchronized (this) {
            rendering = false;
            generation++;
            active = renderThread;
            renderThread = null;
            notifyAll();
        }
        if (active != null && active != Thread.currentThread()) {
            active.interrupt();
            try {
                active.join(900L);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void renderLoop(SurfaceTexture texture, int myGeneration) {
        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        int program = 0;
        int vertex = 0;
        int fragment = 0;

        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) {
                throw new IllegalStateException("EGL display unavailable");
            }

            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
                throw new IllegalStateException("EGL initialization failed");
            }

            int[] configAttributes = {
                    EGL14.EGL_RED_SIZE, 8,
                    EGL14.EGL_GREEN_SIZE, 8,
                    EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_ALPHA_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                    EGL14.EGL_SURFACE_TYPE, EGL14.EGL_WINDOW_BIT,
                    EGL14.EGL_NONE
            };
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display, configAttributes, 0,
                    configs, 0, 1, count, 0) || count[0] == 0) {
                throw new IllegalStateException("No GLES2 EGL config");
            }

            context = EGL14.eglCreateContext(display, configs[0],
                    EGL14.EGL_NO_CONTEXT,
                    new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2,
                            EGL14.EGL_NONE}, 0);
            if (context == null || context == EGL14.EGL_NO_CONTEXT) {
                throw new IllegalStateException("GLES2 context creation failed");
            }

            surface = EGL14.eglCreateWindowSurface(display, configs[0],
                    texture, new int[] {EGL14.EGL_NONE}, 0);
            if (surface == null || surface == EGL14.EGL_NO_SURFACE) {
                throw new IllegalStateException("EGL window surface failed");
            }
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) {
                throw new IllegalStateException("EGL make-current failed");
            }

            vertex = compile(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER);
            fragment = compile(GLES20.GL_FRAGMENT_SHADER, readFragmentShader());

            program = GLES20.glCreateProgram();
            GLES20.glAttachShader(program, vertex);
            GLES20.glAttachShader(program, fragment);
            GLES20.glBindAttribLocation(program, 0, "aPosition");
            GLES20.glLinkProgram(program);

            int[] linked = new int[1];
            GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, linked, 0);
            if (linked[0] == 0) {
                throw new IllegalStateException(
                        "GL program link failed: " + GLES20.glGetProgramInfoLog(program));
            }

            int resolution = GLES20.glGetUniformLocation(program, "resolution");
            int time = GLES20.glGetUniformLocation(program, "time");
            int orbTimeLocation = GLES20.glGetUniformLocation(program, "orbTime");
            int audio = GLES20.glGetUniformLocation(program, "audioLevel");
            int visual = GLES20.glGetUniformLocation(program, "visualState");
            int orbVisibility = GLES20.glGetUniformLocation(program, "orbVisibility");
            int transparentBackgroundLocation =
                    GLES20.glGetUniformLocation(program, "transparentBackground");

            float[] vertices = {-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f};
            FloatBuffer buffer = ByteBuffer.allocateDirect(vertices.length * 4)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer();
            buffer.put(vertices).position(0);

            GLES20.glUseProgram(program);
            GLES20.glDisable(GLES20.GL_DEPTH_TEST);
            GLES20.glDisable(GLES20.GL_CULL_FACE);

            long start = System.nanoTime();
            long previous = start;
            float smoothedAudio = 0f;

            while (rendering && animationEnabled
                    && myGeneration == generation
                    && !Thread.currentThread().isInterrupted()) {
                int width = surfaceWidth;
                int height = surfaceHeight;
                if (width > 0 && height > 0) {
                    GLES20.glViewport(0, 0, width, height);
                    GLES20.glClearColor(0.003f, 0.006f, 0.018f, 1f);
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
                    GLES20.glUseProgram(program);

                    buffer.position(0);
                    GLES20.glEnableVertexAttribArray(0);
                    GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT,
                            false, 0, buffer);

                    long now = System.nanoTime();
                    float delta = (now - previous) / 1_000_000_000f;
                    previous = now;
                    if (delta <= 0f || delta > 0.1f) delta = 0.016f;
                    // React faster to speech/listening dynamics while retaining smooth motion.
                    float response = audioLevel > smoothedAudio ? 22f : 13f;
                    smoothedAudio += (audioLevel - smoothedAudio)
                            * Math.min(1f, delta * response);

                    GLES20.glUniform2f(resolution, width, height);
                    // Both the full-screen background and the orb share
                    // the call clock, so the entire visual freezes in place.
                    float shaderTime = motionEnabled
                            ? (now - motionStartNanos) / 1_000_000_000f
                            : frozenShaderTime;
                    GLES20.glUniform1f(time, shaderTime);
                    GLES20.glUniform1f(orbTimeLocation, shaderTime);
                    GLES20.glUniform1f(audio, smoothedAudio);
                    GLES20.glUniform1f(visual, visualState);
                    GLES20.glUniform1f(orbVisibility, orbVisible ? 1f : 0f);
                    GLES20.glUniform1f(transparentBackgroundLocation,
                            transparentBackground ? 1f : 0f);
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4);

                    if (!EGL14.eglSwapBuffers(display, surface)) {
                        int error = EGL14.eglGetError();
                        if (rendering && myGeneration == generation) {
                            Log.w(TAG, "EGL swap failed: 0x"
                                    + Integer.toHexString(error));
                        }
                        break;
                    }
                }

                if (!motionEnabled) {
                    // Keep the EGL surface/context alive so TextureView keeps
                    // showing the exact last frame. No continuous GL draws,
                    // sleeps, or GPU work occur until the next call starts.
                    synchronized (this) {
                        while (rendering && animationEnabled
                                && myGeneration == generation
                                && !motionEnabled) {
                            try {
                                wait();
                            } catch (InterruptedException error) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                } else {
                    try {
                        Thread.sleep(33L);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
        } catch (Exception error) {
            if (myGeneration == generation) {
                Log.e(TAG, "Orb rendering failed without stopping Call Mode", error);
            }
        } finally {
            if (program != 0) GLES20.glDeleteProgram(program);
            if (vertex != 0) GLES20.glDeleteShader(vertex);
            if (fragment != 0) GLES20.glDeleteShader(fragment);

            if (display != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE,
                        EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                if (surface != EGL14.EGL_NO_SURFACE) {
                    EGL14.eglDestroySurface(display, surface);
                }
                if (context != EGL14.EGL_NO_CONTEXT) {
                    EGL14.eglDestroyContext(display, context);
                }
                EGL14.eglTerminate(display);
            }
            EGL14.eglReleaseThread();

            synchronized (this) {
                if (renderThread == Thread.currentThread()
                        && myGeneration == generation) {
                    rendering = false;
                    renderThread = null;
                }
            }
        }
    }

    private int compile(int type, String source) {
        int shader = GLES20.glCreateShader(type);
        if (shader == 0) throw new IllegalStateException("GL shader allocation failed");
        GLES20.glShaderSource(shader, source);
        GLES20.glCompileShader(shader);
        int[] status = new int[1];
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0);
        if (status[0] == 0) {
            String message = GLES20.glGetShaderInfoLog(shader);
            GLES20.glDeleteShader(shader);
            throw new IllegalStateException("GLSL compile failed: " + message);
        }
        return shader;
    }

    private String readFragmentShader() throws Exception {
        try (InputStream input = getResources().openRawResource(R.raw.laiba_orb);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] data = new byte[4096];
            int read;
            while ((read = input.read(data)) != -1) output.write(data, 0, read);
            return output.toString("UTF-8");
        }
    }
}
