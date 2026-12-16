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
    private GalaxyCallOrbView galaxyCallOrbView;
    private LaibaOrbTextureView laibaOrbTextureView;

    // Voice-controlled navigation preview UI.

    private GeminiLiveSession geminiLiveSession;
    private AudioInputManager audioInputManager;
    private AudioOutputManager audioOutputManager;
    private String geminiApiKey;
    private android.media.MediaPlayer apiWelcomePlayer;
    private volatile boolean listening;
    private ConversationMemoryStore conversationMemoryStore;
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
    private volatile boolean microphoneMuted;

    // Automatic semantic end-of-call state.
    private volatile boolean endCallRequested;
    private volatile boolean endCallTurnComplete;
    private boolean endCallCheckScheduled;

    private TextView muteButton;
    private android.media.AudioManager audioManager;
    private Object audioFocusRequest;

    private android.window.OnBackInvokedCallback backCallback;




    private void seedSearchTestMessages() {
        android.content.SharedPreferences prefs =
            getSharedPreferences("laiba_search_test_seed", MODE_PRIVATE);

        if (prefs.getBoolean("seeded", false)) return;

        String[][] messages = {
            {"USER", "Please save this test fact: the blue notebook tracking code is ORBIT742 and it is kept in the study drawer."},
            {"LAIBA", "I saved it: the blue notebook tracking code is ORBIT742 and the notebook is in the study drawer."},

            {"USER", "My desk cactus is named Mino, and I bought it from a plant shop in Multan."},
            {"LAIBA", "Your cactus is named Mino, and you bought it from a plant shop in Multan."},

            {"USER", "My weekend recipe choice is lemon rice with roasted almonds, instead of pasta."},
            {"LAIBA", "I saved your weekend recipe choice: lemon rice with roasted almonds, not pasta."},

            {"USER", "The spare phone charger is inside the grey travel pouch on the top shelf."},
            {"LAIBA", "Your spare phone charger is in the grey travel pouch on the top shelf."},

            {"USER", "My reading list starts with The Silent Patient and then Atomic Habits."},
            {"LAIBA", "Your reading list starts with The Silent Patient, followed by Atomic Habits."}
        };

        for (String[] message : messages) {
            conversationMemoryStore.append(message[0], message[1]);
        }

        prefs.edit().putBoolean("seeded", true).commit();
    }

    @Override public void onCreate(Bundle b) {
        super.onCreate(b);
        conversationMemoryStore = new ConversationMemoryStore(getFilesDir());
        favoritesMemoryStore = new FavoritesMemoryStore(getFilesDir());
        personalMemoryStore = new PersonalMemoryStore(getFilesDir());
        liveLocationContext = personalMemoryStore.getSavedLocationContext();
        memoryRetriever = new MemoryRetriever(getFilesDir());
        modeManager = new ModeManager(getApplicationContext());
        seedSearchTestMessages();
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

        // The shader now covers the entire Call Mode background. The
        // transparent Canvas Galaxy view remains layered above it.
        FrameLayout.LayoutParams params = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.TOP | Gravity.START);
        currentOrb.setLayoutParams(params);
    }

    @Override protected void onDestroy() {
        stopApiWelcomeAudio();
        stopListening();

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
    private void base() {
        root = new FrameLayout(this); root.setBackgroundColor(bg);
        page = column(); page.setPadding(22, 18, 22, 18);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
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
        setContentView(root);

        View topSpace = new View(this);
        page.addView(topSpace,
            new LinearLayout.LayoutParams(1, 0, 0.45f));

        SplashOrbView orb = new SplashOrbView();
        page.addView(orb,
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
            0xffff5b91, 0xffff83b0, 0xffe85cff, 0xffff4778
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

            for (int i = 0; i < 16; i++) {
                float speed = dp(35 + (i % 5) * 12);
                float phase = (i * height / 16f);
                float y = (elapsed * speed + phase)
                    % (height + dp(40)) - dp(20);

                float x = width * ((i * 73 % 100) / 100f);
                x += (float)Math.sin(elapsed * 1.2f + i) * dp(9);

                paint.setColor(colors[i % colors.length]);
                paint.setAlpha(175);
                paint.setTextSize(dp(12 + (i % 4) * 2));
                canvas.drawText("♥", x, y, paint);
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

        // Render the animated GLSL nebula across the entire Call Mode
        // background, with the existing Canvas Galaxy orb above it.
        laibaOrbTextureView = new LaibaOrbTextureView(this);
        root.addView(laibaOrbTextureView,
            new FrameLayout.LayoutParams(-1, -1));

        // Keep the existing Canvas particle view above the shader.
        galaxyCallOrbView = new GalaxyCallOrbView(this);
        root.addView(galaxyCallOrbView,
            new FrameLayout.LayoutParams(-1, -1));
        positionLaibaOrb();

        page = column();
        page.setPadding(dp(22), dp(20), dp(22), dp(24));
        page.setGravity(Gravity.CENTER);
        root.addView(page, new FrameLayout.LayoutParams(-1, -1));
        setContentView(root);

        // Start the visual scene as soon as Call Mode opens. The renderer
        // remains enabled until stopListening() handles call end/drop.
        galaxyCallOrbView.setAnimationEnabled(true);
        laibaOrbTextureView.setAnimationEnabled(true);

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

        page.addView(text("Laiba", 25, Color.WHITE, true));
        gap(page, dp(8));
        callStatusText = text("Call Mode", 14, 0xffaab8df, false);
        page.addView(callStatusText);

        // Keep the original central layout space; the Galaxy view
        // renders the animated orb and full-screen star field behind it.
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

        View controlGap = new View(this);
        controls.addView(controlGap,
            new LinearLayout.LayoutParams(dp(38), 1));

        goButton = text("GO", 20, Color.WHITE, true);
        goButton.setGravity(Gravity.CENTER);
        goButton.setBackground(shape(0xff159447, dp(36), 0, 0));
        goButton.setContentDescription("Start listening");
        controls.addView(goButton,
            new LinearLayout.LayoutParams(dp(68), dp(68)));


        page.addView(controls);
        gap(page, dp(18));

        goButton.setOnClickListener(v -> {
            if (listening) {
                stopListening();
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





    }











    @Override
    public void onRequestPermissionsResult(
            int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);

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

                        addressText = String.join(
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

        listening = true;

        GalaxyCallOrbView activeGalaxyOrb = galaxyCallOrbView;
        if (activeGalaxyOrb != null) {
            activeGalaxyOrb.setAnimationEnabled(true);
        }

        LaibaOrbTextureView activeShaderOrb = laibaOrbTextureView;
        if (activeShaderOrb != null) {
            activeShaderOrb.setAnimationEnabled(true);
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
                                    if (shaderOrb != null) {
                                        // Keep the shader pulse active for the
                                        // full duration of actual speaker playback.
                                        shaderOrb.setAudioLevel(0.35f);
                                    }
                                    setConversationState(STATE_SPEAKING);
                                });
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
                                    if (!modelGenerating) {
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

                                float visualLevel = getPcmAudioLevel(pcmData);
                                GalaxyCallOrbView orb = galaxyCallOrbView;
                                if (orb != null) {
                                    orb.setAudioLevel(visualLevel);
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
                public void onUserTranscription(String text) {
                    if (modeManager != null) {
                        modeManager.recordUserUtterance(text);
                    }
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

                    // New model audio invalidates an older turn-complete signal.
                    endCallTurnComplete = false;

                    float visualLevel = getPcmAudioLevel(pcmData);
                    GalaxyCallOrbView orb = galaxyCallOrbView;
                    if (orb != null) {
                        orb.setAudioLevel(visualLevel);
                    }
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

                    // Remember completion even if end_call arrives afterwards.
                    endCallTurnComplete = true;

                    runOnUiThread(() -> {
                        if (!listening) return;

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
            modeManager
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


    private void addConversationTranscript(
            String speaker, String text) {

        if (text == null || text.trim().isEmpty()) return;

        String cleanText = text.trim();

        synchronized (conversationTranscriptLock) {
            conversationTranscript.add(
                new ConversationTranscriptEntry(speaker, cleanText)
            );
        }

        ConversationMemoryStore memoryStore = conversationMemoryStore;
        if (memoryStore != null) {
            memoryStore.append(speaker, cleanText);
        }

        android.util.Log.i(
            "LAIBA_TRANSCRIPT",
            speaker + "_TRANSCRIPT_RECEIVED chars=" + cleanText.length()
        );
    }

    private void setConversationState(String state) {
        if (callStatusText != null) {
            callStatusText.setText(state);
        }

        GalaxyCallOrbView orb = galaxyCallOrbView;
        if (orb == null || state == null) return;

        String normalized = state.toLowerCase(java.util.Locale.US);
        if (normalized.contains("search")) {
            orb.setCallState(GalaxyCallOrbView.CallState.SEARCHING);
        } else if (STATE_THINKING.equals(state)
                || normalized.contains("thinking")) {
            orb.setCallState(GalaxyCallOrbView.CallState.THINKING);
        } else if (STATE_SPEAKING.equals(state)
                || normalized.contains("speaking")) {
            orb.setCallState(GalaxyCallOrbView.CallState.SPEAKING);
        } else {
            orb.setCallState(GalaxyCallOrbView.CallState.LISTENING);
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
        return Math.max(0f, Math.min(1f, (float) (rms / 6500.0)));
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
            stopListening();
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

            stopListening();

            if (callStatusText != null) {
                callStatusText.setText(
                    message == null ? "Listening stopped" : message
                );
            }
        });
    }

    private void stopListening() {
        listening = false;

        GalaxyCallOrbView stoppedGalaxyOrb = galaxyCallOrbView;
        if (stoppedGalaxyOrb != null) {
            stoppedGalaxyOrb.setAnimationEnabled(false);
        }

        LaibaOrbTextureView stoppedShaderOrb = laibaOrbTextureView;
        if (stoppedShaderOrb != null) {
            stoppedShaderOrb.setAnimationEnabled(false);
        }

        modelGenerating = false;
        modelSpeaking = false;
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

        abandonAudioFocus();

        if (goButton != null) {
            goButton.setText("GO");
            goButton.setContentDescription("Start listening");
        }

        if (callStatusText != null) {
            callStatusText.setText("Call Mode");
        }

        GalaxyCallOrbView orb = galaxyCallOrbView;
        if (orb != null) {
            orb.setAudioLevel(0f);
            orb.setCallState(GalaxyCallOrbView.CallState.LISTENING);
        }
        LaibaOrbTextureView shaderOrb = laibaOrbTextureView;
        if (shaderOrb != null) {
            shaderOrb.setAudioLevel(0f);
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