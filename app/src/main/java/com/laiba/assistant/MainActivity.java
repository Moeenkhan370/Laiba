package com.laiba.assistant;

import android.app.Activity;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.location.Geocoder;
import android.location.Address;
import android.content.res.Configuration;

import android.os.Build;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.File;
import java.io.FileOutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.security.KeyStore;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;





import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.RadialGradient;
import android.graphics.Shader;
import android.view.animation.LinearInterpolator;

import android.os.Bundle;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.*;

public class MainActivity extends Activity {
    private final int bg = Color.rgb(4, 7, 20);
    private final int panel = Color.rgb(19, 25, 49);
    private final int blue = Color.rgb(24, 113, 255);
    private final int cyan = Color.rgb(0, 205, 255);
    private final int purple = Color.rgb(151, 65, 255);
    private FrameLayout root;
    private LinearLayout page;
    private int setupPage = 0;
    private TextView callStatusText;
    private TextView goButton;
    private LaibaOrbTextureView laibaOrbTextureView;

    // Voice-controlled navigation preview UI.

    private GeminiLiveSession geminiLiveSession;
    private AudioInputManager audioInputManager;
    private AudioOutputManager audioOutputManager;
    private String geminiApiKey;
    private android.media.MediaPlayer apiWelcomePlayer;
    private volatile boolean listening;
    private ConversationMemoryStore conversationMemoryStore;
    private CallMemoryStore callMemoryStore;
    private FavoritesMemoryStore favoritesMemoryStore;
    private PersonalMemoryStore personalMemoryStore;
    private MemoryRetriever memoryRetriever;
    private ModeManager modeManager;

    // Conversation transcripts remain in RAM only.
    private static final class ConversationTranscriptEntry {
        final String speaker;
        final String text;

        ConversationTranscriptEntry(String speaker, String text) {
            this.speaker = speaker;
            this.text = text;
        }
    }

    private final Object conversationTranscriptLock = new Object();

    private final java.util.ArrayList<ConversationTranscriptEntry>
        conversationTranscript = new java.util.ArrayList<>();

    // Saved device location is acquired once during app startup.
    private boolean locationFetchInProgress;
    private String liveLocationContext = "";

    // GPS tracking and compact map exist only during Destination Preview.

    // Conversation state machine.
    private static final String STATE_LISTENING = "Listening...";
    private static final String STATE_THINKING = "Thinking...";
    private static final String STATE_SPEAKING = "Speaking...";

    private volatile boolean modelGenerating;
    private volatile boolean modelSpeaking;
    private volatile boolean searchInProgress;
    private volatile boolean microphoneMuted;

    // Automatic semantic end-of-call state.
    private volatile boolean endCallRequested;
    private volatile boolean endCallTurnComplete;
    private boolean endCallCheckScheduled;

    private TextView muteButton;
    private FrameLayout chatToggleButton;
    private FrameLayout chatBoardOverlay;
    private String liveUserDraftText = "";
    private String liveLaibaDraftText = "";
    private LinearLayout chatMessagesContainer;
    private ScrollView chatScrollView;
    private boolean chatBoardOpen;
    private android.media.AudioManager audioManager;
    private Object audioFocusRequest;

