package com.laiba.assistant;

import android.animation.ValueAnimator;
import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RadialGradient;
import android.graphics.RectF;
import android.graphics.Shader;
import android.util.AttributeSet;
import android.view.View;
import android.view.animation.LinearInterpolator;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Random;

/**
 * Enhanced Galaxy Call Mode visual.
 *
 * This view is presentation-only. MainActivity continues to own call,
 * microphone, mute, listening, thinking, searching and speaking behavior.
 * Live PCM amplitude is supplied through setAudioLevel().
 */
public final class GalaxyCallOrbView extends View {

    public enum CallState {
        LISTENING, THINKING, SEARCHING, SPEAKING
    }

    private static final class StarParticle {
        float angle;
        float speed;
        float distance;
        float size;
        float alpha;
        int color;
        boolean ray;

        StarParticle(float angle, float speed, float distance,
                     float size, float alpha, int color, boolean ray) {
            this.angle = angle;
            this.speed = speed;
            this.distance = distance;
            this.size = size;
            this.alpha = alpha;
            this.color = color;
            this.ray = ray;
        }
    }

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint particlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint nebulaPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint waveGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path wavePath = new Path();
    private final Path starPath = new Path();
    private final Path spiralPath = new Path();
    private final Path orbClipPath = new Path();
    private final Path[] nebulaArmPaths = {
        new Path(), new Path(), new Path(), new Path()
    };
    private float cachedNebulaRadius = -1f;
    private final RectF ovalRect = new RectF();
    private final Random random = new Random();
    private final List<StarParticle> particles = new ArrayList<>();
    private final Paint ambientBackgroundPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    // A fixed star catalogue forms the galaxy itself; stars are not drawn as
    // continuous spiral strokes. Coordinates are normalized to the current
    // galaxy radius and rendered with the existing on-screen footprint.
    // Rendering controls translated from the approved GLSL design.
    private static final int GALAXY_STAR_COUNT = 1050;
    private static final int NEBULA_CLOUD_COUNT = 180;
    private static final int GALAXY_ARM_COUNT = 4;
    private final float[] nebulaCloudX = new float[NEBULA_CLOUD_COUNT];
    private final float[] nebulaCloudY = new float[NEBULA_CLOUD_COUNT];
    private final float[] nebulaCloudSize = new float[NEBULA_CLOUD_COUNT];
    private final float[] nebulaCloudAlpha = new float[NEBULA_CLOUD_COUNT];
    private final float[] galaxyStarX = new float[GALAXY_STAR_COUNT];
    private final float[] galaxyStarY = new float[GALAXY_STAR_COUNT];
    private final float[] galaxyStarSize = new float[GALAXY_STAR_COUNT];
    private final float[] galaxyStarAlpha = new float[GALAXY_STAR_COUNT];
    private final int[] galaxyStarColor = new int[GALAXY_STAR_COUNT];

    private volatile float audioLevel = 0.08f;
    private float smoothAudioLevel = 0.08f;
    private CallState currentState = CallState.LISTENING;
    private float rotationAngle;
    private float wavePhase;

    private int primaryColor = Color.parseColor("#38BDF8");
    private int secondaryColor = Color.parseColor("#6366F1");
    private int accentColor = Color.parseColor("#93C5FD");
    private int fourthColor = Color.parseColor("#FBBF24");

    private ValueAnimator animator;
    private long lastFrameTime;
    private boolean animationEnabled;

    // Reuse shaders between frames to avoid continuous GPU/heap allocations.
    private RadialGradient ambientShader;
    private RadialGradient sphereShader;
    private RadialGradient centerShader;
    private final LinearGradient[] ringShaders = new LinearGradient[3];
    private final float[] cachedRingRadii = {-1f, -1f, -1f};
    private LinearGradient waveShader;
    private float cachedGlowRadius = -1f;
    private float cachedSphereRadius = -1f;
    private float cachedCenterRadius = -1f;
    private int cachedPrimary;
    private int cachedSecondary;
    private int cachedAccent;
    private int cachedWaveWidth = -1;

    public GalaxyCallOrbView(Context context) {
        super(context);
        init();
    }

