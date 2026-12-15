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
 * Full-screen animated galaxy visual for Laiba Call Mode.
 * Audio amplitude is supplied by MainActivity from live PCM16 audio.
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
        boolean trail;

        StarParticle(float angle, float speed, float distance,
                     float size, float alpha, int color, boolean trail) {
            this.angle = angle;
            this.speed = speed;
            this.distance = distance;
            this.size = size;
            this.alpha = alpha;
            this.color = color;
            this.trail = trail;
        }
    }

    private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint corePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint particlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wavePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path wavePath = new Path();
    private final RectF ovalRect = new RectF();
    private final Random random = new Random();
    private final List<StarParticle> particles = new ArrayList<>();

    private volatile float audioLevel = 0.08f;
    private float smoothAudioLevel = 0.08f;
    private CallState currentState = CallState.LISTENING;
    private float rotationAngle;
    private float wavePhase;

    private int primaryColor = Color.parseColor("#38BDF8");
    private int secondaryColor = Color.parseColor("#A855F7");
    private int accentColor = Color.parseColor("#FBBF24");

    private ValueAnimator animator;
    private long lastFrameTime;

    private RadialGradient ambientShader;
    private RadialGradient coreShader;
    private float cachedGlowRadius = -1f;
    private float cachedCoreRadius = -1f;
    private int cachedPrimary;
    private int cachedSecondary;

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
        wavePaint.setStyle(Paint.Style.STROKE);
        wavePaint.setStrokeCap(Paint.Cap.ROUND);
        setLayerType(View.LAYER_TYPE_HARDWARE, null);
        seedInitialParticles();
    }

    private float dp(float value) {
        return value * getResources().getDisplayMetrics().density;
    }

    private void seedInitialParticles() {
        particles.clear();
        for (int i = 0; i < 48; i++) {
            spawnParticle(true);
        }
    }

    private void spawnParticle(boolean randomInitialDistance) {
        float angle = random.nextFloat() * (float) (Math.PI * 2.0);
        float baseSpeed =
            (currentState == CallState.SPEAKING ||
             currentState == CallState.SEARCHING) ? dp(135f) : dp(75f);
        float speed = baseSpeed * (0.6f + random.nextFloat() * 1.1f)
            * (0.65f + smoothAudioLevel);
        float distance = randomInitialDistance
            ? dp(35f + random.nextFloat() * 240f) : dp(25f);
        float size = dp(1.6f + random.nextFloat() * 3.2f);
        float alpha = 0.45f + random.nextFloat() * 0.55f;

        int[] palette = {primaryColor, secondaryColor, accentColor, Color.WHITE};
        int color = palette[random.nextInt(palette.length)];
        boolean trail = random.nextFloat() < 0.45f;

        particles.add(new StarParticle(
            angle, speed, distance, size, alpha, color, trail));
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
        smoothAudioLevel +=
            (audioLevel - smoothAudioLevel) * Math.min(1f, dt * 10f);

        float speedMultiplier =
            (currentState == CallState.THINKING ||
             currentState == CallState.SEARCHING)
                ? 2.1f : (1f + smoothAudioLevel * 1.4f);

        rotationAngle = (rotationAngle + dt * 36f * speedMultiplier) % 360f;
        wavePhase += dt * (4.5f + smoothAudioLevel * 8f);

        float maxRadius = Math.max(getWidth(), getHeight()) * 0.65f;
        if (maxRadius <= 0f) maxRadius = dp(600f);

        Iterator<StarParticle> iterator = particles.iterator();
        while (iterator.hasNext()) {
            StarParticle particle = iterator.next();
            particle.distance += particle.speed * dt
                * (0.5f + smoothAudioLevel * 1.5f);
            particle.angle += dt * 0.18f * (particle.speed / dp(100f));

            float progress = particle.distance / maxRadius;
            particle.alpha = Math.max(0f,
                (1f - progress) * (0.55f + smoothAudioLevel * 0.45f));

            if (particle.distance >= maxRadius || particle.alpha <= 0.02f) {
                iterator.remove();
            }
        }

        int targetCount = 45 + Math.round(smoothAudioLevel * 45f);
        while (particles.size() < targetCount) spawnParticle(false);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);

        int width = getWidth();
        int height = getHeight();
        if (width <= 0 || height <= 0) return;

        float centerX = width * 0.5f;
        float centerY = height * 0.44f;
        float baseRadius = Math.min(width, height) * 0.18f;
        float orbRadius = baseRadius * (1f + smoothAudioLevel * 0.18f);

        drawStarParticles(canvas, centerX, centerY);

        float glowRadius = orbRadius * (2.3f + smoothAudioLevel * 0.7f);
        ensureShaders(orbRadius, glowRadius);

        canvas.save();
        canvas.translate(centerX, centerY);
        glowPaint.setShader(ambientShader);
        canvas.drawCircle(0f, 0f, glowRadius, glowPaint);
        glowPaint.setShader(null);
        canvas.restore();

        drawOrbitRings(canvas, centerX, centerY, orbRadius);
        drawGalaxyCore(canvas, centerX, centerY, orbRadius);
        drawBottomWaveform(canvas, width, height,
            centerY + orbRadius * 2.25f);
    }

    private void ensureShaders(float orbRadius, float glowRadius) {
        boolean colorsChanged = cachedPrimary != primaryColor
            || cachedSecondary != secondaryColor;

        if (ambientShader == null || colorsChanged
                || Math.abs(cachedGlowRadius - glowRadius) > dp(2f)) {
            ambientShader = new RadialGradient(
                0f, 0f, glowRadius,
                new int[] {
                    adjustAlpha(primaryColor, 0.34f),
                    adjustAlpha(secondaryColor, 0.16f),
                    Color.TRANSPARENT
                },
                new float[] {0f, 0.55f, 1f},
                Shader.TileMode.CLAMP
            );
            cachedGlowRadius = glowRadius;
        }

        if (coreShader == null || colorsChanged
                || Math.abs(cachedCoreRadius - orbRadius) > dp(2f)) {
            coreShader = new RadialGradient(
                0f, 0f, orbRadius,
                new int[] {
                    Color.WHITE,
                    Color.parseColor("#93C5FD"),
                    secondaryColor,
                    Color.parseColor("#0F172A")
                },
                new float[] {0f, 0.28f, 0.72f, 1f},
                Shader.TileMode.CLAMP
            );
            cachedCoreRadius = orbRadius;
        }

        cachedPrimary = primaryColor;
        cachedSecondary = secondaryColor;
    }

    private void drawStarParticles(Canvas canvas, float cx, float cy) {
        for (StarParticle particle : particles) {
            float x2 = cx + (float) Math.cos(particle.angle)
                * particle.distance;
            float y2 = cy + (float) Math.sin(particle.angle)
                * particle.distance;

            particlePaint.setColor(adjustAlpha(
                particle.color, particle.alpha));

            if (particle.trail) {
                float trailLength = dp(12f + smoothAudioLevel * 28f);
                float priorDistance =
                    Math.max(0f, particle.distance - trailLength);
                float x1 = cx + (float) Math.cos(particle.angle)
                    * priorDistance;
                float y1 = cy + (float) Math.sin(particle.angle)
                    * priorDistance;
                particlePaint.setStrokeWidth(
                    Math.max(dp(1.2f), particle.size * 0.65f));
                particlePaint.setStrokeCap(Paint.Cap.ROUND);
                canvas.drawLine(x1, y1, x2, y2, particlePaint);
            } else {
                canvas.drawCircle(x2, y2, particle.size, particlePaint);
            }
        }
    }

    private void drawOrbitRings(Canvas canvas, float cx, float cy,
                                float orbRadius) {
        drawOrbitRing(canvas, cx, cy, orbRadius,
            1.55f, 0.38f, 22f, primaryColor, 3.2f);
        drawOrbitRing(canvas, cx, cy, orbRadius,
            1.82f, 0.52f, -34f, secondaryColor, 2.6f);
        drawOrbitRing(canvas, cx, cy, orbRadius,
            2.10f, 0.32f, 48f, accentColor, 2f);
    }

    private void drawOrbitRing(Canvas canvas, float cx, float cy,
                               float orbRadius, float xScale, float yScale,
                               float tilt, int color, float stroke) {
        float rx = orbRadius * xScale;
        float ry = rx * yScale;

        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(rotationAngle * 0.65f + tilt);

        ovalRect.set(-rx, -ry, rx, ry);
        ringPaint.setStrokeWidth(dp(stroke)
            * (0.9f + smoothAudioLevel * 0.35f));
        ringPaint.setColor(adjustAlpha(color, 0.68f));
        canvas.drawOval(ovalRect, ringPaint);

        ringPaint.setStrokeWidth(dp(stroke) * 1.45f);
        ringPaint.setColor(adjustAlpha(Color.WHITE, 0.72f));
        canvas.drawArc(ovalRect, -25f, 55f, false, ringPaint);

        canvas.restore();
    }

    private void drawGalaxyCore(Canvas canvas, float cx, float cy,
                                float orbRadius) {
        canvas.save();
        canvas.translate(cx, cy);
        canvas.rotate(rotationAngle);

        corePaint.setShader(coreShader);
        canvas.drawCircle(0f, 0f, orbRadius, corePaint);
        corePaint.setShader(null);

        ringPaint.setStrokeWidth(Math.max(dp(2f), orbRadius * 0.055f));
        for (int arm = 0; arm < 2; arm++) {
            float startDegrees = arm * 180f;
            for (int step = 0; step < 5; step++) {
                float radius = orbRadius * (0.18f + step * 0.15f);
                ovalRect.set(-radius, -radius * 0.72f,
                    radius, radius * 0.72f);
                ringPaint.setColor(adjustAlpha(
                    arm == 0 ? primaryColor : accentColor,
                    0.55f - step * 0.08f));
                canvas.drawArc(ovalRect,
                    startDegrees + step * 28f, 68f, false, ringPaint);
            }
        }

        ringPaint.setStrokeWidth(dp(2.5f));
        ringPaint.setColor(adjustAlpha(primaryColor, 0.85f));
        canvas.drawCircle(0f, 0f, orbRadius, ringPaint);

        canvas.restore();
    }

    private void drawBottomWaveform(Canvas canvas, int width, int height,
                                    float yCenter) {
        if (yCenter > height - dp(24f)) yCenter = height - dp(48f);

        float left = width * 0.12f;
        float right = width * 0.88f;
        float span = right - left;
        float amplitude = dp(6f + smoothAudioLevel * 24f);

        wavePath.reset();
        int steps = 80;
        for (int i = 0; i <= steps; i++) {
            float t = i / (float) steps;
            float x = left + span * t;
            float envelope = (float) Math.sin(Math.PI * t);
            float y = yCenter + (float) (
                Math.sin(t * Math.PI * 5.0 + wavePhase)
                * Math.cos(t * Math.PI * 2.0 - wavePhase * 0.5)
                * amplitude * envelope
            );

            if (i == 0) wavePath.moveTo(x, y);
            else wavePath.lineTo(x, y);
        }

        LinearGradient gradient = new LinearGradient(
            left, yCenter, right, yCenter,
            new int[] {
                Color.TRANSPARENT, primaryColor, secondaryColor,
                primaryColor, Color.TRANSPARENT
            },
            new float[] {0f, 0.25f, 0.5f, 0.75f, 1f},
            Shader.TileMode.CLAMP
        );

        wavePaint.setShader(gradient);
        wavePaint.setStrokeWidth(dp(3.2f));
        canvas.drawPath(wavePath, wavePaint);
        wavePaint.setShader(null);
    }

    private int adjustAlpha(int color, float factor) {
        int alpha = Math.max(0, Math.min(255,
            Math.round(Color.alpha(color) * factor)));
        return Color.argb(alpha, Color.red(color),
            Color.green(color), Color.blue(color));
    }

    public void setCallState(CallState state) {
        if (state == null || state == currentState) return;

        currentState = state;
        switch (state) {
            case LISTENING:
                primaryColor = Color.parseColor("#38BDF8");
                secondaryColor = Color.parseColor("#6366F1");
                accentColor = Color.parseColor("#93C5FD");
                break;
            case THINKING:
                primaryColor = Color.parseColor("#A855F7");
                secondaryColor = Color.parseColor("#EC4899");
                accentColor = Color.parseColor("#FBBF24");
                break;
            case SEARCHING:
                primaryColor = Color.parseColor("#22D3EE");
                secondaryColor = Color.parseColor("#3B82F6");
                accentColor = Color.parseColor("#34D399");
                break;
            case SPEAKING:
                primaryColor = Color.parseColor("#38BDF8");
                secondaryColor = Color.parseColor("#A855F7");
                accentColor = Color.parseColor("#FBBF24");
                break;
        }

        ambientShader = null;
        coreShader = null;
        seedInitialParticles();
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