    private android.window.OnBackInvokedCallback backCallback;




    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        ReminderNotificationSystem.restore(getApplicationContext());
        conversationMemoryStore = new ConversationMemoryStore(getFilesDir());
        callMemoryStore = new CallMemoryStore(getFilesDir());
        callMemoryStore.recoverPendingCall(conversationMemoryStore);
        favoritesMemoryStore = new FavoritesMemoryStore(getFilesDir());
        personalMemoryStore = new PersonalMemoryStore(getFilesDir());
        liveLocationContext = personalMemoryStore.getSavedLocationContext();
        memoryRetriever = new MemoryRetriever(getFilesDir());
        modeManager = new ModeManager(getApplicationContext());
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> handleBackNavigation();
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT,
                backCallback
            );
        }

        initializePersonalLocationOnce();
        showSplash();
        new android.os.Handler(android.os.Looper.getMainLooper())
            .postDelayed(this::requestReminderPermissionsIfNeeded, 700L);
    }


    // Rotation is handled in-place; do not reload the app or restart Call Mode.
    @Override public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        positionLaibaOrb();
    }

    private void positionLaibaOrb() {
        FrameLayout currentRoot = root;
        LaibaOrbTextureView currentOrb = laibaOrbTextureView;
        if (currentRoot == null || currentOrb == null) return;

        // Orbit is the single full-screen Call Mode visual renderer.
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START);
        currentOrb.setLayoutParams(params);
    }

    @Override protected void onDestroy() {
        stopApiWelcomeAudio();
        stopListening(false);

        ConversationMemoryStore memoryStore = conversationMemoryStore;
        if (memoryStore != null) {
            memoryStore.awaitPendingWrites();
        }

        if (Build.VERSION.SDK_INT >= 33 && backCallback != null) {
            getOnBackInvokedDispatcher()
                .unregisterOnBackInvokedCallback(backCallback);
            backCallback = null;
        }
        super.onDestroy();
    }


    private boolean hasInternetConnection() {
        return InternetConnectionManager.hasValidatedInternet(this);
    }


    private GradientDrawable shape(int color, int radius, int stroke, int strokeColor) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(radius);
        if (stroke > 0) d.setStroke(stroke, strokeColor);
        return d;
    }
    private TextView text(String s, int size, int color, boolean bold) {
        TextView t = new TextView(this); t.setText(s); t.setTextSize(size);
        t.setTextColor(color); t.setGravity(Gravity.CENTER);
        if (bold) t.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        return t;
    }
    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.VERTICAL);
        l.setGravity(Gravity.CENTER_HORIZONTAL); return l;
    }
    private LinearLayout row() {
        LinearLayout l = new LinearLayout(this); l.setOrientation(LinearLayout.HORIZONTAL);
        l.setGravity(Gravity.CENTER_VERTICAL); return l;
    }
    private void addFrozenShaderBackground() {
        LaibaOrbTextureView backgroundView = new LaibaOrbTextureView(this);
        // Reuse the existing shader, but leave its motion clock stopped.
        // It renders one frame and then waits without continuous GPU work.
        backgroundView.setOrbVisible(false);
        backgroundView.setAnimationEnabled(true);
        root.addView(backgroundView, 0,
            new FrameLayout.LayoutParams(-1, -1));
    }

    private void base() {
        root = new FrameLayout(this); root.setBackgroundColor(bg);
        page = column(); page.setPadding(22, 18, 22, 18);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        addFrozenShaderBackground();
        setContentView(root);

        // Keep screens clear of the Android status and navigation bars.
        root.setOnApplyWindowInsetsListener((v, insets) -> {
            int topInset;
            int bottomInset;
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                int bars = android.view.WindowInsets.Type.statusBars()
                    | android.view.WindowInsets.Type.navigationBars()
                    | android.view.WindowInsets.Type.displayCutout();
                android.graphics.Insets safe = insets.getInsets(bars);
                topInset = safe.top;
                bottomInset = safe.bottom;
            } else {
                topInset = insets.getSystemWindowInsetTop();
                bottomInset = insets.getSystemWindowInsetBottom();
            }
            page.setPadding(
                dp(22), topInset + dp(18),
                dp(22), bottomInset + dp(18)
            );
            return insets;
        });
        root.requestApplyInsets();
    }
    private void gap(LinearLayout l, int h) {
        View v = new View(this); l.addView(v, new LinearLayout.LayoutParams(1, h));
    }
    private TextView pill(String label, int color) {
        TextView t = text(label, 15, Color.WHITE, true);
        t.setPadding(18, 15, 18, 15); t.setBackground(shape(color, 48, 0, color));
        return t;
    }
    private TextView orb(int size) {
        TextView o = text("✦", size, Color.WHITE, true);
        GradientDrawable g = new GradientDrawable(GradientDrawable.Orientation.TL_BR,
                new int[]{cyan, blue, purple});
        g.setShape(GradientDrawable.OVAL); g.setStroke(3, Color.rgb(105,190,255));
        o.setBackground(g); o.setElevation(18); return o;
    }


    // Compact animated status pill. It occupies the original status label slot.
    private final class AnimatedStatusTextView extends TextView {
        private final StatusGlyphDrawable glyph = new StatusGlyphDrawable();
        private ValueAnimator pulseAnimator;

        AnimatedStatusTextView() {
            super(MainActivity.this);
            setTextSize(14);
            setGravity(Gravity.CENTER);
            setIncludeFontPadding(false);
            setSingleLine(true);
            setPadding(0, 0, 0, 0);
            setCompoundDrawablePadding(dp(5));
            glyph.setBounds(0, 0, dp(18), dp(18));
            setCompoundDrawablesRelative(glyph, null, null, null);
            updateStatusStyle("Call Mode");
        }

        @Override
        public void setText(CharSequence value, BufferType type) {
            super.setText(value, type);
            if (glyph != null) {
                updateStatusStyle(value == null ? "" : value.toString());
            }
        }

        private void updateStatusStyle(String value) {
            String state = value.toLowerCase(java.util.Locale.US);
            int mode;
            int color;

            if (state.contains("finishing farewell")) {
                mode = 5;
                color = 0xffffa77a;
            } else if (state.equals("call mode")) {
                mode = 5;
                color = 0xffa99bff;
            } else if (state.contains("connect") || state.contains("starting audio")) {
                mode = 4;
                color = 0xff83baff;
            } else if (state.contains("search")) {
                mode = 3;
                color = 0xffffc96f;
            } else if (state.contains("think")) {
                mode = 1;
                color = 0xffc5a0ff;
            } else if (state.contains("speak")) {
                mode = 2;
                color = 0xff70e8b5;
            } else if (state.contains("listen")) {
                mode = 0;
                color = 0xff65e7ff;
            } else {
                mode = 5;
                color = 0xffb8c7e8;
            }

            glyph.setMode(mode, color);
            setTextColor(color);
            setBackground(null);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (pulseAnimator == null) {
                pulseAnimator = ValueAnimator.ofFloat(0f, 1f);
                pulseAnimator.setDuration(1250L);
                pulseAnimator.setRepeatCount(ValueAnimator.INFINITE);
                pulseAnimator.setInterpolator(new LinearInterpolator());
                pulseAnimator.addUpdateListener(animation ->
                        glyph.setPhase((float) animation.getAnimatedValue()));
            }
            if (!pulseAnimator.isStarted()) pulseAnimator.start();
        }

        @Override
        protected void onDetachedFromWindow() {
            if (pulseAnimator != null) pulseAnimator.cancel();
            super.onDetachedFromWindow();
        }
    }

    // Small state-specific glyphs animate without changing the call layout.
    private final class StatusGlyphDrawable
            extends android.graphics.drawable.Drawable {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private int mode = 5;
        private int color = 0xffb8c7e8;
        private float phase;
        private int alpha = 255;

        void setMode(int nextMode, int nextColor) {
            mode = nextMode;
            color = nextColor;
            invalidateSelf();
        }

        void setPhase(float value) {
            phase = value;
            invalidateSelf();
        }

        @Override
        public void draw(Canvas canvas) {
            android.graphics.Rect area = getBounds();
            float scale = Math.min(area.width(), area.height()) / 18f;
            if (scale <= 0f) return;

            canvas.save();
            canvas.translate(area.left, area.top);
            canvas.scale(scale, scale);
            paint.setColor(color);
            paint.setAlpha(alpha);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(1.7f);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);

            if (mode == 0) {
                // Listening: soft, expanding audio waves.
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(9f, 9f, 1.5f, paint);
                paint.setStyle(Paint.Style.STROKE);
                float spread = 1.5f + 0.8f * (float) Math.sin(phase * Math.PI * 2);
                bounds.set(4f - spread * 0.25f, 4f, 14f + spread * 0.25f, 14f);
                canvas.drawArc(bounds, -58f, 116f, false, paint);
                bounds.set(1.5f, 1.5f, 16.5f, 16.5f);
                paint.setAlpha((int) (alpha * (0.45f + 0.35f * phase)));
                canvas.drawArc(bounds, -58f, 116f, false, paint);
            } else if (mode == 1) {
                // Thinking: three gently pulsing thought dots.
                paint.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 3; i++) {
                    float wave = 0.5f + 0.5f
                            * (float) Math.sin((phase * 2.0 + i * 0.22) * Math.PI);
                    paint.setAlpha((int) (alpha * (0.38f + 0.62f * wave)));
                    canvas.drawCircle(4f + i * 5f, 9f - wave * 1.2f,
                            1.45f, paint);
                }
            } else if (mode == 2) {
                // Speaking: a live five-bar voice waveform.
                paint.setStyle(Paint.Style.FILL);
                for (int i = 0; i < 5; i++) {
                    float wave = Math.abs((float) Math.sin(
                            phase * Math.PI * 2f + i * 0.92f));
                    float height = 4f + wave * 9f;
                    canvas.drawRoundRect(2f + i * 3.5f,
                            9f - height / 2f, 4f + i * 3.5f,
                            9f + height / 2f, 1f, 1f, paint);
                }
            } else if (mode == 3) {
                // Searching: magnifier with a subtle rotating sweep.
                bounds.set(2.5f, 2.5f, 12.5f, 12.5f);
                canvas.drawArc(bounds, phase * 360f, 300f, false, paint);
                canvas.drawLine(11f, 11f, 16f, 16f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(7.5f, 7.5f, 1.1f, paint);
            } else if (mode == 4) {
                // Connecting: signal tower and pulsing connection arcs.
                canvas.drawLine(9f, 7f, 9f, 15.5f, paint);
                canvas.drawLine(5.5f, 15.5f, 12.5f, 15.5f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(9f, 5f, 1.5f, paint);
                paint.setStyle(Paint.Style.STROKE);
                float sweep = 0.55f + 0.45f
                        * (float) Math.sin(phase * Math.PI * 2f);
                paint.setAlpha((int) (alpha * (0.4f + 0.6f * sweep)));
                bounds.set(4f, 0.5f, 14f, 10.5f);
                canvas.drawArc(bounds, 218f, 104f, false, paint);
                bounds.set(1f, -2.5f, 17f, 13.5f);
                paint.setAlpha((int) (alpha * (0.25f + 0.45f * (1f - sweep))));
                canvas.drawArc(bounds, 218f, 104f, false, paint);
            } else {
                paint.setStyle(Paint.Style.STROKE);
                bounds.set(3f, 3f, 15f, 15f);
                canvas.drawCircle(9f, 9f, 5.5f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(9f, 9f, 1.6f, paint);
            }

            canvas.restore();
        }

        @Override
        public void setAlpha(int value) {
            alpha = Math.max(0, Math.min(255, value));
            invalidateSelf();
        }

        @Override
        public void setColorFilter(android.graphics.ColorFilter filter) {
            paint.setColorFilter(filter);
            invalidateSelf();
        }

        @Override
        public int getOpacity() {
            return android.graphics.PixelFormat.TRANSLUCENT;
        }
    }

    private TextView createBackButton() {
        TextView back = text("‹", 34, Color.WHITE, true);
        back.setGravity(Gravity.CENTER);
        back.setIncludeFontPadding(false);
        back.setContentDescription("Back");

        GradientDrawable gradient = new GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            new int[]{cyan, blue, purple}
        );
        gradient.setShape(GradientDrawable.OVAL);
        gradient.setStroke(dp(1.5f), 0xffc5f4ff);

        back.setBackground(gradient);
        back.setElevation(dp(8));
        return back;
    }

    private void showSplash() {
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );

        root = new FrameLayout(this);
        root.setBackgroundColor(bg);

        page = column();
        page.setPadding(dp(20), dp(12), dp(20), dp(12));
        page.setGravity(Gravity.CENTER_HORIZONTAL);

        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        root.addView(new SplashHeartsView(),
            new FrameLayout.LayoutParams(-1, -1));
        addFrozenShaderBackground();
        setContentView(root);

        View topSpace = new View(this);
        page.addView(topSpace,
            new LinearLayout.LayoutParams(1, 0, 0.45f));

        // Use the same live OpenGL ES orbit renderer as Call Mode,
        // keeping the existing splash logo slot at exactly 250 x 250 dp.
        LaibaOrbTextureView splashOrb = new LaibaOrbTextureView(this);
        // Render only the live orb here; keep the full-screen shader behind it.
        splashOrb.setOpaque(false);
        splashOrb.setTransparentBackground(true);
        splashOrb.setAnimationEnabled(true);
        splashOrb.setMotionEnabled(true);
        page.addView(splashOrb,
            new LinearLayout.LayoutParams(dp(250), dp(250)));

        gap(page, 10);
        page.addView(text("Laiba", 48, Color.WHITE, true));
        page.addView(text("Your AI Assistant", 19,
            0xffc9d3f5, false));

        gap(page, 12);

        SplashWaveView wave = new SplashWaveView();
        page.addView(wave,
            new LinearLayout.LayoutParams(-1, dp(48)));

        gap(page, 18);

        LinearLayout card = column();
        card.setGravity(Gravity.CENTER);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(shape(panel, dp(25), dp(1), 0xff315bce));

        TextView loading = text("Preparing your AI experience",
            16, Color.WHITE, true);
        card.addView(loading);

        gap(card, 12);

        LinearLayout progressRow = row();

        ProgressBar progress = new ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setMax(100);
        progress.setProgress(0);
        progress.setProgressTintList(
            android.content.res.ColorStateList.valueOf(cyan));
        progress.setProgressBackgroundTintList(
            android.content.res.ColorStateList.valueOf(0xff172653));

        progressRow.addView(progress,
            new LinearLayout.LayoutParams(0, dp(7), 1));

        TextView percent = text("0%", 16, Color.WHITE, true);
        LinearLayout.LayoutParams percentParams =
            new LinearLayout.LayoutParams(dp(48), dp(30));
        percentParams.leftMargin = dp(10);
        progressRow.addView(percent, percentParams);

        card.addView(progressRow);
        page.addView(card,
            new LinearLayout.LayoutParams(-1, -2));

        gap(page, 20);

        page.addView(text("Powered by Gemini",
            15, 0xffdbe5ff, true));

        View bottomSpace = new View(this);
        page.addView(bottomSpace,
            new LinearLayout.LayoutParams(1, 0, 0.45f));

        ValueAnimator loadingAnimator =
            ValueAnimator.ofInt(0, 100);

        loadingAnimator.setDuration(4200);
        loadingAnimator.setInterpolator(new LinearInterpolator());

        loadingAnimator.addUpdateListener(animation -> {
            int value = (int) animation.getAnimatedValue();
            progress.setProgress(value);
            percent.setText(value + "%");
        });

        loadingAnimator.addListener(
            new android.animation.AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(
                    android.animation.Animator animation) {
                    startStoredKeyCheck();
                }
            });

        root.post(loadingAnimator::start);
    }


    // Animated falling hearts: UI-only splash decoration.
    private class SplashHeartsView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = System.currentTimeMillis();
        private final int[] colors = {
            0xffff4778, 0xffff9f43, 0xffffd166, 0xff7bed9f,
            0xff2ed6c5, 0xff45b8ff, 0xff6979ff, 0xffa66bff,
            0xffe85cff, 0xffff6fae, 0xffff5b91, 0xff8be9fd
        };

        SplashHeartsView() {
            super(MainActivity.this);
            setClickable(false);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float elapsed = (System.currentTimeMillis() - start) / 1000f;
            float width = getWidth();
            float height = getHeight();

            paint.setTypeface(Typeface.DEFAULT);
            paint.setTextAlign(Paint.Align.CENTER);

            for (int i = 0; i < 28; i++) {
                float speed = dp(35 + (i % 5) * 12);
                float phase = (i * height * 2f / 28f);
                float travel = (elapsed * speed + phase) % (height * 2f);
                float y = travel <= height ? travel : height * 2f - travel;

                float x = width * ((i * 73 % 100) / 100f);
                x += (float)Math.sin(elapsed * 1.2f + i) * dp(9);
                x += (float)Math.sin(elapsed * 0.65f + i * 1.7f) * dp(5);

                paint.setColor(colors[i % colors.length]);
                paint.setAlpha(175);
                paint.setTextSize(dp(12 + (i % 4) * 2));

                float rotation = (float)Math.sin(elapsed * 1.5f + i * 1.3f) * 28f;
                canvas.save();
                canvas.rotate(rotation, x, y);
                canvas.drawText("♥", x, y, paint);
                canvas.restore();
            }

            postInvalidateDelayed(32);
        }
    }

    private class SplashOrbView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = System.currentTimeMillis();
        private final float radiusDp;

        SplashOrbView() {
            this(72f);
        }

        SplashOrbView(float radiusDp) {
            super(MainActivity.this);
            this.radiusDp = radiusDp;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float cx = getWidth() / 2f;
            float cy = getHeight() / 2f;
            float r = dp(radiusDp);
            float t = (System.currentTimeMillis() - start) / 1000f;

            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(dp(1.5f));

            for (int i = 0; i < 3; i++) {
                paint.setColor(i == 1 ? 0xff00cdff : 0xff674dff);
                canvas.save();
                canvas.rotate(t * (i % 2 == 0 ? 25 : -35) + i * 55,
                    cx, cy);
                canvas.drawOval(new RectF(
                    cx - r * (1.45f + i * .12f),
                    cy - r * (.42f + i * .08f),
                    cx + r * (1.45f + i * .12f),
                    cy + r * (.42f + i * .08f)
                ), paint);
                canvas.restore();
            }

            paint.setStyle(Paint.Style.FILL);
            paint.setShader(new RadialGradient(
                cx - r * .25f, cy - r * .3f,
                r * 1.5f,
                new int[]{0xffb8ffff, 0xff00cfff,
                    0xff315bff, 0xff873bff},
                null, Shader.TileMode.CLAMP));

            canvas.drawCircle(cx, cy, r, paint);
            paint.setShader(null);

            paint.setColor(Color.WHITE);
            paint.setTextAlign(Paint.Align.CENTER);
            paint.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            paint.setTextSize(dp(75));
            canvas.drawText("✦", cx, cy + dp(25), paint);

            paint.setColor(0xff00dfff);
            for (int i = 0; i < 12; i++) {
                float a = t + i * .523f;
                float x = cx + (float)Math.cos(a) * r * 1.65f;
                float y = cy + (float)Math.sin(a) * r * .9f;
                canvas.drawCircle(x, y, dp(2), paint);
            }

            postInvalidateDelayed(16);
        }
    }

    private class SplashWaveView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final long start = System.currentTimeMillis();

        SplashWaveView() {
            super(MainActivity.this);
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);

            float t = (System.currentTimeMillis() - start) / 180f;
            float center = getWidth() / 2f;
            float base = getHeight() / 2f;

            for (int i = 0; i < 25; i++) {
                float x = center + (i - 12) * dp(5);
                float h = dp(7) + dp(25) *
                    Math.abs((float)Math.sin(t + i * .55f));

                paint.setColor(i < 12 ?
                    0xff00dfff : 0xffa15bff);

                canvas.drawRoundRect(
                    x, base - h / 2,
                    x + dp(2.5f), base + h / 2,
                    dp(3), dp(3), paint);
            }

            postInvalidateDelayed(35);
        }
    }


    private void showVerification() {
        setupPage = 0;
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);

        root = new FrameLayout(this);
        root.setBackgroundColor(bg);
        page = column();
        page.setPadding(dp(22), dp(10), dp(22), dp(10));
        page.setGravity(Gravity.CENTER_HORIZONTAL);

        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        addFrozenShaderBackground();
        setContentView(root);

        View topSpace = new View(this);
        page.addView(topSpace,
            new LinearLayout.LayoutParams(1, 0, 0.3f));

        SplashOrbView orb = new SplashOrbView();
        page.addView(orb,
            new LinearLayout.LayoutParams(dp(180), dp(180)));

        gap(page, 8);
        page.addView(text("Laiba", 38, Color.WHITE, true));
        page.addView(text("Gemini API", 19, 0xffb8d5ff, true));
        page.addView(text("Verification Required", 15, 0xffaab8df, false));

        gap(page, 12);

        SplashWaveView wave = new SplashWaveView();
        page.addView(wave,
            new LinearLayout.LayoutParams(-1, dp(38)));

        gap(page, 12);

        LinearLayout card = column();
        card.setPadding(dp(17), dp(14), dp(17), dp(14));
        card.setBackground(shape(panel, dp(25), dp(1), 0xff315bce));

        card.addView(text("Welcome to Laiba", 21, Color.WHITE, true));
        gap(card, 6);
        card.addView(text(
            "Continue with your API key to set up Laiba",
            14, 0xffb8c7e9, false));

        gap(card, 12);

        for (String s : new String[]{
            "✦   Secure & Private",
            "✦   Your Personal AI Assistant",
            "✦   Powered by Gemini"
        }) {
            TextView item = text(s, 14, 0xffdce7ff, true);
            item.setGravity(Gravity.CENTER_VERTICAL);
            card.addView(item,
                new LinearLayout.LayoutParams(-1, dp(30)));
        }

        gap(card, 14);

        TextView api = text(
            "Use API Key", 15, 0xffe5f2ff, true);
        api.setPadding(dp(12), dp(14), dp(12), dp(14));
        api.setBackground(shape(bg, dp(18), 1, cyan));
        card.addView(api,
            new LinearLayout.LayoutParams(-1, -2));

        page.addView(card,
            new LinearLayout.LayoutParams(-1, -2));

        gap(page, 12);
        page.addView(text(
            "Your AI experience starts here",
            13, 0xff9cadd5, false));

        View bottomSpace = new View(this);
        page.addView(bottomSpace,
            new LinearLayout.LayoutParams(1, 0, 0.3f));

        api.setOnClickListener(v -> showApiKeyPage());

    }

    private void authHeader(String title) {
        LinearLayout header = row();
        TextView back = createBackButton();
        header.addView(back, new LinearLayout.LayoutParams(dp(48), dp(48)));
        back.setOnClickListener(v -> showVerification());

        LinearLayout labels = column();
        labels.setGravity(Gravity.CENTER_VERTICAL);
        labels.addView(text("LAIBA", 17, Color.WHITE, true));
        labels.addView(text(title, 11, cyan, true));
        header.addView(labels, new LinearLayout.LayoutParams(0, -2, 1));
        header.addView(orb(19), new LinearLayout.LayoutParams(dp(42), dp(42)));
        page.addView(header);
    }


    private static final String SAFE_KEY_ALIAS = "LaibaGeminiSafeKey";

    private SecretKey getSafeEncryptionKey() throws Exception {
        KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);

        if (ks.containsAlias(SAFE_KEY_ALIAS)) {
            return (SecretKey) ks.getKey(SAFE_KEY_ALIAS, null);
        }

        KeyGenerator generator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");

        generator.init(new KeyGenParameterSpec.Builder(
            SAFE_KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT |
            KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(
                KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build());

        return generator.generateKey();
    }


    private void saveApiKeySecurely(String apiKey) throws Exception {
        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new Exception("Invalid API key");
        }

        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.ENCRYPT_MODE, getSafeEncryptionKey());

        byte[] encrypted = cipher.doFinal(
            apiKey.trim().getBytes(
                java.nio.charset.StandardCharsets.UTF_8));

        File safeFolder = new File(getFilesDir(), "safe");
        if (!safeFolder.exists() && !safeFolder.mkdirs()) {
            throw new Exception("Secure storage unavailable");
        }

        File keyFile = new File(safeFolder, "gemini.key");
        android.util.AtomicFile atomicFile =
            new android.util.AtomicFile(keyFile);

        FileOutputStream out = null;
        try {
            out = atomicFile.startWrite();
            out.write(Base64.encode(cipher.getIV(), Base64.NO_WRAP));
            out.write('\n');
            out.write(Base64.encode(encrypted, Base64.NO_WRAP));
            atomicFile.finishWrite(out);
            out = null;
        } catch (Exception error) {
            if (out != null) atomicFile.failWrite(out);
            throw error;
        }
    }

    private String loadApiKeySecurely() throws Exception {
        File keyFile = new File(
            new File(getFilesDir(), "safe"), "gemini.key");

        if (!keyFile.isFile()) return null;

        android.util.AtomicFile atomicFile =
            new android.util.AtomicFile(keyFile);

        try (java.io.BufferedReader reader =
                new java.io.BufferedReader(
                    new java.io.InputStreamReader(
                        atomicFile.openRead(),
                        java.nio.charset.StandardCharsets.UTF_8))) {

            String ivLine = reader.readLine();
            String encryptedLine = reader.readLine();

            if (ivLine == null || encryptedLine == null ||
                    reader.readLine() != null) {
                throw new Exception("Secure key file is corrupted");
            }

            byte[] iv = Base64.decode(ivLine, Base64.NO_WRAP);
            byte[] encrypted = Base64.decode(
                encryptedLine, Base64.NO_WRAP);

            if (iv.length != 12 || encrypted.length < 16) {
                throw new Exception("Invalid encrypted key data");
            }

            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, getSafeEncryptionKey(),
                new GCMParameterSpec(128, iv));

            String key = new String(
                cipher.doFinal(encrypted),
                java.nio.charset.StandardCharsets.UTF_8);

            if (key.trim().isEmpty()) {
                throw new Exception("Stored API key is empty");
            }

            return key;
        }
    }

    private void startStoredKeyCheck() {
        new Thread(() -> {
            try {
                String key = loadApiKeySecurely();

                if (key == null || key.trim().isEmpty()) {
                    runOnUiThread(this::showVerification);
                    return;
                }

                runOnUiThread(() -> {
                    geminiApiKey = key;
                    showCallScreen();
                });

            } catch (Exception error) {
                runOnUiThread(this::showVerification);
            }
        }, "Laiba-Gemini-Verification").start();
    }

    private boolean verifyGoogleApiKey(String apiKey) throws Exception {
        return GeminiLiveSession.verifyApiKey(apiKey);
    }


    private void playApiWelcomeAudio() {
        stopApiWelcomeAudio();

        new Thread(() -> {
            android.media.MediaPlayer player =
                android.media.MediaPlayer.create(
                    getApplicationContext(),
                    R.raw.laiba_welcome
                );

            if (player == null) {
                android.util.Log.e(
                    "LAIBA_WELCOME_AUDIO",
                    "Could not load welcome audio"
                );
                return;
            }

            runOnUiThread(() -> {
                if (setupPage != 2 || isFinishing()) {
                    player.release();
                    return;
                }

                stopApiWelcomeAudio();
                apiWelcomePlayer = player;

                player.setOnCompletionListener(mp -> {
                    if (apiWelcomePlayer == mp) {
                        apiWelcomePlayer = null;
                    }
                    mp.release();
                });

                player.setOnErrorListener((mp, what, extra) -> {
                    if (apiWelcomePlayer == mp) {
                        apiWelcomePlayer = null;
                    }
                    mp.release();
                    android.util.Log.e(
                        "LAIBA_WELCOME_AUDIO",
                        "Playback error: " + what + ", " + extra
                    );
                    return true;
                });

                try {
                    player.start();
                } catch (Exception error) {
                    apiWelcomePlayer = null;
                    player.release();
                    android.util.Log.e(
                        "LAIBA_WELCOME_AUDIO",
                        "Could not start playback",
                        error
                    );
                }
            });
        }, "LaibaWelcomeAudio").start();
    }

    private void stopApiWelcomeAudio() {
        android.media.MediaPlayer player = apiWelcomePlayer;
        apiWelcomePlayer = null;

        if (player != null) {
            try {
                player.stop();
            } catch (Exception ignored) {
            }
            try {
                player.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void showApiKeyPage() {
        setupPage = 2;
        base();
        playApiWelcomeAudio();
        authHeader("GEMINI API SETUP");

        gap(page, dp(30));
        page.addView(orb(35),
            new LinearLayout.LayoutParams(dp(76), dp(76)));
        gap(page, dp(18));

        page.addView(text("Connect Gemini API",
            23, Color.WHITE, true));
        gap(page, dp(7));

        page.addView(text("Enter your Google Gemini API key.",
            13, 0xffaab8df, false));

        gap(page, dp(22));

        LinearLayout card = column();
        card.setPadding(dp(16), dp(20), dp(16), dp(20));
        card.setBackground(shape(panel, dp(22), dp(1), 0xff315bce));

        TextView label = text("Gemini API Key",
            14, Color.WHITE, true);
        label.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
        card.addView(label);
        gap(card, dp(10));

        EditText keyInput = new EditText(this);
        keyInput.setSingleLine(true);
        keyInput.setTextSize(14);
        keyInput.setTextColor(Color.WHITE);
        keyInput.setHintTextColor(0xff8296c2);
        keyInput.setHint("Enter API key");
        keyInput.setInputType(
            android.text.InputType.TYPE_CLASS_TEXT |
            android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD);
        keyInput.setPadding(dp(14), dp(13), dp(14), dp(13));
        keyInput.setBackground(shape(bg, dp(14), dp(1), 0xff42659d));
        card.addView(keyInput,
            new LinearLayout.LayoutParams(-1, -2));

        gap(card, dp(15));

        LinearLayout apiActions = row();

        TextView connectButton = pill("Connect API Key", blue);
        apiActions.addView(connectButton,
            new LinearLayout.LayoutParams(0, -2, 1));

        TextView getApiButton = pill("Get API Key", blue);
        apiActions.addView(getApiButton,
            new LinearLayout.LayoutParams(0, -2, 1));

        card.addView(apiActions,
            new LinearLayout.LayoutParams(-1, -2));

        TextView status = text("", 12, 0xffaab8df, false);
        card.addView(status);
        page.addView(card,
            new LinearLayout.LayoutParams(-1, -2));

        gap(page, dp(12));
        page.addView(text("Encrypted Android private storage",
            11, 0xff8296c2, false));

        connectButton.setOnClickListener(v -> {
            String key = keyInput.getText().toString().trim();

            if (key.isEmpty() || key.length() < 20) {
                status.setText("Please enter a valid API key.");
                return;
            }

            if (!hasInternetConnection()) {
                status.setText(
                    "No internet connection. Connect and try again."
                );
                return;
            }

            connectButton.setEnabled(false);
            status.setText("Verifying with Google...");

            new Thread(() -> {
                try {
                    if (!verifyGoogleApiKey(key)) {
                        runOnUiThread(() -> {
                            connectButton.setEnabled(true);
                            status.setText(
                                "Google rejected this API key.");
                        });
                        return;
                    }

                    saveApiKeySecurely(key);

                    String storedKey = loadApiKeySecurely();
                    if (storedKey == null || !storedKey.equals(key)) {
                        throw new Exception(
                            "Stored API key could not be verified"
                        );
                    }

                    runOnUiThread(() -> {
                        geminiApiKey = storedKey;
                        keyInput.setText("");
                        showCallScreen();
                    });

                } catch (Exception e) {
                    runOnUiThread(() -> {
                        connectButton.setEnabled(true);
                        String detail = e.getMessage();
                        if (detail == null || detail.trim().isEmpty()) {
                            detail = "Unknown error";
                        }
                        if (detail.length() > 220) {
                            detail = detail.substring(0, 220);
                        }
                        status.setText("Setup failed: " + detail);
                    });
                }
            }).start();
        });

        getApiButton.setOnClickListener(v -> {
            android.content.Intent intent =
                new android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse(
                        "https://aistudio.google.com/app/apikey"
                    )
                );

            intent.setPackage("com.android.chrome");

            try {
                startActivity(intent);
            } catch (android.content.ActivityNotFoundException error) {
                intent.setPackage(null);
                startActivity(intent);
            }
        });

    }









    private void showCallScreen() {
        stopApiWelcomeAudio();
        setupPage = 3;
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_FULLSCREEN |
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
            View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
            View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
            View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
        );

        root = new FrameLayout(this);
        // Match the shader's near-black base so its square viewport blends into the call screen.
        root.setBackgroundColor(Color.rgb(1, 2, 5));

        // Orbit is the only Call Mode visual. Enable it before attachment
        // so EGL starts only after Android creates its SurfaceTexture.
        laibaOrbTextureView = new LaibaOrbTextureView(this);
        laibaOrbTextureView.setAnimationEnabled(true);
        root.addView(laibaOrbTextureView,
            new FrameLayout.LayoutParams(-1, -1));
        positionLaibaOrb();

        page = column();
        page.setPadding(dp(22), dp(20), dp(22), dp(24));
        page.setGravity(Gravity.CENTER);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        TextView exitArrow = createBackButton();
        exitArrow.setText("←");
        exitArrow.setTextSize(21);
        exitArrow.setContentDescription("Exit Laiba");

        FrameLayout.LayoutParams arrowParams =
            new FrameLayout.LayoutParams(dp(42), dp(42),
                Gravity.TOP | Gravity.START);
        arrowParams.leftMargin = dp(14);
        arrowParams.topMargin = dp(14);
        root.addView(exitArrow, arrowParams);

        exitArrow.setOnClickListener(v -> exitApplication());

        View callTopSpace = new View(this);
        page.addView(callTopSpace,
            new LinearLayout.LayoutParams(1, 0, 1));

        TextView laibaTitleText = text("Laiba", 25, Color.WHITE, true);
        laibaTitleText.setIncludeFontPadding(false);
        laibaTitleText.setTranslationY(-dp(37));
        page.addView(laibaTitleText);
        gap(page, dp(8));
        callStatusText = new AnimatedStatusTextView();
        callStatusText.setText("Call Mode");
        callStatusText.setTranslationY(-dp(37));
        LinearLayout.LayoutParams statusParams =
            new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        statusParams.gravity = Gravity.CENTER_HORIZONTAL;
        page.addView(callStatusText, statusParams);

        // Keep the original central layout space for the Orbit visual.
        View orbSpace = new View(this);
        page.addView(orbSpace,
            new LinearLayout.LayoutParams(dp(270), dp(270)));

        View middleSpace = new View(this);
        page.addView(middleSpace, new LinearLayout.LayoutParams(1, 0, 1));

        LinearLayout controls = row();
        controls.setGravity(Gravity.CENTER);

        TextView mute = text("\ud83c\udf99", 25, Color.WHITE, true);
        mute.setGravity(Gravity.CENTER);
        mute.setBackground(shape(0xff26334f, dp(34), dp(1), 0xff52658e));
        mute.setContentDescription("Mute microphone");
        controls.addView(mute,
            new LinearLayout.LayoutParams(dp(68), dp(68)));

        muteButton = mute;
        mute.setOnClickListener(v -> toggleMicrophoneMute());

        View leftControlGap = new View(this);
        controls.addView(leftControlGap,
            new LinearLayout.LayoutParams(dp(13), 1));

        chatToggleButton = new FrameLayout(this);
        chatToggleButton.setBackground(createPremiumChatButtonBackground());
        chatToggleButton.setElevation(dp(14));
        chatToggleButton.setContentDescription("Open Laiba chat");
        chatToggleButton.setClickable(true);
        chatToggleButton.setFocusable(true);
        android.widget.ImageView chatIconView = new android.widget.ImageView(this);
        chatIconView.setImageDrawable(new ChatButtonIcon());
        chatIconView.setScaleType(android.widget.ImageView.ScaleType.CENTER_INSIDE);
        chatToggleButton.addView(chatIconView,
            new FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER));
        controls.addView(chatToggleButton,
            new LinearLayout.LayoutParams(dp(64), dp(64)));
        chatToggleButton.setOnClickListener(v -> toggleChatBoard());

        View rightControlGap = new View(this);
        controls.addView(rightControlGap,
            new LinearLayout.LayoutParams(dp(13), 1));

        goButton = text("GO", 20, Color.WHITE, true);
        goButton.setGravity(Gravity.CENTER);
        goButton.setBackground(shape(0xff159447, dp(36), 0, 0));
        goButton.setContentDescription("Start listening");
        controls.addView(goButton,
            new LinearLayout.LayoutParams(dp(60), dp(60)));


        page.addView(controls);
        gap(page, dp(18));

        goButton.setOnClickListener(v -> {
            if (listening) {
                stopListening(true);
                return;
            }

            if (Build.VERSION.SDK_INT >= 23 &&
                checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                requestPermissions(
                    new String[]{android.Manifest.permission.RECORD_AUDIO},
                    701
                );
            } else {
                startListening();
            }
        });

        View bottomSpace = new View(this);
        page.addView(bottomSpace, new LinearLayout.LayoutParams(1, 0, 0.25f));

        createChatBoardOverlay();
    }











    private void requestReminderPermissionsIfNeeded() {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                    != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(
                new String[]{android.Manifest.permission.POST_NOTIFICATIONS}, 702);
            return;
        }
        requestExactAlarmAccessIfNeeded();
    }

    private void requestExactAlarmAccessIfNeeded() {
        if (Build.VERSION.SDK_INT < 31) return;
        android.app.AlarmManager alarms =
            (android.app.AlarmManager) getSystemService(ALARM_SERVICE);
        if (alarms == null || alarms.canScheduleExactAlarms()) return;
        new android.app.AlertDialog.Builder(this)
            .setTitle("Allow exact reminders")
            .setMessage("Laiba needs Alarms & reminders access so scheduled reminders arrive at their exact time, even when the app is in the background.")
            .setPositiveButton("Continue", (dialog, which) -> {
                try {
                    android.content.Intent intent = new android.content.Intent(
                        android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                        android.net.Uri.parse("package:" + getPackageName()));
                    startActivity(intent);
                } catch (Exception error) {
                    android.util.Log.e("LAIBA_REMINDERS", "Could not open exact-alarm settings", error);
                }
            })
            .setNegativeButton("Later", null)
            .show();
    }

    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

        if (requestCode == 702) {
            requestExactAlarmAccessIfNeeded();
            return;
        }

        if (requestCode == 701) {
            if (grantResults.length > 0 &&
                grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
                startListening();
            } else {
                new android.app.AlertDialog.Builder(this)
                    .setTitle("Microphone permission required")
                    .setMessage("Allow microphone access to enter Call Mode.")
                    .setPositiveButton("Try again", (dialog, which) ->
                        requestPermissions(
                            new String[]{android.Manifest.permission.RECORD_AUDIO},
                            701
                        ))
                    .setNegativeButton("Cancel", null)
                    .show();
            }
        }
    }



    private interface PreciseLocationCallback {
        void onResult(Location location);
    }

    private interface LocationContextCallback {
        void onReady(String context);
    }

    // Device location is optional. Never request runtime permission.
    // Use it only if the user has already enabled precise access in App Info.

    private void markInitialLocationAttemptedSafely() {
        if (personalMemoryStore == null) return;

        try {
            personalMemoryStore.markInitialLocationAttempted();
        } catch (Exception error) {
            android.util.Log.e(
                "LAIBA_LOCATION",
                "Unable to mark initial location attempt",
                error
            );
        }
    }

    private void initializePersonalLocationOnce() {
        if (personalMemoryStore == null) return;

        liveLocationContext = personalMemoryStore.getSavedLocationContext();

        if (!liveLocationContext.trim().isEmpty() ||
                personalMemoryStore.isInitialLocationAttempted()) {
            return;
        }

        if (checkSelfPermission(
                android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            markInitialLocationAttemptedSafely();
            return;
        }

        LocationManager manager =
            (LocationManager) getSystemService(LOCATION_SERVICE);

        try {
            if (manager == null ||
                    (!manager.isProviderEnabled(LocationManager.GPS_PROVIDER) &&
                     !manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))) {
                markInitialLocationAttemptedSafely();
                return;
            }
        } catch (SecurityException error) {
            markInitialLocationAttemptedSafely();
            return;
        }

        if (locationFetchInProgress) return;
        locationFetchInProgress = true;

        requestPreciseLocation(location -> runOnUiThread(() -> {
            if (isFinishing()) {
                locationFetchInProgress = false;
                return;
            }

            if (location == null) {
                locationFetchInProgress = false;
                markInitialLocationAttemptedSafely();
                return;
            }

            resolveLocationContext(location, context -> {
                locationFetchInProgress = false;

                if (context == null || context.trim().isEmpty()) {
                    markInitialLocationAttemptedSafely();
                    return;
                }

                try {
                    personalMemoryStore.saveLocationContext(context);
                    liveLocationContext = context;
                } catch (Exception error) {
                    android.util.Log.e(
                        "LAIBA_LOCATION",
                        "Unable to save initial location",
                        error
                    );
                    markInitialLocationAttemptedSafely();
                }
            });
        }));
    }

    private void refreshPersonalLocation(
            String callId, GeminiLiveSession session) {
        if (session == null || personalMemoryStore == null) return;

        if (locationFetchInProgress) {
            sendLocationUpdateResult(
                session, callId, "busy",
                "A location request is already in progress."
            );
            return;
        }

        if (checkSelfPermission(
                android.Manifest.permission.ACCESS_FINE_LOCATION)
                != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            sendLocationUpdateResult(
                session, callId, "unavailable",
                "Location permission is not available. The previous saved location was retained."
            );
            return;
        }

        LocationManager manager =
            (LocationManager) getSystemService(LOCATION_SERVICE);

        try {
            if (manager == null ||
                    (!manager.isProviderEnabled(LocationManager.GPS_PROVIDER) &&
                     !manager.isProviderEnabled(LocationManager.NETWORK_PROVIDER))) {
                sendLocationUpdateResult(
                    session, callId, "unavailable",
                    "Device location is disabled. The previous saved location was retained."
                );
                return;
            }
        } catch (SecurityException error) {
            sendLocationUpdateResult(
                session, callId, "unavailable",
                "Location access is unavailable. The previous saved location was retained."
            );
            return;
        }

        locationFetchInProgress = true;

        requestPreciseLocation(location -> runOnUiThread(() -> {
            if (location == null || isFinishing()) {
                locationFetchInProgress = false;
                sendLocationUpdateResult(
                    session, callId, "unavailable",
                    "A new location could not be obtained. The previous saved location was retained."
                );
                return;
            }

            resolveLocationContext(location, context -> {
                locationFetchInProgress = false;

                if (context == null || context.trim().isEmpty()) {
                    sendLocationUpdateResult(
                        session, callId, "unavailable",
                        "The new location could not be resolved. The previous saved location was retained."
                    );
                    return;
                }

                try {
                    personalMemoryStore.saveLocationContext(context);
                    liveLocationContext = context;

                    sendLocationUpdateResult(
                        session, callId, "updated",
                        "The saved device location has been updated. New location context: " + context
                    );
                } catch (Exception error) {
                    android.util.Log.e(
                        "LAIBA_LOCATION", "Unable to save updated location", error
                    );

                    sendLocationUpdateResult(
                        session, callId, "error",
                        "The new location could not be saved. The previous saved location was retained."
                    );
                }
            });
        }));
    }

    private void sendLocationUpdateResult(
            GeminiLiveSession session,
            String callId,
            String status,
            String message) {
        try {
            org.json.JSONObject result = new org.json.JSONObject();
            result.put("status", status);
            result.put("message", message);
            session.sendLocationUpdateResult(callId, result);
        } catch (Exception error) {
            android.util.Log.e(
                "LAIBA_LOCATION", "Unable to return location update result", error
            );
        }
    }

    private void startListening() {
        if (listening) return;

        liveLocationContext = personalMemoryStore == null
            ? "" : personalMemoryStore.getSavedLocationContext();

        startListeningAfterLocation();
    }

    // Requests one fresh fix from available providers. It does not run
    // continuous background tracking.
    private void requestPreciseLocation(PreciseLocationCallback callback) {
        LocationManager manager =
            (LocationManager) getSystemService(LOCATION_SERVICE);

        if (manager == null) {
            callback.onResult(null);
            return;
        }

        final Location[] best = new Location[1];
        final boolean[] completed = {false};
        final LocationListener[] listenerRef = new LocationListener[1];
        final android.os.Handler handler =
            new android.os.Handler(android.os.Looper.getMainLooper());

        Runnable timeout = () -> {
            if (completed[0]) return;

            completed[0] = true;

            try {
                if (listenerRef[0] != null) {
                    manager.removeUpdates(listenerRef[0]);
                }
            } catch (Exception ignored) {
            }

            Location candidate = best[0];
            if (candidate != null && candidate.hasAccuracy()
                    && candidate.getAccuracy() <= 50f) {
                callback.onResult(new Location(candidate));
            } else {
                callback.onResult(null);
            }
        };

        listenerRef[0] = new LocationListener() {
            @Override
            public void onLocationChanged(Location location) {
                if (completed[0] || location == null ||
                        !location.hasAccuracy()) {
                    return;
                }

                if (best[0] == null ||
                        location.getAccuracy() < best[0].getAccuracy()) {
                    best[0] = new Location(location);
                }

                // Accept an excellent fix immediately.
                if (location.getAccuracy() <= 35f) {
                    completed[0] = true;
                    handler.removeCallbacks(timeout);

                    try {
                        manager.removeUpdates(this);
                    } catch (Exception ignored) {
                    }

                    callback.onResult(new Location(location));
                }
            }

            @Override
            public void onStatusChanged(
                    String provider, int status, android.os.Bundle extras) {
            }

            @Override
            public void onProviderEnabled(String provider) {
            }

            @Override
            public void onProviderDisabled(String provider) {
            }
        };

        boolean requested = false;

        try {
            String[] providers = {
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER
            };

            for (String provider : providers) {
                try {
                    if (manager.isProviderEnabled(provider)) {
                        manager.requestSingleUpdate(
                            provider,
                            listenerRef[0],
                            android.os.Looper.getMainLooper()
                        );
                        requested = true;
                    }
                } catch (Exception ignored) {
                }
            }
        } catch (SecurityException error) {
            callback.onResult(null);
            return;
        }

        if (!requested) {
            callback.onResult(null);
            return;
        }

        handler.postDelayed(timeout, 20000L);
    }

    // Reverse-geocodes the fresh coordinates off the UI thread.
    private void resolveLocationContext(
            Location location, LocationContextCallback callback) {

        new Thread(() -> {
            String addressText = "";

            try {
                Geocoder geocoder = new Geocoder(
                    MainActivity.this,
                    java.util.Locale.getDefault()
                );

                java.util.List<Address> addresses =
                    geocoder.getFromLocation(
                        location.getLatitude(),
                        location.getLongitude(),
                        1
                    );

                if (addresses != null && !addresses.isEmpty()) {
                    Address address = addresses.get(0);
                    addressText = address.getAddressLine(0);

                    if (addressText == null || addressText.trim().isEmpty()) {
                        String locality = address.getLocality();
                        String district = address.getSubAdminArea();
                        String city = address.getAdminArea();
                        String country = address.getCountryName();

                        addressText = android.text.TextUtils.join(
                            ", ",
                            java.util.Arrays.asList(
                                locality == null ? "" : locality,
                                district == null ? "" : district,
                                city == null ? "" : city,
                                country == null ? "" : country
                            )
                        ).replaceAll("(^, |, , |, $)", "");
                    }
                }
            } catch (Exception error) {
                android.util.Log.w(
                    "LAIBA_LOCATION",
                    "Reverse geocoding unavailable",
                    error
                );
            }

            String context =
                "FRESH PRECISE DEVICE LOCATION (obtained with Android precise-location permission):\n" +
                "Latitude: " + String.format(
                    java.util.Locale.US, "%.6f", location.getLatitude()
                ) + "\n" +
                "Longitude: " + String.format(
                    java.util.Locale.US, "%.6f", location.getLongitude()
                ) + "\n" +
                "Reported accuracy: " + String.format(
                    java.util.Locale.US, "%.1f", location.getAccuracy()
                ) + " meters\n" +
                "Resolved address/area: " +
                (addressText == null || addressText.trim().isEmpty()
                    ? "Coordinates available; area name could not be resolved."
                    : addressText) +
                "\nLocation fix time: " + location.getTime();

            runOnUiThread(() -> callback.onReady(context));
        }, "LaibaLocationResolver").start();
    }

    private void startListeningAfterLocation() {
        if (listening) return;

        if (geminiApiKey == null || geminiApiKey.trim().isEmpty()) {
            if (goButton != null) {
                goButton.setText("GO");
                goButton.setContentDescription("Start listening");
            }
            if (callStatusText != null) {
                callStatusText.setText("Gemini API key is unavailable");
            }
            return;
        }

        if (!hasInternetConnection()) {
            if (goButton != null) {
                goButton.setText("GO");
                goButton.setContentDescription("Start listening");
            }
            if (callStatusText != null) {
                callStatusText.setText("Internet connection required");
            }
            return;
        }

        try {
            if (callMemoryStore != null) {
                callMemoryStore.recoverPendingCall(conversationMemoryStore);
                callMemoryStore.beginCall();
            }
        } catch (Exception memoryError) {
            android.util.Log.e("LAIBA_CALL_MEMORY", "Unable to start durable call journal", memoryError);
            if (callStatusText != null) callStatusText.setText("Call memory storage unavailable");
            return;
        }

        listening = true;

        // Keep the display awake only while Call Mode is active.
        getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LaibaOrbTextureView activeShaderOrb = laibaOrbTextureView;
        if (activeShaderOrb != null) {
            // Keep the exact frozen Call Mode frame while the chat overlay is open.
            activeShaderOrb.setMotionEnabled(!chatBoardOpen);
        }

        synchronized (conversationTranscriptLock) {
            conversationTranscript.clear();
        }

        modelGenerating = false;
        modelSpeaking = false;
        microphoneMuted = false;
        endCallRequested = false;
        endCallTurnComplete = false;
        endCallCheckScheduled = false;

        if (goButton != null) {
            goButton.setText("STOP");
            goButton.setContentDescription("Stop listening");
        }

        updateMuteButton();

        if (callStatusText != null) {
            callStatusText.setText("Connecting to Gemini Live...");
        }

        final GeminiLiveSession[] sessionHolder = new GeminiLiveSession[1];
        sessionHolder[0] = new GeminiLiveSession(
            new GeminiLiveSession.Listener() {
                @Override
                public void onConnected() {
                    runOnUiThread(() -> {
                        if (!listening || geminiLiveSession != sessionHolder[0]) {
                            return;
                        }

                        if (callStatusText != null) {
                            callStatusText.setText("Starting audio...");
                        }

                        requestAudioFocus();

                        // Output first: the model may speak the moment the
                        // first audio chunk arrives.
                        final AudioOutputManager output =
                            new AudioOutputManager();

                        audioOutputManager = output;

                        output.start(new AudioOutputManager.Listener() {
                            @Override
                            public void onPlaybackStarted() {
                                runOnUiThread(() -> {
                                    if (!listening ||
                                            audioOutputManager != output) {
                                        return;
                                    }
                                    modelSpeaking = true;
                                    LaibaOrbTextureView shaderOrb =
                                        laibaOrbTextureView;
                                    // The live PCM level is supplied continuously
                                    // by AudioOutputManager while speaker audio plays.
                                    setConversationState(STATE_SPEAKING);
                                });
                            }

                            @Override
                            public void onPlaybackLevel(float level) {
                                if (!listening || audioOutputManager != output) return;
                                LaibaOrbTextureView shaderOrb = laibaOrbTextureView;
                                if (shaderOrb != null) {
                                    shaderOrb.setAudioLevel(level);
                                }
                            }

                            @Override
                            public void onPlaybackDrained() {
                                runOnUiThread(() -> {
                                    if (!listening ||
                                            audioOutputManager != output) {
                                        return;
                                    }
                                    modelSpeaking = false;
                                    LaibaOrbTextureView shaderOrb =
                                        laibaOrbTextureView;
                                    if (shaderOrb != null) {
                                        shaderOrb.setAudioLevel(0f);
                                    }
                                    GeminiLiveSession currentSession =
                                        sessionHolder[0];
                                    if (currentSession != null) {
                                        currentSession.onAudioPlaybackDrained();
                                    }
                                    if (!modelGenerating && !searchInProgress) {
                                        if (endCallRequested) {
                                            checkAutomaticCallEnd();
                                        } else {
                                            setConversationState(STATE_LISTENING);
                                        }
                                    }
                                });
                            }

                            @Override
                            public void onError(String message) {
                                showListeningError(message);
                            }
                        });

                        final AudioInputManager input =
                            new AudioInputManager();

                        audioInputManager = input;

                        input.start(new AudioInputManager.Listener() {
                            @Override
                            public void onStarted() {
                                runOnUiThread(() -> {
                                    AudioOutputManager currentOutput =
                                        audioOutputManager;

                                    if (listening &&
                                            audioInputManager == input &&
                                            !modelSpeaking &&
                                            !modelGenerating &&
                                            !searchInProgress &&
                                            (currentOutput == null ||
                                                !currentOutput.isSpeaking())) {
                                        setConversationState(STATE_LISTENING);
                                    }
                                });
                            }

                            @Override
                            public void onAudioData(byte[] pcmData) {
                                if (!listening ||
                                        geminiLiveSession != sessionHolder[0]) {
                                    return;
                                }

                                GeminiLiveSession activeSession = sessionHolder[0];
                                if (activeSession != null &&
                                        activeSession.shouldSuppressMicrophoneDuringProactivePlayback()) {
                                    LaibaOrbTextureView shaderOrb = laibaOrbTextureView;
                                    if (shaderOrb != null) shaderOrb.setAudioLevel(0f);
                                    return;
                                }

                                float visualLevel = getPcmAudioLevel(pcmData);
                                if (visualLevel >= 0.08f && !modelSpeaking &&
                                        !modelGenerating && !searchInProgress) {
                                    if (activeSession != null) {
                                        activeSession.onMicrophoneActivity();
                                    }
                                }
                                LaibaOrbTextureView shaderOrb = laibaOrbTextureView;
                                if (shaderOrb != null) {
                                    shaderOrb.setAudioLevel(visualLevel);
                                }

                                if (!sessionHolder[0].sendAudio(pcmData)) {
                                    showListeningError(
                                        "Gemini audio connection lost"
                                    );
                                }
                            }

                            @Override
                            public void onError(String message) {
                                showListeningError(message);
                            }
                        });
                    });
                }

                @Override
                public void onLocationUpdateRequested(String callId) {
                    refreshPersonalLocation(callId, sessionHolder[0]);
                }

                @Override
                public void onSearchStarted(String functionName) {
                    // Set this immediately on the WebSocket callback thread.
                    // UI updates are queued and must not lose a race with
                    // microphone / turn-complete callbacks.
                    searchInProgress = true;
                    runOnUiThread(() -> {
                        if (!listening || geminiLiveSession != sessionHolder[0]) {
                            return;
                        }
                        if ("search_daily_memory".equals(functionName)) {
                            setConversationState("Searching memory...");
                        } else if ("web_search".equals(functionName)) {
                            setConversationState("Searching web...");
                        }
                    });
                }

                @Override
                public void onUserTranscriptionPartial(String text) {
                    updateLiveTranscript("USER", text);
                }

                @Override
                public void onLaibaTranscriptionPartial(String text) {
                    updateLiveTranscript("LAIBA", text);
                }

                @Override
                public void onUserTranscription(String text) {
                    if (modeManager != null) modeManager.recordUserUtterance(text);
                    addConversationTranscript("USER", text);
                }

                @Override
                public void onLaibaTranscription(String text) {
                    addConversationTranscript("LAIBA", text);
                }

                @Override
                public void onAudioResponse(byte[] pcmData) {
                    AudioOutputManager output = audioOutputManager;

                    if (!listening || output == null) return;

                    searchInProgress = false;

                    // New model audio invalidates an older turn-complete signal.
                    endCallTurnComplete = false;

                    float visualLevel = getPcmAudioLevel(pcmData);
                    // Shader animation follows actual AudioTrack playback
                    // through onPlaybackStarted/onPlaybackDrained, not the
                    // faster incoming PCM delivery rate.
                    sessionHolder[0].onAudioPlaybackQueued();
                    output.enqueue(pcmData);

                    if (!modelGenerating) {
                        modelGenerating = true;
                        runOnUiThread(() -> {
                            if (listening && !modelSpeaking) {
                                setConversationState(STATE_THINKING);
                            }
                        });
                    }
                }

                @Override
                public void onTurnComplete() {
                    modelGenerating = false;

                    // A turn-complete event must not end a background search.
                    // Search state is cleared when the model's answer starts
                    // arriving (onAudioResponse), or when the call is stopped
                    // / interrupted.
                    // Remember completion even if end_call arrives afterwards.
                    endCallTurnComplete = true;

                    runOnUiThread(() -> {
                        if (!listening || searchInProgress) return;

                        if (endCallRequested) {
                            checkAutomaticCallEnd();
                            return;
                        }

                        AudioOutputManager output = audioOutputManager;
                        if (output == null || !output.isSpeaking()) {
                            modelSpeaking = false;
                            setConversationState(STATE_LISTENING);
                        }
                    });
                }

                @Override
                public void onEndCallRequested() {
                    runOnUiThread(() -> {
                        if (!listening) return;

                        endCallRequested = true;
                        // Preserve turn completion if Gemini sent it first.
                        endCallCheckScheduled = false;

                        if (callStatusText != null) {
                            callStatusText.setText(
                                "Finishing farewell..."
                            );
                        }
                    });
                }

                @Override
                public void onEndCallCancelled() {
                    runOnUiThread(() -> {
                        endCallRequested = false;
                        endCallTurnComplete = false;
                        endCallCheckScheduled = false;

                        if (listening && !modelGenerating &&
                                !modelSpeaking) {
                            setConversationState(STATE_LISTENING);
                        }
                    });
                }

                @Override
                public void onInterrupted() {
                    // Barge-in: stop the model immediately.
                    AudioOutputManager output = audioOutputManager;
                    if (output != null) {
                        output.flush();
                    }

                    GeminiLiveSession currentSession = sessionHolder[0];
                    if (currentSession != null) {
                        currentSession.onAudioPlaybackDrained();
                    }

                    modelGenerating = false;
                    modelSpeaking = false;
                    searchInProgress = false;
                    endCallRequested = false;
                    endCallTurnComplete = false;
                    endCallCheckScheduled = false;

                    runOnUiThread(() -> {
                        if (listening) {
                            setConversationState(STATE_LISTENING);
                        }
                    });
                }

                @Override
                public void onError(String message) {
                    showListeningError(message);
                }

                @Override
                public void onDisconnected() {
                    showListeningError("Gemini Live disconnected");
                }
            },
            liveLocationContext,
            favoritesMemoryStore,
            personalMemoryStore,
            memoryRetriever,
            modeManager,
            new LiveAwarenessSettings(getSharedPreferences("laiba_live_awareness", MODE_PRIVATE)),
            getApplicationContext()
        );

        geminiLiveSession = sessionHolder[0];

        try {
            sessionHolder[0].connect(geminiApiKey);
        } catch (Exception error) {
            showListeningError(
                "Gemini connection failed: " + error.getMessage()
            );
        }
    }



    private GradientDrawable createPremiumChatButtonBackground() {
        GradientDrawable g = new GradientDrawable(
            GradientDrawable.Orientation.TL_BR,
            new int[]{0xff28c9e8, 0xff3979f5, 0xff9251f4});
        g.setShape(GradientDrawable.OVAL);
        g.setStroke(dp(1.5f), 0xffe3f8ff);
        return g;
    }

    private final class ChatButtonIcon extends android.graphics.drawable.Drawable {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        @Override public void draw(Canvas c) {
            android.graphics.Rect b = getBounds();
            float sc = Math.min(b.width(), b.height()) / 30f;
            c.save(); c.translate(b.left, b.top); c.scale(sc, sc);
            p.setColor(Color.WHITE); p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(2.1f); p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeJoin(Paint.Join.ROUND);
            c.drawRoundRect(new RectF(3.5f, 4f, 26.5f, 22f), 6f, 6f, p);
            android.graphics.Path tail = new android.graphics.Path();
            tail.moveTo(9f, 21.5f); tail.lineTo(7f, 27f); tail.lineTo(15f, 22f);
            c.drawPath(tail, p);
            p.setStyle(Paint.Style.FILL);
            c.drawCircle(10f, 13f, 1.35f, p);
            c.drawCircle(15f, 13f, 1.35f, p);
            c.drawCircle(20f, 13f, 1.35f, p);
            c.restore();
        }
        @Override public int getIntrinsicWidth() { return dp(30); }
        @Override public int getIntrinsicHeight() { return dp(30); }
        @Override public void setAlpha(int a) { p.setAlpha(a); invalidateSelf(); }
        @Override public void setColorFilter(android.graphics.ColorFilter f) { p.setColorFilter(f); invalidateSelf(); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    private void toggleChatBoard() {
        if (chatBoardOverlay == null) return;
        chatBoardOpen = !chatBoardOpen;
        LaibaOrbTextureView shaderOrb = laibaOrbTextureView;
        if (shaderOrb != null) {
            // Freeze both Orbit and the full-screen shader without destroying EGL.
            shaderOrb.setMotionEnabled(listening && !chatBoardOpen);
        }
        if (chatBoardOpen) {
            renderConversationTranscript();
            chatBoardOverlay.setVisibility(View.VISIBLE);
            chatBoardOverlay.bringToFront();
            chatBoardOverlay.post(this::scrollChatToLatest);
            if (chatToggleButton != null) chatToggleButton.setContentDescription("Close Laiba chat");
        } else {
            chatBoardOverlay.setVisibility(View.GONE);
            if (chatToggleButton != null) chatToggleButton.setContentDescription("Open Laiba chat");
        }
    }

    private void createChatBoardOverlay() {
        chatBoardOverlay = new FrameLayout(this);
        chatBoardOverlay.setVisibility(View.GONE);
        chatBoardOverlay.setClickable(true);
        chatBoardOverlay.setFocusable(true);
        chatBoardOverlay.setBackgroundColor(0x26000000);

        LinearLayout board = new LinearLayout(this);
        board.setOrientation(LinearLayout.VERTICAL);
        board.setBackground(shape(0xff080d18, dp(20), dp(1), 0xff64758d));
        board.setElevation(dp(22));
        board.setClipToOutline(true);
        FrameLayout.LayoutParams bp = new FrameLayout.LayoutParams(-1, -1,
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        bp.leftMargin = dp(9); bp.rightMargin = dp(9);
        bp.topMargin = dp(72); bp.bottomMargin = dp(8);
        chatBoardOverlay.addView(board, bp);

        FrameLayout header = new FrameLayout(this);
        header.setBackgroundColor(0xff0c1422);
        board.addView(header, new LinearLayout.LayoutParams(-1, dp(44)));
        TextView close = text("×", 29, 0xffaabbd1, false);
        close.setGravity(Gravity.CENTER);
        close.setContentDescription("Close chat");
        header.addView(close, new FrameLayout.LayoutParams(dp(44), dp(44),
            Gravity.END | Gravity.CENTER_VERTICAL));
        close.setOnClickListener(v -> toggleChatBoard());
        View line = new View(this);
        line.setBackgroundColor(0x55394b64);
        header.addView(line, new FrameLayout.LayoutParams(-1, dp(1), Gravity.BOTTOM));

        chatScrollView = new ScrollView(this);
        chatScrollView.setFillViewport(true);
        chatScrollView.setClipToPadding(false);
        chatScrollView.setVerticalScrollBarEnabled(true);
        board.addView(chatScrollView, new LinearLayout.LayoutParams(-1, 0, 1f));
        chatMessagesContainer = new LinearLayout(this);
        chatMessagesContainer.setOrientation(LinearLayout.VERTICAL);
        chatMessagesContainer.setPadding(dp(13), dp(13), dp(13), dp(18));
        chatScrollView.addView(chatMessagesContainer, new ScrollView.LayoutParams(-1, -2));
        root.addView(chatBoardOverlay, new FrameLayout.LayoutParams(-1, -1));
    }

    private void renderConversationTranscript() {
        if (chatMessagesContainer == null) return;
        chatMessagesContainer.removeAllViews();
        java.util.ArrayList<ConversationTranscriptEntry> copy;
        synchronized (conversationTranscriptLock) {
            copy = new java.util.ArrayList<>(conversationTranscript);
        }
        for (ConversationTranscriptEntry e : copy) addTranscriptMessageView(e);
        if (!liveUserDraftText.isEmpty()) {
            addTranscriptMessageView(new ConversationTranscriptEntry("USER", liveUserDraftText));
        }
        if (!liveLaibaDraftText.isEmpty()) {
            addTranscriptMessageView(new ConversationTranscriptEntry("LAIBA", liveLaibaDraftText));
        }
    }

    private void updateLiveTranscript(String speaker, String cumulativeText) {
        if (cumulativeText == null || cumulativeText.isEmpty()) return;
        runOnUiThread(() -> {
            if ("USER".equalsIgnoreCase(speaker)) {
                liveUserDraftText = cumulativeText;
            } else {
                liveLaibaDraftText = cumulativeText;
            }
            if (chatBoardOpen && chatMessagesContainer != null) {
                renderConversationTranscript();
                scrollChatToLatest();
            }
        });
    }

    private void appendTranscriptToChat(ConversationTranscriptEntry e) {
        if (e == null) return;
        runOnUiThread(() -> {
            if ("USER".equalsIgnoreCase(e.speaker)) {
                liveUserDraftText = "";
            } else {
                liveLaibaDraftText = "";
            }
            if (chatBoardOpen && chatMessagesContainer != null) {
                renderConversationTranscript();
                scrollChatToLatest();
            }
        });
    }

    private void addTranscriptMessageView(ConversationTranscriptEntry e) {
        if (e == null || chatMessagesContainer == null) return;
        boolean user = "USER".equalsIgnoreCase(e.speaker);
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(12), dp(10), dp(12), dp(11));
        card.setBackground(shape(user ? 0xff192b40 : 0xff121f2e, dp(14), dp(1),
            user ? 0xff3d6287 : 0xff315d50));
        card.setElevation(dp(3));
        int width = user ? (int)(getResources().getDisplayMetrics().widthPixels * 0.78f)
                         : ViewGroup.LayoutParams.MATCH_PARENT;
        LinearLayout.LayoutParams cp = new LinearLayout.LayoutParams(width, -2);
        cp.gravity = user ? Gravity.END : Gravity.START;
        cp.topMargin = dp(5); cp.bottomMargin = dp(8);
        chatMessagesContainer.addView(card, cp);

        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        card.addView(top, new LinearLayout.LayoutParams(-1, -2));
        TextView who = text(user ? "YOU" : "LAIBA", 10,
            user ? 0xff8fc5ff : 0xff79dfb3, true);
        who.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        who.setLetterSpacing(0.12f);
        top.addView(who, new LinearLayout.LayoutParams(0, -2, 1f));
        View accent = new View(this);
        accent.setBackgroundColor(user ? 0xff4e9ce8 : 0xff42c89b);
        LinearLayout.LayoutParams accentParams =
            new LinearLayout.LayoutParams(dp(2), dp(18));
        accentParams.rightMargin = dp(7);
        top.addView(accent, accentParams);
        addFormattedMessageContent(card, e.text);
    }

    private void addFormattedMessageContent(LinearLayout parent, String value) {
        if (value == null) return;
        String fence = "" + (char)96 + (char)96 + (char)96;
        int cursor = 0;
        while (cursor < value.length()) {
            int open = value.indexOf(fence, cursor);
            if (open < 0) {
                addSelectableChatText(parent, value.substring(cursor), false);
                return;
            }
            if (open > cursor) addSelectableChatText(parent, value.substring(cursor, open), false);
            int langStart = open + 3;
            int lineEnd = value.indexOf('\n', langStart);
            if (lineEnd < 0) {
                addSelectableChatText(parent, value.substring(open), false);
                return;
            }
            String lang = value.substring(langStart, lineEnd).trim();
            int codeStart = lineEnd + 1;
            int close = value.indexOf(fence, codeStart);
            if (close < 0) {
                addSelectableChatText(parent, value.substring(open), false);
                return;
            }
            String code = value.substring(codeStart, close);
            addCodeMessageBlock(parent, lang, code);
            cursor = close + 3;
            if (cursor < value.length() && value.charAt(cursor) == '\n') cursor++;
        }
    }

    private void addSelectableChatText(LinearLayout parent, String value, boolean code) {
        if (value == null || value.isEmpty()) return;
        TextView body = new TextView(this);
        body.setText(value);
        body.setTextColor(code ? 0xffe0e9f5 : 0xffe7edf6);
        body.setTextSize(code ? 12 : 14);
        body.setTypeface(code ? Typeface.MONOSPACE : Typeface.create("sans-serif", Typeface.NORMAL));
        body.setGravity(Gravity.START);
        body.setTextIsSelectable(true);
        body.setTextDirection(View.TEXT_DIRECTION_FIRST_STRONG);
        body.setPadding(0, dp(7), 0, dp(7));
        body.setLineSpacing(dp(2), 1f);
        parent.addView(body, new LinearLayout.LayoutParams(-1, -2));
    }

    private void addCodeMessageBlock(LinearLayout parent, String language, String code) {
        LinearLayout block = new LinearLayout(this);
        block.setOrientation(LinearLayout.VERTICAL);
        block.setPadding(dp(9), dp(7), dp(9), dp(8));
        block.setBackground(shape(0xff070b12, dp(9), dp(1), 0xff30455f));
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(-1, -2);
        bp.topMargin = dp(5); bp.bottomMargin = dp(7);
        parent.addView(block, bp);

        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        block.addView(bar, new LinearLayout.LayoutParams(-1, -2));
        String lang = language == null || language.isEmpty()
            ? "CODE" : language.toUpperCase(java.util.Locale.ROOT);
        TextView tag = text(lang, 9, 0xff8ea9c8, true);
        tag.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        tag.setLetterSpacing(0.08f);
        bar.addView(tag, new LinearLayout.LayoutParams(0, -2, 1f));
        TextView copy = text("▢  Copy", 10, 0xff9dc9ff, true);
        copy.setGravity(Gravity.CENTER);
        bar.addView(copy, new LinearLayout.LayoutParams(-2, dp(28)));
        copy.setOnClickListener(v -> copyChatText(code, "Code copied"));

        TextView codeText = new TextView(this);
        codeText.setText(highlightChatCode(code));
        codeText.setTextSize(12);
        codeText.setTypeface(Typeface.MONOSPACE);
        codeText.setTextIsSelectable(true);
        codeText.setTextColor(0xffdbe8f7);
        codeText.setGravity(Gravity.START);
        codeText.setTextDirection(View.TEXT_DIRECTION_LTR);
        codeText.setPadding(0, dp(7), 0, dp(3));
        codeText.setHorizontallyScrolling(true);
        block.addView(codeText, new LinearLayout.LayoutParams(-1, -2));
    }

    private CharSequence highlightChatCode(String code) {
        android.text.SpannableString styled = new android.text.SpannableString(
            code == null ? "" : code);
        applyCodeColor(styled,
            "\\b(public|private|protected|static|final|class|interface|extends|implements|new|return|if|else|for|while|switch|case|break|continue|try|catch|throw|throws|import|package|void|int|long|float|double|boolean|char|byte|const|let|var|function|async|await|def|lambda|pass|None|True|False|print|from|as|with|yield|this|super)\\b",
            0xffc49cff);
        applyCodeColor(styled, "\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'",
            0xffa8d98b);
        applyCodeColor(styled, "//[^\\n]*|#[^\\n]*", 0xff789b86);
        applyCodeColor(styled, "\\b[0-9]+(?:\\.[0-9]+)?\\b", 0xffffbd83);
        applyCodeColor(styled,
            "\\b(String|Integer|Boolean|Double|Float|List|Map|Set|TextView|View|Activity|FrameLayout|LinearLayout|ScrollView)\\b",
            0xff73c9ed);
        applyCodeColor(styled, "\\b[A-Za-z_][A-Za-z0-9_]*(?=\\s*\\()", 0xff83cfff);
        return styled;
    }

    private void applyCodeColor(android.text.SpannableString text, String regex, int color) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(regex).matcher(text);
        while (m.find()) {
            text.setSpan(new android.text.style.ForegroundColorSpan(color),
                m.start(), m.end(), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        }
    }

    private void copyChatText(String value, String label) {
        if (value == null) return;
        android.content.ClipboardManager manager =
            (android.content.ClipboardManager)getSystemService(CLIPBOARD_SERVICE);
        if (manager == null) return;
        manager.setPrimaryClip(android.content.ClipData.newPlainText("Laiba chat", value));
        Toast.makeText(this, label, Toast.LENGTH_SHORT).show();
    }

    private void scrollChatToLatest() {
        if (chatScrollView != null) {
            chatScrollView.post(() -> chatScrollView.fullScroll(View.FOCUS_DOWN));
        }
    }

    private void addConversationTranscript(
            String speaker, String text) {

        if (text == null || text.trim().isEmpty()) return;

        String cleanText = text.trim();

        ConversationTranscriptEntry entry = new ConversationTranscriptEntry(speaker, cleanText);
        synchronized (conversationTranscriptLock) {
            conversationTranscript.add(entry);
        }
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
            appendTranscriptToChat(entry);
        } else {
            runOnUiThread(() -> appendTranscriptToChat(entry));
        }

        CallMemoryStore activeCallStore = callMemoryStore;
        if (activeCallStore != null) {
            activeCallStore.append(speaker, cleanText);
        }

        android.util.Log.i(
            "LAIBA_TRANSCRIPT",
            speaker + "_TRANSCRIPT_RECEIVED chars=" + cleanText.length()
        );
    }

    private void setConversationState(String state) {
        if (state == null) return;

        String normalized = state.toLowerCase(java.util.Locale.US);
        // While a memory/web search is pending, routine listening/thinking
        // callbacks must not hide the active search indicator. Speaking is
        // allowed through when the answer audio actually begins.
        if (searchInProgress &&
                (normalized.contains("listen") || normalized.contains("think"))) {
            return;
        }

        if (callStatusText != null) {
            callStatusText.setText(state);
        }

        LaibaOrbTextureView orb = laibaOrbTextureView;
        if (orb == null) return;

        if (normalized.contains("search")) {
            orb.setVisualState(LaibaOrbTextureView.STATE_SEARCHING);
        } else if (STATE_THINKING.equals(state)
                || normalized.contains("thinking")) {
            orb.setVisualState(LaibaOrbTextureView.STATE_THINKING);
        } else if (STATE_SPEAKING.equals(state)
                || normalized.contains("speaking")) {
            orb.setVisualState(LaibaOrbTextureView.STATE_SPEAKING);
        } else {
            orb.setVisualState(LaibaOrbTextureView.STATE_LISTENING);
        }
    }

    // Convert little-endian PCM16 audio into a smoothed visual level.
    private float getPcmAudioLevel(byte[] pcmData) {
        if (pcmData == null || pcmData.length < 2) return 0f;

        long sumSquares = 0L;
        int samples = pcmData.length / 2;
        for (int i = 0; i < samples; i++) {
            int offset = i * 2;
            short sample = (short) ((pcmData[offset] & 0xff)
                | (pcmData[offset + 1] << 8));
            sumSquares += (long) sample * sample;
        }

        double rms = Math.sqrt(sumSquares / (double) samples);
        // Slightly wider sensitivity helps quieter speech remain visible
        // during long listening turns without changing the audio sent to Gemini.
        return Math.max(0f, Math.min(1f, (float) (rms / 5600.0)));
    }

    private void checkAutomaticCallEnd() {
        if (!listening || !endCallRequested ||
                !endCallTurnComplete || endCallCheckScheduled) {
            return;
        }

        AudioOutputManager output = audioOutputManager;
        if (output != null && !output.isIdle()) return;

        endCallCheckScheduled = true;

        Runnable finishCheck = () -> {
            endCallCheckScheduled = false;

            if (!listening || !endCallRequested ||
                    !endCallTurnComplete) {
                return;
            }

            AudioOutputManager current = audioOutputManager;
            if (current != null && !current.isIdle()) return;

            endCallRequested = false;
            stopListening(true);
        };

        View anchor = callStatusText != null
            ? callStatusText : getWindow().getDecorView();

        // Small tail delay lets the speaker finish its final buffered audio.
        anchor.postDelayed(finishCheck, 500);
    }

    private void toggleMicrophoneMute() {
        if (!listening) {
            return;
        }

        microphoneMuted = !microphoneMuted;

        AudioInputManager input = audioInputManager;
        if (input != null) {
            input.setMuted(microphoneMuted);
        }

        updateMuteButton();
    }

    private void updateMuteButton() {
        TextView button = muteButton;
        if (button == null) return;

        if (microphoneMuted) {
            button.setText("\ud83d\udd07");
            button.setContentDescription("Unmute microphone");
            button.setBackground(shape(0xff7a1f2b, dp(34), dp(1), 0xffff6b81));
        } else {
            button.setText("\ud83c\udf99");
            button.setContentDescription("Mute microphone");
            button.setBackground(shape(0xff26334f, dp(34), dp(1), 0xff52658e));
        }
    }

    private void requestAudioFocus() {
        try {
            if (audioManager == null) {
                audioManager = (android.media.AudioManager)
                    getSystemService(AUDIO_SERVICE);
            }

            if (audioManager == null) return;

            audioManager.setMode(
                android.media.AudioManager.MODE_IN_COMMUNICATION);

            // Keep the existing two-way conversation mode, but route
            // Gemini's voice output to the phone's built-in loudspeaker.
            routeAudioToSpeaker();

            if (Build.VERSION.SDK_INT >= 26) {
                android.media.AudioFocusRequest request =
                    new android.media.AudioFocusRequest.Builder(
                        android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                        .setAudioAttributes(new android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                        .setWillPauseWhenDucked(false)
                        .build();

                audioFocusRequest = request;
                audioManager.requestAudioFocus(request);

            } else {
                audioManager.requestAudioFocus(
                    null,
                    android.media.AudioManager.STREAM_VOICE_CALL,
                    android.media.AudioManager.AUDIOFOCUS_GAIN_TRANSIENT
                );
            }

        } catch (Exception ignored) {
        }
    }

    private void routeAudioToSpeaker() {
        if (audioManager == null) return;

        try {
            // Android 12+: explicitly select the built-in loudspeaker.
            if (Build.VERSION.SDK_INT >= 31) {
                for (android.media.AudioDeviceInfo device :
                        audioManager.getAvailableCommunicationDevices()) {
                    if (device.getType() ==
                            android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) {
                        if (audioManager.setCommunicationDevice(device)) {
                            return;
                        }
                        break;
                    }
                }
            }

            // Compatibility fallback for older Android versions,
            // or if modern device selection is unavailable.
            audioManager.setSpeakerphoneOn(true);

        } catch (Exception error) {
            android.util.Log.w(
                "LAIBA_AUDIO_ROUTE",
                "Could not select loudspeaker",
                error
            );
        }
    }

    private void abandonAudioFocus() {
        try {
            if (audioManager == null) return;

            if (Build.VERSION.SDK_INT >= 26) {
                Object request = audioFocusRequest;
                if (request instanceof android.media.AudioFocusRequest) {
                    audioManager.abandonAudioFocusRequest(
                        (android.media.AudioFocusRequest) request);
                }
            } else {
                audioManager.abandonAudioFocus(null);
            }

            audioFocusRequest = null;

            // Release the forced speaker route when Call Mode ends.
            if (Build.VERSION.SDK_INT >= 31) {
                audioManager.clearCommunicationDevice();
            }
            audioManager.setSpeakerphoneOn(false);
            audioManager.setMode(android.media.AudioManager.MODE_NORMAL);

        } catch (Exception ignored) {
        }
    }

    private void showListeningError(String message) {
        runOnUiThread(() -> {
            if (!listening) return;

            stopListening(true);

            if (callStatusText != null) {
                callStatusText.setText(
                    message == null ? "Listening stopped" : message
                );
            }
        });
    }

    private void stopListening() {
        stopListening(true);
    }

    private void stopListening(boolean finalizeCall) {
        listening = false;

        // Restore the device's normal display timeout as soon as the call ends.
        getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        LaibaOrbTextureView stoppedShaderOrb = laibaOrbTextureView;
        if (stoppedShaderOrb != null) {
            stoppedShaderOrb.setMotionEnabled(false);
        }

        modelGenerating = false;
        modelSpeaking = false;
        searchInProgress = false;
        endCallRequested = false;
        endCallTurnComplete = false;
        endCallCheckScheduled = false;

        AudioInputManager input = audioInputManager;
        audioInputManager = null;

        AudioOutputManager output = audioOutputManager;
        audioOutputManager = null;

        GeminiLiveSession session = geminiLiveSession;
        geminiLiveSession = null;

        if (input != null) {
            try {
                input.stop();
            } catch (Exception ignored) {
            }
        }

        if (output != null) {
            try {
                output.stop();
            } catch (Exception ignored) {
            }
        }

        if (session != null) {
            try {
                session.disconnect();
            } catch (Exception ignored) {
            }
        }

        if (finalizeCall && callMemoryStore != null) {
            new Thread(() -> callMemoryStore.finalizePendingCall(conversationMemoryStore),
                "LaibaCallMemoryFinalize").start();
        }

        abandonAudioFocus();

        if (goButton != null) {
            goButton.setText("GO");
            goButton.setContentDescription("Start listening");
        }

        if (callStatusText != null) {
            callStatusText.setText("Call Mode");
        }

        LaibaOrbTextureView shaderOrb = laibaOrbTextureView;
        if (shaderOrb != null) {
            shaderOrb.setAudioLevel(0f);
            shaderOrb.setVisualState(LaibaOrbTextureView.STATE_LISTENING);
        }
    }

    private int dp(float value) {
        return (int) (value * getResources().getDisplayMetrics().density + 0.5f);
    }































    private void exitApplication() {
        finishAndRemoveTask();
    }

    private void handleBackNavigation() {
        if (setupPage == 3) {
            exitApplication();
        } else if (setupPage == 2) {
            stopApiWelcomeAudio();
            showVerification();
        } else if (setupPage == 0) {
            // Verification cannot be bypassed.
        } else {
            exitApplication();
        }
    }

    @Override public void onBackPressed() {
        handleBackNavigation();
    }
}