    public GalaxyCallOrbView(Context context, AttributeSet attrs) {
        super(context, attrs);
        init();
    }

    public GalaxyCallOrbView(Context context, AttributeSet attrs,
                             int defStyleAttr) {
        super(context, attrs, defStyleAttr);
        init();
    }

    private void init() {
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        ringGlowPaint.setStyle(Paint.Style.STROKE);
        ringGlowPaint.setStrokeCap(Paint.Cap.ROUND);
        wavePaint.setStyle(Paint.Style.STROKE);
        wavePaint.setStrokeCap(Paint.Cap.ROUND);
        waveGlowPaint.setStyle(Paint.Style.STROKE);
        waveGlowPaint.setStrokeCap(Paint.Cap.ROUND);
        nebulaPaint.setStrokeCap(Paint.Cap.ROUND);
        nebulaPaint.setStrokeJoin(Paint.Join.ROUND);

        // Keep hardware rendering; broad software blur layers can stutter on phones.
        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        seedInitialParticles();
        seedGalaxyStars();
        seedNebulaClouds();
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private int[] palette() {
        return new int[] {primaryColor, secondaryColor, accentColor,
                          fourthColor, Color.WHITE};
    }

    private void seedInitialParticles() {
        particles.clear();
    }
    
    /**
     * Build a dense, four-arm spiral galaxy from individually rendered stars.
     * The diffuse outer stars stay close to the galaxy; only speaking
     * particles travel out across the full call screen.
     */
    private void seedGalaxyStars() {
        Random galaxyRandom = new Random(370L);
        int[] colors = {Color.WHITE};
        for (int i = 0; i < GALAXY_STAR_COUNT; i++) {
            float t = (float) Math.sqrt(galaxyRandom.nextFloat());
            float arm = galaxyRandom.nextInt(4) * (float) (Math.PI * 0.5);
            float angle = arm + t * (float) (Math.PI * 5.0)
                    + (galaxyRandom.nextFloat() - 0.5f) * 0.62f;
            float radius = 0.055f + t * 0.93f;
            float x;
            float y;
            if (galaxyRandom.nextFloat() < 0.22f) {
                // A restrained diffuse halo between the spiral arms.
                float a = galaxyRandom.nextFloat() * (float) (Math.PI * 2.0);
                float r = (float) Math.sqrt(galaxyRandom.nextFloat()) * 0.88f;
                x = (float) Math.cos(a) * r * 2.0f;
                y = (float) Math.sin(a) * r * 0.68f;
            } else {
                x = (float) Math.cos(angle) * radius * 2.0f;
                y = (float) Math.sin(angle) * radius * 0.68f;
            }
            x += (galaxyRandom.nextFloat() - 0.5f) * 0.12f;
            y += (galaxyRandom.nextFloat() - 0.5f) * 0.07f;
            galaxyStarX[i] = x;
            galaxyStarY[i] = y;
            galaxyStarSize[i] = 0.55f + galaxyRandom.nextFloat() * 1.65f;
            galaxyStarAlpha[i] = 0.34f + galaxyRandom.nextFloat() * 0.66f;
            galaxyStarColor[i] = colors[galaxyRandom.nextInt(colors.length)];
        }
    }

    /** Seed diffuse white gas clouds along the same four spiral arms. */
    private void seedNebulaClouds() {
        Random cloudRandom = new Random(371L);
        for (int i = 0; i < NEBULA_CLOUD_COUNT; i++) {
            float t = (float) Math.sqrt(cloudRandom.nextFloat());
            float arm = cloudRandom.nextInt(GALAXY_ARM_COUNT)
                    * (float) (Math.PI * 2.0 / GALAXY_ARM_COUNT);
            float angle = arm + t * (float) (Math.PI * 5.0)
                    + (cloudRandom.nextFloat() - 0.5f) * 0.72f;
            float radius = 0.07f + t * 0.88f;
            nebulaCloudX[i] = (float) Math.cos(angle) * radius * 2.0f;
            nebulaCloudY[i] = (float) Math.sin(angle) * radius * 0.68f;
            nebulaCloudSize[i] = 1.4f + cloudRandom.nextFloat() * 4.2f;
            nebulaCloudAlpha[i] = 0.20f + cloudRandom.nextFloat() * 0.42f;
        }
    }

    private void spawnParticle(boolean randomInitialDistance) {
        float angle = random.nextFloat() * (float) (Math.PI * 2.0);
        float baseSpeed = (currentState == CallState.SPEAKING
                || currentState == CallState.SEARCHING) ? dp(155f) : dp(85f);
        float speed = baseSpeed * (0.55f + random.nextFloat() * 1.2f)
                * (0.6f + smoothAudioLevel * 1.1f);
        // Start particles inside the orb; the orb masks them until
        // they emerge naturally beyond its outer edge.
        float distance = dp(random.nextFloat() * 2f);
        float size = dp(1.4f + random.nextFloat() * 3f);
        int[] colors = palette();
        int color = colors[random.nextInt(colors.length)];
        boolean ray = random.nextFloat() < 0.18f;

        particles.add(new StarParticle(angle, speed, distance, size,
                0.45f + random.nextFloat() * 0.55f, color, ray));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        if (animationEnabled) startAnimationLoop();
    }

    public void setAnimationEnabled(boolean enabled) {
        if (animationEnabled == enabled) return;
        animationEnabled = enabled;

        if (enabled) {
            if (isAttachedToWindow()) startAnimationLoop();
        } else {
            stopAnimationLoop();
        }
    }

    private void startAnimationLoop() {
        if (!animationEnabled) return;
        if (animator != null && animator.isRunning()) return;

        lastFrameTime = System.nanoTime();
        animator = ValueAnimator.ofFloat(0f, 1f);
        animator.setDuration(1000L);
        animator.setRepeatCount(ValueAnimator.INFINITE);
        animator.setInterpolator(new LinearInterpolator());
        animator.addUpdateListener(animation -> {
            long now = System.nanoTime();
            float dt = (now - lastFrameTime) / 1_000_000_000f;
            lastFrameTime = now;
            if (dt <= 0f || dt > 0.1f) dt = 0.016f;
            updateSimulation(dt);
            invalidate();
        });
        animator.start();
    }

    private void updateSimulation(float dt) {
        smoothAudioLevel += (audioLevel - smoothAudioLevel)
                * Math.min(1f, dt * 9f);

        float stateSpeed = currentState == CallState.THINKING
                || currentState == CallState.SEARCHING ? 1.35f : 1f;
        float audioSpeed = 1f + smoothAudioLevel * 1.25f;
        rotationAngle = (rotationAngle + dt * 19f * stateSpeed * audioSpeed)
                % 360f;
        wavePhase += dt * (3.8f + smoothAudioLevel * 7f);

        if (currentState != CallState.SPEAKING) {
            particles.clear();
            return;
        }

        float maxRadius = Math.max(getWidth(), getHeight()) * 0.72f;
        if (maxRadius <= 0f) maxRadius = dp(700f);

        Iterator<StarParticle> iterator = particles.iterator();
        while (iterator.hasNext()) {
            StarParticle p = iterator.next();
            p.distance += p.speed * dt * (0.65f + smoothAudioLevel * 1.35f);
            p.angle += dt * 0.08f * (p.speed / Math.max(1f, dp(110f)));
            float progress = p.distance / maxRadius;
            p.alpha = Math.max(0f, (1f - progress)
                    * (0.48f + smoothAudioLevel * 0.52f));
            if (p.distance >= maxRadius || p.alpha <= 0.025f) {
                iterator.remove();
            }
        }

        int targetCount = 24 + Math.round(smoothAudioLevel * 18f);
        while (particles.size() < targetCount) spawnParticle(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return;

        float cx = width * 0.5f;
        float cy = height * 0.44f;
        float baseRadius = Math.min(width, height) * 0.17f;
        float orbRadius = baseRadius * (1f + smoothAudioLevel * 0.16f);

        // Full-screen Canvas fallback keeps Call Mode visibly animated even
        // before the GLSL TextureView's first frame or if EGL is unavailable.
        drawAmbientBackground(canvas, width, height);

        // Preserve the original speaking-star particles as a transparent Canvas overlay.
        drawStarParticles(canvas, cx, cy);

        // Preserve the existing waveform; the new GLSL view renders the central orb.
        float auraRadius = orbRadius * (2.5f + smoothAudioLevel * 0.6f);
        ensureShaders(width, orbRadius, auraRadius);
        drawBottomWaveform(canvas, width, height,
                cy + orbRadius * 2.35f);
    }

    private void drawAmbientBackground(Canvas canvas, int width, int height) {
        float time = wavePhase;
        float max = Math.max(width, height);

        // Subtle drifting nebula clouds; translucent so the GLSL scene remains visible.
        ambientBackgroundPaint.setStyle(Paint.Style.FILL);
        ambientBackgroundPaint.setShader(new RadialGradient(
                width * (0.24f + 0.035f * (float) Math.sin(time * 0.17f)),
                height * (0.28f + 0.045f * (float) Math.cos(time * 0.13f)),
                max * 0.62f,
                new int[] {0x26305dff, 0x14201870, Color.TRANSPARENT},
                new float[] {0f, 0.48f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, width, height, ambientBackgroundPaint);

        ambientBackgroundPaint.setShader(new RadialGradient(
                width * (0.78f + 0.04f * (float) Math.cos(time * 0.11f)),
                height * (0.68f + 0.035f * (float) Math.sin(time * 0.15f)),
                max * 0.55f,
                new int[] {0x1d9b3cff, 0x102c1a78, Color.TRANSPARENT},
                new float[] {0f, 0.5f, 1f}, Shader.TileMode.CLAMP));
        canvas.drawRect(0f, 0f, width, height, ambientBackgroundPaint);
        ambientBackgroundPaint.setShader(null);

        // Deterministic star positions drift slowly across the entire display.
        for (int i = 0; i < 150; i++) {
            float baseX = ((i * 73) % 997) / 997f;
            float baseY = ((i * 191 + 37) % 991) / 991f;
            float speed = 0.0025f + (i % 7) * 0.00075f;
            float x = baseX * width + (float) Math.sin(time * 0.12f + i) * dp(3f);
            float y = (baseY * height + time * dp(12f) * speed * 18f)
                    % (height + dp(2f));
            float twinkle = 0.45f + 0.55f
                    * (float) Math.sin(time * (0.45f + (i % 5) * 0.08f) + i * 1.7f);
            int alpha = Math.max(18, Math.min(150,
                    Math.round((0.25f + 0.75f * twinkle) * (i % 9 == 0 ? 145f : 78f))));
            ambientBackgroundPaint.setColor(Color.argb(alpha,
                    150 + (i % 3) * 35, 185 + (i % 2) * 35, 255));
            float radius = dp(i % 13 == 0 ? 1.8f : 0.75f + (i % 4) * 0.18f);
            canvas.drawCircle(x, y, radius, ambientBackgroundPaint);
        }
    }

    private void ensureShaders(int width, float orbRadius, float auraRadius) {
        boolean colorsChanged = cachedPrimary != primaryColor
                || cachedSecondary != secondaryColor
                || cachedAccent != accentColor;

        if (ambientShader == null || colorsChanged
                || Math.abs(cachedGlowRadius - auraRadius) > dp(2f)) {
            ambientShader = new RadialGradient(0f, 0f, auraRadius,
                    new int[] {adjustAlpha(secondaryColor, 0.34f),
                            adjustAlpha(primaryColor, 0.18f),
                            Color.TRANSPARENT},
                    new float[] {0f, 0.58f, 1f}, Shader.TileMode.CLAMP);
            cachedGlowRadius = auraRadius;
        }

        if (sphereShader == null || colorsChanged
                || Math.abs(cachedSphereRadius - orbRadius) > dp(2f)) {
            sphereShader = new RadialGradient(-orbRadius * 0.25f,
                    -orbRadius * 0.25f, orbRadius * 1.15f,
                    new int[] {Color.parseColor("#93C5FD"),
                            Color.parseColor("#3B2878"),
                            Color.parseColor("#181038"),
                            Color.parseColor("#090B1A")},
                    new float[] {0f, 0.45f, 0.8f, 1f},
                    Shader.TileMode.CLAMP);
            cachedSphereRadius = orbRadius;
        }

        float centerRadius = orbRadius * 0.28f;
        if (centerShader == null || colorsChanged
                || Math.abs(cachedCenterRadius - centerRadius) > dp(2f)) {
            centerShader = new RadialGradient(0f, 0f, centerRadius,
                    new int[] {Color.WHITE,
                            adjustAlpha(Color.WHITE, 0.82f),
                            adjustAlpha(Color.WHITE, 0.28f),
                            Color.TRANSPARENT},
                    new float[] {0f, 0.30f, 0.72f, 1f},
                    Shader.TileMode.CLAMP);
            cachedCenterRadius = centerRadius;
        }

        if (cachedWaveWidth != width || waveShader == null || colorsChanged) {
            waveShader = new LinearGradient(width * 0.12f, 0f,
                    width * 0.88f, 0f,
                    new int[] {Color.TRANSPARENT, primaryColor,
                            secondaryColor, fourthColor, Color.TRANSPARENT},
                    new float[] {0f, 0.25f, 0.5f, 0.75f, 1f},
                    Shader.TileMode.CLAMP);
            cachedWaveWidth = width;
        }

        cachedPrimary = primaryColor;
        cachedSecondary = secondaryColor;
        cachedAccent = accentColor;
        ensureRingShaders(orbRadius, colorsChanged);
    }

    private void ensureRingShaders(float orbRadius, boolean colorsChanged) {
        float[] factors = {1.62f, 1.88f, 2.12f};
        int[][] colors = {
            {primaryColor, fourthColor},
            {secondaryColor, primaryColor},
            {accentColor, Color.parseColor("#EC4899")}
        };
        for (int i = 0; i < 3; i++) {
            float radius = orbRadius * factors[i];
            if (ringShaders[i] == null || colorsChanged
                    || Math.abs(cachedRingRadii[i] - radius) > dp(2f)) {
                ringShaders[i] = new LinearGradient(-radius, 0f, radius, 0f,
                        new int[] {adjustAlpha(colors[i][0], 0.25f),
                                adjustAlpha(colors[i][0], 0.85f),
                                Color.WHITE,
                                adjustAlpha(colors[i][1], 0.85f),
                                adjustAlpha(colors[i][1], 0.25f)},
                        new float[] {0f, 0.25f, 0.5f, 0.75f, 1f},
                        Shader.TileMode.CLAMP);
                cachedRingRadii[i] = radius;
            }
        }
    }

    private void drawStarParticles(Canvas canvas, float cx, float cy) {
        if (currentState != CallState.SPEAKING) return;

        // Particles originate at the orb center, behind its visible surface.
        // Mask the orb itself so stars appear only after emerging past its edge.
        float orbRadius = Math.min(getWidth(), getHeight()) * 0.32f;
        Path orbMask = new Path();
        orbMask.addCircle(cx, cy, orbRadius, Path.Direction.CW);

        canvas.save();
        canvas.clipPath(orbMask, android.graphics.Region.Op.DIFFERENCE);

        for (StarParticle p : particles) {
            float x = cx + (float) Math.cos(p.angle) * p.distance;
            float y = cy + (float) Math.sin(p.angle) * p.distance;
            if (p.ray) {
                float rayLength = dp(10f + smoothAudioLevel * 25f);
                float prior = Math.max(0f, p.distance - rayLength);
                float x1 = cx + (float) Math.cos(p.angle) * prior;
                float y1 = cy + (float) Math.sin(p.angle) * prior;
                particlePaint.setColor(adjustAlpha(p.color, p.alpha * 0.82f));
                particlePaint.setStrokeWidth(Math.max(dp(0.8f), p.size * 0.48f));
                particlePaint.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawLine(x1, y1, x, y, particlePaint);
            } else {
                drawSparkle(canvas, x, y, p.size * 1.75f,
                        p.color, p.alpha, p.angle, false);
            }
        }
        canvas.restore();
    }

    /** Draw a crisp four/eight-point celestial star rather than a circular dot. */
    private void drawSparkle(Canvas canvas, float x, float y, float size,
                             int color, float alpha, float rotation, boolean eightPoint) {
        float outer = Math.max(dp(2.2f), size);
        float inner = outer * (eightPoint ? 0.22f : 0.16f);
        float diagonal = outer * (eightPoint ? 0.48f : 0.34f);
        starPath.reset();
        starPath.moveTo(0f, -outer);
        starPath.quadTo(-inner * 0.42f, -inner * 0.42f, -diagonal, -diagonal);
        starPath.quadTo(-inner * 0.42f, -inner * 0.42f, -outer, 0f);
        starPath.quadTo(-inner * 0.42f, inner * 0.42f, -diagonal, diagonal);
        starPath.quadTo(-inner * 0.42f, inner * 0.42f, 0f, outer);
        starPath.quadTo(inner * 0.42f, inner * 0.42f, diagonal, diagonal);
        starPath.quadTo(inner * 0.42f, inner * 0.42f, outer, 0f);
        starPath.quadTo(inner * 0.42f, -inner * 0.42f, diagonal, -diagonal);
        starPath.close();
        canvas.save();
        canvas.translate(x, y);
        canvas.rotate(rotation * 57.29578f);
        particlePaint.setStyle(Paint.Style.FILL);
        particlePaint.setColor(adjustAlpha(color, alpha * 0.30f));
        canvas.drawCircle(0f, 0f, outer * 1.45f, particlePaint);
        particlePaint.setColor(adjustAlpha(color, alpha));
        canvas.drawPath(starPath, particlePaint);
        if (eightPoint) {
            particlePaint.setColor(adjustAlpha(Color.WHITE, alpha * 0.82f));
            particlePaint.setStrokeWidth(Math.max(dp(0.65f), outer * 0.075f));
            particlePaint.setStrokeCap(Paint.Cap.ROUND);
            canvas.drawLine(0f, -outer * 1.22f, 0f, outer * 1.22f, particlePaint);
        }
        canvas.restore();
    }
    private void drawOrbitRings(Canvas canvas, float cx, float cy,
                                float radius) {
        drawSingleRing(canvas, cx, cy, radius * 1.62f,
                radius * 0.52f, -24f, 0, 1f, 3.2f);
        drawSingleRing(canvas, cx, cy, radius * 1.88f,
                radius * 0.72f, 36f, 1, -0.75f, 2.8f);
        drawSingleRing(canvas, cx, cy, radius * 2.12f,
                radius * 0.42f, 68f, 2, 0.55f, 2.2f);
    }

    private void drawSingleRing(Canvas canvas, float cx, float cy,
                                float rx, float ry, float tilt,
                                int shaderIndex, float spinDirection,
                                float stroke) {
        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(tilt + rotationAngle * 0.35f * spinDirection);
        ovalRect.set(-rx, -ry, rx, ry);

        Shader shader = ringShaders[shaderIndex];
        float activeStroke = dp(stroke) * (0.9f + smoothAudioLevel * 0.35f);

        // Broad translucent pass creates a soft glow without software blur.
        ringGlowPaint.setShader(shader);
        ringGlowPaint.setStrokeWidth(activeStroke * 2.6f);
        ringGlowPaint.setAlpha(75);
        canvas.drawOval(ovalRect, ringGlowPaint);

        ringPaint.setShader(shader);
        ringPaint.setStrokeWidth(activeStroke);
        ringPaint.setAlpha(235);
        canvas.drawOval(ovalRect, ringPaint);

        ringGlowPaint.setShader(null);
        ringGlowPaint.setAlpha(255);
        ringPaint.setShader(null);
        ringPaint.setAlpha(255);
        canvas.restore();
    }

    private void drawGalaxyCore(Canvas canvas, float cx, float cy,
                                float radius) {
        canvas.save();
        canvas.translate(cx, cy);

        // Keep the galaxy at the existing visual size. During listening it
        // gently breathes with the user's microphone level while rotating.
        float listeningPulse = currentState == CallState.LISTENING
                ? (float) Math.sin(wavePhase * 0.72f) * 0.018f : 0f;
        float audioPulse = currentState == CallState.LISTENING
                ? smoothAudioLevel * 0.055f : smoothAudioLevel * 0.018f;
        float galaxyScale = 1f + listeningPulse + audioPulse;
        canvas.scale(galaxyScale, galaxyScale);
        canvas.rotate(rotationAngle);

        float halfWidth = radius * 2.12f;
        float halfHeight = radius * 0.76f;

        // Soft, localized galactic haze — it does not cover the screen.
        glowPaint.setShader(ambientShader);
        glowPaint.setAlpha(190);
        canvas.drawOval(-halfWidth, -halfHeight, halfWidth, halfHeight, glowPaint);
        glowPaint.setShader(null);
        glowPaint.setAlpha(255);

        // White nebula gas follows four broad spiral arms; the star catalogue
        // remains inside the same existing galaxy footprint.
        drawNebula(canvas, radius);

        // Thousands of visual details are represented by a stable catalogue
        // of individual stars distributed through the spiral arms and disk.
        for (int i = 0; i < GALAXY_STAR_COUNT; i++) {
            float x = galaxyStarX[i] * radius;
            float y = galaxyStarY[i] * radius;
            float size = dp(galaxyStarSize[i]);
            float alpha = galaxyStarAlpha[i];
            particlePaint.setStyle(Paint.Style.FILL);
            particlePaint.setColor(adjustAlpha(galaxyStarColor[i], alpha));
            canvas.drawCircle(x, y, size, particlePaint);

            // A small minority of brighter stars have a natural glint.
            if (galaxyStarSize[i] > 1.82f && galaxyStarAlpha[i] > 0.72f) {
                drawSparkle(canvas, x, y, size * 1.7f,
                        galaxyStarColor[i], alpha * 0.72f,
                        x * 0.015f + y * 0.01f, false);
            }
        }

        // Bright, compact nucleus with a soft surrounding core.
        corePaint.setStyle(Paint.Style.FILL);
        corePaint.setShader(centerShader);
        canvas.drawCircle(0f, 0f, radius * 0.34f, corePaint);
        corePaint.setShader(null);
        corePaint.setColor(Color.WHITE);
        canvas.drawCircle(0f, 0f, radius * 0.075f, corePaint);

        canvas.restore();
    }

    private void drawNebula(Canvas canvas, float radius) {
        if (Math.abs(cachedNebulaRadius - radius) > dp(1f)) {
            for (int arm = 0; arm < GALAXY_ARM_COUNT; arm++) {
                Path path = nebulaArmPaths[arm];
                path.reset();
                for (int step = 0; step <= 90; step++) {
                    float t = step / 90f;
                    float angle = arm * (float) (Math.PI * 2.0
                            / GALAXY_ARM_COUNT) + t * (float) (Math.PI * 5.0);
                    float r = 0.055f + t * 0.93f;
                    float x = (float) Math.cos(angle) * r * radius * 2.0f;
                    float y = (float) Math.sin(angle) * r * radius * 0.68f;
                    if (step == 0) path.moveTo(x, y);
                    else path.lineTo(x, y);
                }
            }
            cachedNebulaRadius = radius;
        }

        nebulaPaint.setStyle(Paint.Style.STROKE);
        nebulaPaint.setColor(adjustAlpha(Color.WHITE, 0.075f));
        nebulaPaint.setStrokeWidth(dp(15f));
        for (Path path : nebulaArmPaths) canvas.drawPath(path, nebulaPaint);

        nebulaPaint.setColor(adjustAlpha(Color.WHITE, 0.12f));
        nebulaPaint.setStrokeWidth(dp(7f));
        for (Path path : nebulaArmPaths) canvas.drawPath(path, nebulaPaint);

        nebulaPaint.setColor(adjustAlpha(Color.WHITE, 0.18f));
        nebulaPaint.setStrokeWidth(dp(2.2f));
        for (Path path : nebulaArmPaths) canvas.drawPath(path, nebulaPaint);

        nebulaPaint.setStyle(Paint.Style.FILL);
        for (int i = 0; i < NEBULA_CLOUD_COUNT; i++) {
            float x = nebulaCloudX[i] * radius;
            float y = nebulaCloudY[i] * radius;
            float pulse = 0.84f + 0.16f
                    * (float) Math.sin(wavePhase * 0.42f + i * 0.27f);
            float alpha = nebulaCloudAlpha[i] * pulse;
            float size = dp(nebulaCloudSize[i]);

            nebulaPaint.setColor(adjustAlpha(Color.WHITE, alpha * 0.12f));
            canvas.drawCircle(x, y, size * 2.8f, nebulaPaint);
            nebulaPaint.setColor(adjustAlpha(Color.WHITE, alpha * 0.34f));
            canvas.drawCircle(x, y, size, nebulaPaint);
        }
    }

    private void drawBottomWaveform(Canvas canvas, int width, int height,
                                    float yCenter) {
        if (yCenter > height - dp(24f)) yCenter = height - dp(48f);
        float left = width * 0.12f;
        float right = width * 0.88f;
        float span = right - left;
        float amplitude = dp(5f + smoothAudioLevel * 22f);

        wavePath.reset();
        int steps = 90;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float x = left + span * t;
            float envelope = (float) Math.sin(Math.PI * t);
            float y = yCenter + (float) (
                    Math.sin(t * Math.PI * 5f + wavePhase)
                    * Math.cos(t * Math.PI * 2f - wavePhase * 0.5f)
                    * amplitude * envelope);
            if (i == 0) wavePath.moveTo(x, y);
            else wavePath.lineTo(x, y);
        }

        waveGlowPaint.setShader(waveShader);
        waveGlowPaint.setStrokeWidth(dp(9f + smoothAudioLevel * 3f));
        waveGlowPaint.setAlpha(65);
        canvas.drawPath(wavePath, waveGlowPaint);
        wavePaint.setShader(waveShader);
        wavePaint.setStrokeWidth(dp(3.2f));
        wavePaint.setAlpha(245);
        canvas.drawPath(wavePath, wavePaint);
        waveGlowPaint.setShader(null);
        waveGlowPaint.setAlpha(255);
        wavePaint.setShader(null);
        wavePaint.setAlpha(255);
    }

    private int adjustAlpha(int color, float factor) {
        int alpha = Math.max(0, Math.min(255,
                Math.round(Color.alpha(color) * factor)));
        return Color.argb(alpha, Color.red(color),
                Color.green(color), Color.blue(color));
    }

    /** Update visual palette only; call-state logic remains in MainActivity. */
    public void setCallState(CallState state) {
        if (state == null || state == currentState) return;
        currentState = state;
        switch (state) {
            case LISTENING:
                primaryColor = Color.parseColor("#38BDF8");
                secondaryColor = Color.parseColor("#6366F1");
                accentColor = Color.parseColor("#93C5FD");
                fourthColor = Color.parseColor("#FBBF24");
                break;
            case THINKING:
                primaryColor = Color.parseColor("#A855F7");
                secondaryColor = Color.parseColor("#EC4899");
                accentColor = Color.parseColor("#FBBF24");
                fourthColor = Color.parseColor("#38BDF8");
                break;
            case SEARCHING:
                primaryColor = Color.parseColor("#22D3EE");
                secondaryColor = Color.parseColor("#3B82F6");
                accentColor = Color.parseColor("#34D399");
                fourthColor = Color.parseColor("#FBBF24");
                break;
            case SPEAKING:
                primaryColor = Color.parseColor("#38BDF8");
                secondaryColor = Color.parseColor("#A855F7");
                accentColor = Color.parseColor("#FBBF24");
                fourthColor = Color.parseColor("#EC4899");
                break;
        }

        ambientShader = null;
        sphereShader = null;
        centerShader = null;
        waveShader = null;
        for (int i = 0; i < ringShaders.length; i++) {
            ringShaders[i] = null;
            cachedRingRadii[i] = -1f;
        }
        particles.clear();
        if (state == CallState.SPEAKING) {
            for (int i = 0; i < 12; i++) spawnParticle(true);
        }
        invalidate();
    }

    /** Supply normalized PCM amplitude (0.0 to 1.0) from live audio. */
    public void setAudioLevel(float level) {
        audioLevel = Math.max(0f, Math.min(1f, level));
    }

    private void stopAnimationLoop() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
    }

    @Override
    protected void onDetachedFromWindow() {
        stopAnimationLoop();
        super.onDetachedFromWindow();
    }
}
