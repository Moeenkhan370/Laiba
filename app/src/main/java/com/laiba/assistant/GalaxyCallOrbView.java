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
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint waveGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

    private final Path wavePath = new Path();
    private final Path starPath = new Path();
    private final Path spiralPath = new Path();
    private final Path orbClipPath = new Path();
    private final RectF ovalRect = new RectF();
    private final Random random = new Random();
    private final List<StarParticle> particles = new ArrayList<>();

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

        // Keep hardware rendering; broad software blur layers can stutter on phones.
        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        seedInitialParticles();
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
        for (int i = 0; i < 65; i++) spawnParticle(true);
    }

    private void spawnParticle(boolean randomInitialDistance) {
        float angle = random.nextFloat() * (float) (Math.PI * 2.0);
        float baseSpeed = (currentState == CallState.SPEAKING
                || currentState == CallState.SEARCHING) ? dp(155f) : dp(85f);
        float speed = baseSpeed * (0.55f + random.nextFloat() * 1.2f)
                * (0.6f + smoothAudioLevel * 1.1f);
        float distance = randomInitialDistance
                ? dp(45f + random.nextFloat() * 280f) : dp(32f);
        float size = dp(1.4f + random.nextFloat() * 3f);
        int[] colors = palette();
        int color = colors[random.nextInt(colors.length)];
        boolean ray = random.nextFloat() < 0.52f;

        particles.add(new StarParticle(angle, speed, distance, size,
                0.45f + random.nextFloat() * 0.55f, color, ray));
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        startAnimationLoop();
    }

    private void startAnimationLoop() {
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

        drawStarParticles(canvas, cx, cy);

        float auraRadius = orbRadius * (2.5f + smoothAudioLevel * 0.6f);
        ensureShaders(width, orbRadius, auraRadius);

        canvas.save();
        canvas.translate(cx, cy);
        glowPaint.setShader(ambientShader);
        canvas.drawCircle(0f, 0f, auraRadius, glowPaint);
        glowPaint.setShader(null);
        canvas.restore();

        drawOrbitRings(canvas, cx, cy, orbRadius);
        drawGalaxyCore(canvas, cx, cy, orbRadius);
        drawBottomWaveform(canvas, width, height,
                cy + orbRadius * 2.35f);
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
                    new int[] {Color.parseColor("#B8F7FF"),
                            adjustAlpha(primaryColor, 0.78f),
                            adjustAlpha(secondaryColor, 0.24f),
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

        // Dark, glass-like sphere: the galaxy remains the only focal point.
        corePaint.setStyle(Paint.Style.FILL);
        corePaint.setShader(sphereShader);
        canvas.drawCircle(0f, 0f, radius, corePaint);
        corePaint.setShader(null);

        orbClipPath.reset();
        orbClipPath.addCircle(0f, 0f, radius * 0.985f, Path.Direction.CW);
        canvas.save();
        canvas.clipPath(orbClipPath);

        // Two continuous, gently curved spiral arms replace the old stack
        // of short elliptical arcs and scattered decorative star stickers.
        canvas.rotate(rotationAngle * 0.72f);
        drawSpiralArm(radius, 0f, ringShaders[1]);
        drawSpiralArm(radius, (float) Math.PI, ringShaders[2]);
        canvas.restore();

        // A small cool-toned galactic nucleus, not a moon-like white disc.
        corePaint.setShader(centerShader);
        canvas.drawCircle(0f, 0f, radius * 0.28f, corePaint);
        corePaint.setShader(null);

        // Fine, restrained edge light keeps the orb shape defined.
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setShader(null);
        ringPaint.setStrokeWidth(dp(1.35f));
        ringPaint.setColor(adjustAlpha(accentColor, 0.62f));
        canvas.drawCircle(0f, 0f, radius * 0.992f, ringPaint);

        canvas.restore();
        canvas.restore();
    }

    private void drawSpiralArm(float radius, float phase, Shader shader) {
        spiralPath.reset();
        final int steps = 120;
        final float turns = 2.15f;
        for (int i = 0; i < steps; i++) {
            float t = i / (float) (steps - 1);
            float angle = phase + t * turns * (float) (Math.PI * 2.0);
            // Gradually widening radius produces a genuine flowing spiral.
            float r = radius * (0.025f + 0.88f * t);
            float x = (float) Math.cos(angle) * r;
            float y = (float) Math.sin(angle) * r * 0.72f;
            if (i == 0) spiralPath.moveTo(x, y);
            else spiralPath.lineTo(x, y);
        }

        ringGlowPaint.setShader(shader);
        ringGlowPaint.setStrokeCap(Paint.Cap.ROUND);
        ringGlowPaint.setStrokeJoin(Paint.Join.ROUND);
        ringGlowPaint.setStyle(Paint.Style.STROKE);
        ringGlowPaint.setStrokeWidth(dp(9f + smoothAudioLevel * 2.5f));
        ringGlowPaint.setAlpha(58);
        canvas.drawPath(spiralPath, ringGlowPaint);

        ringPaint.setShader(shader);
        ringPaint.setStrokeCap(Paint.Cap.ROUND);
        ringPaint.setStrokeJoin(Paint.Join.ROUND);
        ringPaint.setStyle(Paint.Style.STROKE);
        ringPaint.setStrokeWidth(dp(3.1f + smoothAudioLevel * 1.1f));
        ringPaint.setAlpha(205);
        canvas.drawPath(spiralPath, ringPaint);

        ringGlowPaint.setShader(null);
        ringGlowPaint.setAlpha(255);
        ringPaint.setShader(null);
        ringPaint.setAlpha(255);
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

    @Override
    protected void onDetachedFromWindow() {
        if (animator != null) {
            animator.cancel();
            animator = null;
        }
        super.onDetachedFromWindow();
    }
}
