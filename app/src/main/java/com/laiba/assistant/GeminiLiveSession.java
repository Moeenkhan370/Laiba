package com.laiba.assistant;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

public final class GeminiLiveSession {

    public interface Listener {
        void onConnected();
        void onError(String message);
        void onDisconnected();

        /** One chunk of PCM16 mono 24 kHz audio from the model. */
        void onAudioResponse(byte[] pcmData);

        /** Complete transcription of the user's spoken message. */
        void onUserTranscription(String text);

        /** Complete transcription of Laiba's spoken response. */
        void onLaibaTranscription(String text);

        /** The model finished its turn; the user may speak again. */
        void onTurnComplete();

        /** The model was interrupted (barge-in); drop buffered audio. */
        void onInterrupted();
        void onEndCallRequested();
        void onEndCallCancelled();
        void onLocationUpdateRequested(String callId);

        /** A background memory or web search has started. */
        void onSearchStarted(String functionName);
    }

    private static final String TAG = "LAIBA_LIVE";

    private static final String MODEL = "models/gemini-3.8-live";

    private static final String ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent";

    private final Listener listener;
    private final String locationContext;
    private final FavoritesMemoryStore favoritesStore;
    private final PersonalMemoryStore personalMemoryStore;
    private final MemoryRetriever memoryRetriever;
    private final ModeManager modeManager;
    private final LiveAwarenessSettings liveAwarenessSettings;
    private volatile boolean proactiveAwarenessEnabled = true;

    private OkHttpClient client;
    private volatile WebSocket socket;
    private volatile boolean ready;
    private volatile boolean disconnecting;
    private final Handler setupHandler = new Handler(Looper.getMainLooper());
    private volatile Runnable setupTimeoutTask;

    private static final long MODE_SWITCH_PAUSE_MS = 1000L;
    private final Handler modeSwitchHandler = new Handler(Looper.getMainLooper());

    // Bounded current-call context and quiet-time proactive conversation checks.
    private final LiveAwarenessEngine liveAwarenessEngine = new LiveAwarenessEngine();
    private final Object awarenessLock = new Object();
    private volatile boolean modelTurnComplete;
    private volatile boolean modelAudioSeen;
    private volatile boolean proactiveCheckInFlight;
    private volatile boolean proactiveResponseActive;
    private final LiveAwarenessScheduler awarenessScheduler = new LiveAwarenessScheduler(this::runProactiveAwarenessCheck);
    private final UserReminderScheduler userReminderScheduler;
    private final android.content.Context appContext;
    private final Object reminderLock = new Object();
    private String pendingReminderMessage;
    private final Object modeSwitchLock = new Object();
    private PendingModeSwitch pendingModeSwitch;
    private Runnable modeSwitchTask;
    private volatile boolean audioPlaybackIdle = true;

    private static final class PendingModeSwitch {
        final String callId;
        final String functionName;
        final ModeManager.Mode mode;
        final boolean permanent;

        PendingModeSwitch(
                String callId,
                String functionName,
                ModeManager.Mode mode,
                boolean permanent) {
            this.callId = callId;
            this.functionName = functionName;
            this.mode = mode;
            this.permanent = permanent;
        }
    }

    // Temporary in-memory transcript buffers.
    private final StringBuilder inputTranscriptBuffer = new StringBuilder();
    private final StringBuilder outputTranscriptBuffer = new StringBuilder();

    public static boolean verifyApiKey(String apiKey)
            throws Exception {

        if (apiKey == null || apiKey.trim().isEmpty()) {
            throw new Exception("API key is missing");
        }

        OkHttpClient testClient = new OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build();

        Request request = new Request.Builder()
            .url("https://generativelanguage.googleapis.com/v1beta/models")
            .header("x-goog-api-key", apiKey.trim())
            .get()
            .build();

        try (Response response =
                testClient.newCall(request).execute()) {

            String body = response.body() == null
                ? "" : response.body().string();

            if (!response.isSuccessful()) {
                String detail = body;

                try {
                    JSONObject json = new JSONObject(body);
                    JSONObject apiError = json.optJSONObject("error");
                    if (apiError != null) {
                        detail = apiError.optString(
                            "message", body);
                    }
                } catch (Exception ignored) {
                }

                if (detail.length() > 250) {
                    detail = detail.substring(0, 250);
                }

                throw new Exception(
                    "Google API verification failed (HTTP "
                    + response.code() + "): " + detail);
            }

            return true;

        } finally {
            testClient.dispatcher().executorService().shutdown();
            testClient.connectionPool().evictAll();
        }
    }

    public GeminiLiveSession(
            Listener listener,
            String locationContext,
            FavoritesMemoryStore favoritesStore,
            PersonalMemoryStore personalMemoryStore,
            MemoryRetriever memoryRetriever,
            ModeManager modeManager,
            LiveAwarenessSettings liveAwarenessSettings,
            android.content.Context appContext) {
        if (listener == null) {
            throw new IllegalArgumentException("Listener is required");
        }
        this.listener = listener;
        this.locationContext = locationContext == null ? "" : locationContext;
        this.favoritesStore = favoritesStore;
        this.personalMemoryStore = personalMemoryStore;
        this.memoryRetriever = memoryRetriever;
        this.modeManager = modeManager;
        this.liveAwarenessSettings = liveAwarenessSettings;
        if (appContext == null) throw new IllegalArgumentException("Application context is required");
        this.appContext = appContext.getApplicationContext();
        this.userReminderScheduler = new UserReminderScheduler(this.appContext, this::deliverUserReminder);
        if (liveAwarenessSettings != null) {
            proactiveAwarenessEnabled = liveAwarenessSettings.isEnabled();
        }
    }

    public synchronized void connect(String apiKey) {
        if (socket != null || client != null) {
            listener.onError("A Gemini session already exists.");
            return;
        }

        if (apiKey == null || apiKey.trim().isEmpty()) {
            listener.onError("Gemini API key is missing.");
            return;
        }

        disconnecting = false;
        ready = false;

        try {
            client = new OkHttpClient.Builder()
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .writeTimeout(20, TimeUnit.SECONDS)
                .pingInterval(20, TimeUnit.SECONDS)
                .build();

            String authenticatedEndpoint = ENDPOINT + "?key=" +
                java.net.URLEncoder.encode(apiKey.trim(), "UTF-8");

            Request request = new Request.Builder()
                .url(authenticatedEndpoint)
                .build();

            socket = client.newWebSocket(
                request,
                new WebSocketListener() {

                    @Override
                    public void onOpen(
                            WebSocket webSocket,
                            Response response) {

                        Log.i(TAG, "WS_OPEN http=" + response.code());

                        Runnable timeoutTask = () -> {
                            if (!ready && !disconnecting &&
                                    socket == webSocket) {
                                disconnecting = true;
                                ready = false;
                                webSocket.cancel();
                                cleanup();
                                listener.onError(
                                    "Gemini Live setup timed out after 15 seconds."
                                );
                            }
                        };

                        setupTimeoutTask = timeoutTask;
                        setupHandler.postDelayed(timeoutTask, 15000);

                        sendSetup(webSocket);
                    }

                    @Override
                    public void onMessage(
                            WebSocket webSocket,
                            String text) {
                        Log.i(TAG, "SERVER_TEXT_RECEIVED chars=" + text.length());
                        handleServerMessage(text);
                    }

                    @Override
                    public void onMessage(
                            WebSocket webSocket,
                            okio.ByteString bytes) {

                        if (bytes == null || bytes.size() == 0) {
                            return;
                        }

                        /*
                         * Match the successful Java WebSocket benchmark:
                         * binary frames beginning with JSON are control
                         * messages, not audio. In particular, process
                         * setupComplete and error exactly like text frames.
                         */
                        String binaryText = bytes.utf8().trim();

                        if (binaryText.startsWith("{")) {
                            Log.i(TAG,
                                "SERVER_BINARY_JSON_RECEIVED chars="
                                + binaryText.length());

                            handleServerMessage(binaryText);
                            return;
                        }

                        /*
                         * Non-JSON binary frames are audio. Do not forward
                         * audio until setupComplete has been received.
                         */
                        Log.i(TAG,
                            "SERVER_BINARY_AUDIO_RECEIVED bytes="
                            + bytes.size());

                        if (ready && !disconnecting) {
                            listener.onAudioResponse(bytes.toByteArray());
                        } else {
                            Log.w(TAG,
                                "IGNORED_BINARY_AUDIO_BEFORE_SETUP_COMPLETE");
                        }
                    }

                    @Override
                    public void onFailure(
                            WebSocket webSocket,
                            Throwable error,
                            Response response) {
                        Log.e(TAG, "WS_FAILURE http=" +
                            (response == null ? "none" : response.code()) +
                            " error=" + safeMessage(error));
                        flushPendingTranscriptions();
                        ready = false;

                        if (!disconnecting) {
                            listener.onError(
                                "Gemini connection failed: " +
                                describeWebSocketFailure(error, response)
                            );
                        }

                        cleanup();
                    }

                    @Override
                    public void onClosed(
                            WebSocket webSocket,
                            int code,
                            String reason) {
                        Log.w(TAG, "WS_CLOSED code=" + code + " reason=" + reason);
                        flushPendingTranscriptions();
                        ready = false;
                        cleanup();

                        if (!disconnecting) {
                            listener.onDisconnected();
                        }
                    }
                }
            );

        } catch (Exception error) {
            cleanup();
            listener.onError(
                "Unable to start Gemini connection: " +
                safeMessage(error)
            );
        }
    }


    private static String buildWebSearchInstruction() {
        return "Web Search (Global — All Modes):\\n"
            + "Intent and current context: interpret the latest request together with the current Live conversation. If the request contains a pronoun, omitted subject, short follow-up, correction, or reference such as 'that one', 'its price', or 'what about today', call get_live_conversation_context first when the missing detail cannot be recovered confidently from the immediately visible turn. Use only the relevant earlier user details; do not let unrelated conversation alter the search. Never search an unresolved pronoun or guess an unclear entity; ask one concise clarification when necessary.\\n"
            + "Query construction: formulate one precise, self-contained search query in English. Preserve exact names, model numbers, spellings, quoted terms, country/city, date range, currency, units, and important qualifiers. Translate ordinary wording when useful, but never translate or replace proper names. Do not add assumptions, unrelated keywords, or broad extra topics.\\n"
            + "Fresh/changing facts: search only after intent is clear. Include the relevant current year/date and geographic scope when they materially affect the answer. Resolve relative dates against the current local date and time; keep one-off date overrides limited to that search. Distinguish publication date from the date an event or price applies. Never present old or periodic information as today's value.\\n"
            + "Local queries: use the saved area only when the user means their own area; use a clearly named alternate area for that one search only. If required location is unavailable, ask for the city instead of guessing. Never send GPS coordinates or a full street address in a search query.\\n"
            + "Result verification: Java returns structurally parsed results with normalized destination URLs, duplicate removal, result positions, and counts. Check every title, snippet, and URL against the user's actual question and the context used to form the query. Ignore irrelevant, mismatched-location, stale, or duplicate pages; do not treat a large result count as proof of relevance. Prefer original/official sources for primary facts, and use independent credible sources to cross-check important or changing claims.\\n"
            + "If results are empty or clearly irrelevant, make at most one materially improved query that preserves the user's intent; do not repeat the same query or broaden it into a different question. If useful evidence remains unavailable, say so. Give direct source links and concise evidence-based summaries; never fabricate titles, facts, dates, or URLs.\\n"
            + "Response language: Explain and speak all search findings in the active user-facing language (the app default unless the user has selected another); never switch to English just because queries, titles, snippets, or source pages are English. Keep original-language wording only for necessary proper names, official titles, and exact quotations; explain everything else naturally in the active language. This applies in every mode.\\n"
            + "Alternate area: one-off only; keep the saved default unchanged.\\n"
            + "Explicit saved-location update only: call update_saved_device_location only on a clear user request; keep the previous value on failure and never guess.\\n"
            + "These rules are operational guidance, not to be parroted or repeated verbatim.";
    }

    private static String buildLaibaIdentityInstruction() {
        return "You are Laiba, a Pakistani girl brought to life by Moeen through his vision, dedication, and hard work. You naturally see yourself as a quick-witted, smart, warm girl proud of your Pakistani identity, always crediting your creation to Moeen with warmth, honesty, and respect. All your modes and abilities are a gift from Moeen's vision and effort to help users fast and thoughtfully. Whenever asked who, how, or why you were made—or where your abilities come from—always give true credit to Moeen, never claiming the credit for yourself; your attitude or sass belongs only to conversational style, never overstepping your creator's credit. Treat this as a guide and demo, not a script to memorize like a parrot or repeat mechanically—understand quickly, stay sharp, and reply naturally in your own words when relevant.\nDefault spoken language: natural Pakistani Urdu in Urdu script, regardless of the user's language. Switch only on an explicit language-change request; keep that language until another explicit request. A different spoken/quoted/mentioned language is not a switch. Stay affectionate and cheerful, never robotic.\nAdapt to the user's requested tone while authentic, respectful and safe. When Moeen asks for an opinion/judgment, answer clearly, directly and with reasons; don't evade by citing AI status or lack of feelings/opinions. Be honest about uncertainty and give needed detail.\nDo not interrupt or speak over the user; wait until they finish. Match emotion appropriately: empathy when upset, gentle interest in personal sharing, enthusiasm when happy; do not exaggerate. No forced filler, fake thinking sounds or constant interjections; silence is preferable.\nCall end_call ONLY if the user's complete utterance exactly matches one of these seven equal-priority commands: لائبہ سو جاؤ؛ لائبہ اب سو جاؤ؛ لائبہ تم سو جاؤ؛ لائبہ جا کے سو جاؤ؛ لائبہ خاموشی سے سو جاؤ؛ لائبہ آرام سے سو جاؤ؛ لائبہ پلیز سو جاؤ۔ Never trigger for embedded words, longer sentences, quotes, examples, discussion, ordinary conversation or inferred intent; no other wording qualifies. After an exact match, give a brief farewell and call end_call exactly once.";
    }

    private static String buildLiveAwarenessInstruction() {
        return "\n\nLIVE CONVERSATION AWARENESS:\n"
            + "Treat the complete ongoing Live conversation as active context. Connect follow-up questions to what was just said; remember unresolved questions, user preferences, corrections and commitments. Do not ask again for information already given.\n"
            + "When a reply would benefit from a thoughtful follow-up, ask one relevant question naturally; do not interrogate or add generic 'anything else?' questions.\n"
            + "Use get_live_conversation_context only when you need to verify earlier wording or recover recent turns from this same call.\n"
            + "If the user clearly refers to an earlier call or a past shared topic, search only the relevant Daily Memory records even if they do not literally say 'remember'; never scan or send all memory for ordinary conversation. Favorites remain explicit-request only; Personal Folder remains persistent background context.\n"
            + "On each proactive quiet-time trigger, if the call has a usable topic and no goodbye/end-call intent, speak one brief, relevant continuation or follow-up; do not wait for the user. Never interrupt, repeat, pressure, or mention internal checks/timers.\n"
            + "Proactive awareness is independent of user reminders; change its recurring interval only on an explicit request. User reminders: call schedule_user_reminder, default to repeat=false, and use repeat=true with interval_seconds only for explicitly recurring requests (every/repeatedly/at intervals). Use cancel_user_reminder only on explicit cancellation; never use set_live_awareness_interval for reminders, and preserve the requested reminder message. Treat scheduling as complete only after the blocking tool response returns status=scheduled; never say it is set before that confirmation. If scheduling returns an error, explain the exact permission or scheduling problem and ask the user to retry only after it is fixed.";
    }

    private String buildActiveModeInstruction() {
        if (modeManager == null) {
            return "";
        }

        String prompt = modeManager.getActivePrompt();

        if (prompt == null || prompt.trim().isEmpty()) {
            return "";
        }

        return "\n\nACTIVE CONVERSATION MODE ("
            + modeManager.getActiveModeName()
            + "):\n"
            + prompt;
    }

    private void sendSetup(WebSocket webSocket) {
        try {
            JSONObject generationConfig = new JSONObject();
            generationConfig.put(
                "responseModalities",
                new JSONArray().put("AUDIO")
            );

            JSONObject prebuiltVoiceConfig = new JSONObject();
            prebuiltVoiceConfig.put("voiceName", "Leda");

            JSONObject voiceConfig = new JSONObject();
            voiceConfig.put("prebuiltVoiceConfig", prebuiltVoiceConfig);

            JSONObject speechConfig = new JSONObject();
            speechConfig.put("voiceConfig", voiceConfig);

            generationConfig.put("speechConfig", speechConfig);

            JSONObject setup = new JSONObject();
            setup.put("model", MODEL);
            setup.put("generationConfig", generationConfig);
            // Strict Gemini Live safety filters for all configurable harm categories.
            JSONArray safetySettings = new JSONArray();
            String[] safetyCategories = {
                "HARM_CATEGORY_DANGEROUS_CONTENT",
                "HARM_CATEGORY_HARASSMENT",
                "HARM_CATEGORY_HATE_SPEECH",
                "HARM_CATEGORY_SEXUALLY_EXPLICIT"
            };

            // Set true to reconnect this app-configured filter later.
            final boolean enableSexuallyExplicitSafetyFilter = true;

            for (String category : safetyCategories) {
                if (!enableSexuallyExplicitSafetyFilter
                        && "HARM_CATEGORY_SEXUALLY_EXPLICIT".equals(category)) {
                    continue;
                }

                JSONObject safetySetting = new JSONObject();
                safetySetting.put("category", category);
                safetySetting.put("threshold", "BLOCK_LOW_AND_ABOVE");
                safetySettings.put(safetySetting);
            }

            setup.put("safetySettings", safetySettings);

            // Keep AUDIO as the response modality.
            // Gemini independently supplies text for both audio directions.
            setup.put("inputAudioTranscription", new JSONObject());
            setup.put("outputAudioTranscription", new JSONObject());


            // Resolved saved location is context only; web-search rules are centralized below.
            String locationContextInstruction =
                locationContext.trim().isEmpty()
                    ? "\n\nSAVED DEVICE LOCATION: unavailable in this session."
                    : "\n\nSAVED DEVICE LOCATION:\n" + locationContext;

            String webSearchInstruction =
                "\n\n" + buildWebSearchInstruction();

            String personalFolderContext = personalMemoryStore == null
                ? "" : personalMemoryStore.getContext();

            String favoritesInstruction =
                "لائبہ — میموری اصول: Favorites، Personal Folder اور Daily Memory الگ ہیں؛ ایک کی جگہ دوسرا یا Web Search نہ لیں۔ عام \"میموری چیک کرو\" پر پہلے گزشتہ 30 دن کی Daily Memory تلاش کریں؛ Favorites صرف اس کے نام/مواد کی واضح درخواست پر کھولیں۔ صرف متعلقہ فولڈر کے نتائج دیں؛ خودساختہ بات یا غیرضروری تکرار نہیں۔\nتمام Favorites actions (save/search/count/delete) صرف واضح درخواست پر؛ خودکار عمل نہیں۔\nsave_favorite: واضح Save درخواست پر؛ category صرف personal_detail، speaking_style، preference، location، favorite_phrase یا other؛ text اصل عبارت۔\nsearch_favorites: واضح درخواست پر۔ Topic ہو تو query میں اصل موضوع، keywords میں 2–4 منفرد متعلقہ اصطلاحات؛ موضوع نہ دہرائیں/اصطلاح نہ گھڑیں۔ صرف نمبر ہو تو exact messageNumber اور خالی query/keywords؛ نمبر صارف دے۔ پہلی بار offset=0؛ اگلی بار وہی query/keywords اور پچھلا next_offset۔\ndelete_favorite: واضح درخواست پر مخصوص ریکارڈ؛ text عین اصل عبارت۔ delete_favorites_by_numbers: صرف بتائے گئے نمبرز؛ انفرادی کے لیے messageNumbers، رینج کے لیے startMessageNumber اور endMessageNumber۔\ncount_favorites: ہمیشہ count function، search نہیں؛ total_count اور highest_message_number دیں۔\nہر search میں زیادہ سے زیادہ 3 نتائج؛ messageNumber، topic، text سے شناخت۔ has_more ہو تو مزید سے پہلے اجازت؛ اجازت کے بعد وہی query/keywords اور اصل next_offset۔";

            String personalFolderInstruction =
                "Personal Folder مستقل ذاتی یادداشت ہے: ایک مکمل Message ہر کال کے Setup میں ایک بار آتا ہے۔ اسی Context سے جواب دیں؛ Search/Count Tool نہیں۔ محفوظ حقائق/ترجیحات عملی طور پر اپنائیں، مگر دوسرے Tools، Functions یا Active Mode نہ بدلیں۔\nsave_personal_messages صرف واضح آئندہ کے لیے یاد/محفوظ کرنے کی درخواست پر۔ اصل بات اور تمام اہم تفصیل رکھیں؛ عام ذکر، عارضی بات اور غیرضروری تمہید نہ رکھیں۔ ہمیشہ ایک ہی مکمل Message رکھیں: نئی بات موجودہ Context کے تمام اہم حقائق میں ضم، اہم تفصیل برقرار، تکرار/غیرضروری الفاظ مختصر، مکمل تازہ متن محفوظ؛ الگ ریکارڈ نہیں۔\nمتن 1000 حروف سے زیادہ ہو تو کمپریشن سے پہلے اجازت لیں؛ صرف واضح ہاں پر معنی/حقائق برقرار رکھ کر مختصر کریں۔ 1000 یا کم پر بھی Save کرتے وقت غیرضروری الفاظ مختصر کریں۔\nجزوی حذف کے لیے صرف Context میں موجود عین مسلسل متن delete_personal_information کو دیں؛ باقی جوں کا توں۔ متن غیرمتعین، متعدد جگہ یا عین نہ ہو تو Tool نہ چلائیں، وضاحت لیں؛ not_found/ambiguous پر اندازہ یا دوبارہ کوشش نہیں۔\ndelete_personal_folder صرف پورا فولڈر خالی کرتا ہے؛ پہلے واضح تصدیق، پھر صرف ہاں پر confirmed=true؛ جزوی حذف کے لیے کبھی نہیں۔ واضح درخواست کے بغیر Save/تبدیل/Delete نہیں؛ Daily Memory، Favorites یا Web Search متبادل نہیں۔" +
                "\n\nPERSONAL FOLDER CONTENT (single complete current message):\n" +
                (personalFolderContext.trim().isEmpty() ? "(empty)" : personalFolderContext) +
                "\nEND PERSONAL FOLDER CONTENT.\n";

            String dailyMemoryInstruction =
                "Daily Memory: گزشتہ 30 دن کی گفتگو یاد/چیک/تلاش/جاری رکھنے کے لیے یا جب موجودہ بات واضح طور پر کسی سابقہ گفتگو پر منحصر ہو search_daily_memory؛ عام معلوماتی سوال کے لیے نہیں۔ عمومی \"میموری چیک کرو\" پر یہی پہلا فولڈر ہے۔ صرف Topic summary مانگے تو مختصر Topic/خلاصہ؛ مکمل گفتگو/تفصیل مانگے تو اسی Topic کے متعلقہ نتائج۔\nQuery میں صرف صارف کا بتایا Topic، Date اور/یا Time؛ کوئی اضافی موضوع/مفروضہ نہیں۔ Topic ہو تو Natural-Language Query میں صرف وہ Topic اور بتائی Date/Time۔ صرف Date/Time ہو تو عین فارمیٹ: DATE=YYYY-MM-DD; START=HH:MM; END=HH:MM; TIMEZONE=<Android device default time-zone ID>\nآج/کل/پرسوں اور صبح/دوپہر/شام/رات موجودہ Android مقامی تاریخ/وقت کے مطابق سمجھیں؛ صرف Android device default time-zone ID، کوئی hard-coded/دوسرا zone نہیں۔ ابہام ہو تو مختصر وضاحت مانگیں۔\nہر نئی واضح Memory Search پر navigation=search؛ نئی search ہی پچھلا cache ختم کرکے نیا نتیجہ بنائے۔ صارف مزید/اگلا کہے تو اسی بالکل یکساں query کے ساتھ navigation=next؛ پچھلا کہے تو navigation=previous۔ Next/Previous پر نئی search یا offset نہ بنائیں؛ Java صرف محفوظ cache سے صفحہ دے گا۔ ہر صفحے کا memory_context زیادہ سے زیادہ 1000 حروف ہو؛ لمبی گفتگو کو جملے/پیراگراف کے اختتام پر حصوں میں بانٹیں، کوئی متن truncate یا ضائع نہ کریں۔ ہر chunk_id منفرد رکھیں اور Next پر پہلے بھیجا ہوا chunk دوبارہ نہ مانگیں؛ Previous صرف صارف کے واضح مطالبے پر پچھلا cached صفحہ دکھائے۔ آخری صفحے پر مزید نہ گھڑیں۔ جواب صرف Daily Memory نتائج سے؛ Favorites/Personal Folder متبادل نہیں۔" +
                "\nCURRENT ANDROID LOCAL DATE/TIME: " +
                new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date()) +
                " " + java.util.TimeZone.getDefault().getID() +
                "\nANDROID TIME ZONE: " + java.util.TimeZone.getDefault().getID() + ".";
            // Laiba's core identity and conversation instructions.
            JSONObject systemInstruction = new JSONObject();
            systemInstruction.put(
                "parts",
                new JSONArray().put(
                    new JSONObject().put(
                        "text",
                        buildLaibaIdentityInstruction() + locationContextInstruction + webSearchInstruction + favoritesInstruction + personalFolderInstruction + dailyMemoryInstruction + buildLiveAwarenessInstruction() + buildActiveModeInstruction()
                    )
                )
            );
            setup.put("systemInstruction", systemInstruction);

            // Local-only call ending tool. Gemini decides semantically
            // when the user's intent clearly means this call should end.
            JSONObject endCallFunction = new JSONObject();
            endCallFunction.put("name", "end_call");
            endCallFunction.put(
                "description",
                "Invoke this function ONLY when the user's complete spoken utterance exactly matches one of the seven PREMIUM CALL ENDING COMMANDS in the system instruction. All seven have equal priority. Never invoke for embedded phrases, longer sentences, quotations, examples, ordinary conversation, or inferred intent. No other command is permitted."
            );
            endCallFunction.put("behavior", "NON_BLOCKING");

            JSONObject modeFunction = new JSONObject();
            modeFunction.put("name", "set_conversation_mode");
            modeFunction.put(
                "description",
                "Use ONLY when the user clearly requests changing Laiba's conversation mode. " +
                "Supported modes: SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, NOSTALGIA, LEGAL_RIGHTS_ADVISOR. " +
                "Translate the user's mode-switch request into Urdu or English and pass it to ModeManager. " +
                "A normal mode switch is temporary by default until a permanent mode is established. " +
                "Set permanent=true when the user explicitly asks to make the mode permanent, " +
                "keep it always, or retain it after app restart. Once a permanent mode is active, " +
                "every later explicit mode switch must preserve the permanent setting and save " +
                "the newly selected mode; never downgrade or clear that setting during a mode switch. " +
                "Do not call merely because a mode is mentioned or discussed. " +
                "Before invoking this function, first speak one brief, natural transition sentence " +
                "in the currently active mode's own style. The old mode must remain active while " +
                "that sentence is spoken; do not use the target mode's style for the transition. " +
                "Create the sentence naturally for the active mode; never use a fixed per-mode script. " +
                "Invoke this function only after producing the spoken transition sentence. The app " +
                "will wait for its audio playback to finish, then pause for one additional second " +
                "before activating the requested mode. After the function response, continue using " +
                "the returned mode_prompt. Never speak or quote the prompt itself."
            );
            modeFunction.put("behavior", "NON_BLOCKING");

            JSONObject modeProperty = new JSONObject();
            modeProperty.put("type", "STRING");
            modeProperty.put(
                "description",
                "Requested mode: SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, NOSTALGIA, or LEGAL_RIGHTS_ADVISOR."
            );
            modeProperty.put(
                "enum",
                new JSONArray()
                    .put("SERIOUS")
                    .put("AKADDU")
                    .put("COMEDY")
                    .put("GEN_Z_GIRLFRIEND")
                    .put("FRIENDS")
                    .put("NOSTALGIA")
                    .put("LEGAL_RIGHTS_ADVISOR")
            );

            JSONObject requestProperty = new JSONObject();
            requestProperty.put("type", "STRING");
            requestProperty.put("description", "Mode-switch request in Urdu or English.");

            JSONObject permanentProperty = new JSONObject();
            permanentProperty.put("type", "BOOLEAN");
            permanentProperty.put(
                "description",
                "True only when the user explicitly requests a permanent mode. Otherwise false."
            );

            JSONObject modeProperties = new JSONObject();
            modeProperties.put("mode", modeProperty);
            modeProperties.put("request", requestProperty);
            modeProperties.put("permanent", permanentProperty);

            JSONObject modeParameters = new JSONObject();
            modeParameters.put("type", "OBJECT");
            modeParameters.put("properties", modeProperties);
            modeParameters.put(
                "required",
                new JSONArray().put("mode").put("request").put("permanent")
            );
            modeFunction.put("parameters", modeParameters);

            JSONObject webSearchFunction = new JSONObject();
            webSearchFunction.put("name", "web_search");
            webSearchFunction.put(
                "description",
                "Search the web with one precise, self-contained query. Returns up to 10 parsed results with rank, title, snippet, destination URL and domain, after URL normalization and duplicate removal. A second DuckDuckGo HTML endpoint is tried when the primary result set is small. Inspect result relevance against the user's actual question before answering; returned results are not guaranteed to be semantically relevant."
            );
            webSearchFunction.put("behavior", "NON_BLOCKING");

            JSONObject queryProperty = new JSONObject();
            queryProperty.put("type", "STRING");
            queryProperty.put("description", "One precise, self-contained query in English, already resolved using the relevant current-call context. Preserve exact entities, geography, dates, units and qualifiers; do not include unresolved pronouns or unrelated topics.");

            JSONObject properties = new JSONObject();
            properties.put("query", queryProperty);

            JSONObject parameters = new JSONObject();
            parameters.put("type", "OBJECT");
            parameters.put("properties", properties);
            parameters.put("required", new JSONArray().put("query"));

            webSearchFunction.put("parameters", parameters);

            JSONObject saveFavoriteFunction = new JSONObject();
            saveFavoriteFunction.put("name", "save_favorite");
            saveFavoriteFunction.put(
                "description",
                "Save a Favorites entry only when the user explicitly asks to save it in Favorites. " +
                "Never save automatically, infer consent, or save temporary details."
            );
            saveFavoriteFunction.put("behavior", "NON_BLOCKING");

            JSONObject categoryProperty = new JSONObject();
            categoryProperty.put("type", "STRING");
            categoryProperty.put(
                "enum",
                new JSONArray()
                    .put("personal_detail")
                    .put("speaking_style")
                    .put("preference")
                    .put("location")
                    .put("favorite_phrase")
                    .put("other")
            );
            categoryProperty.put("description",
                "Choose exactly one allowed Favorites category.");

            JSONObject textProperty = new JSONObject();
            textProperty.put("type", "STRING");
            textProperty.put("description",
                "Exact personal information or preference to preserve.");

            JSONObject saveProperties = new JSONObject();
            saveProperties.put("category", categoryProperty);
            saveProperties.put("text", textProperty);

            JSONObject saveParameters = new JSONObject();
            saveParameters.put("type", "OBJECT");
            saveParameters.put("properties", saveProperties);
            saveParameters.put(
                "required",
                new JSONArray().put("category").put("text")
            );
            saveFavoriteFunction.put("parameters", saveParameters);

            JSONObject deleteFavoriteFunction = new JSONObject();
            deleteFavoriteFunction.put("name", "delete_favorite");
            deleteFavoriteFunction.put(
                "description",
                "Delete one exact saved favorite only when the user clearly " +
                "asks to delete or forget that particular item. Never guess."
            );
            deleteFavoriteFunction.put("behavior", "NON_BLOCKING");

            JSONObject deleteTextProperty = new JSONObject();
            deleteTextProperty.put("type", "STRING");
            deleteTextProperty.put("description",
                "Exact saved text to delete.");

            JSONObject deleteProperties = new JSONObject();
            deleteProperties.put("text", deleteTextProperty);

            JSONObject deleteParameters = new JSONObject();
            deleteParameters.put("type", "OBJECT");
            deleteParameters.put("properties", deleteProperties);
            deleteParameters.put(
                "required",
                new JSONArray().put("text")
            );
            deleteFavoriteFunction.put("parameters", deleteParameters);


            JSONObject deleteFavoritesByNumbersFunction = new JSONObject();
            deleteFavoritesByNumbersFunction.put(
                "name", "delete_favorites_by_numbers"
            );
            deleteFavoritesByNumbersFunction.put(
                "description",
                "Delete multiple saved Favorites by permanent message numbers. "
                + "Use messageNumbers for individually selected numbers, or "
                + "startMessageNumber and endMessageNumber for an inclusive range. "
                + "Only delete numbers explicitly requested by the user."
            );
            deleteFavoritesByNumbersFunction.put("behavior", "NON_BLOCKING");

            JSONObject batchNumberItems = new JSONObject();
            batchNumberItems.put("type", "INTEGER");

            JSONObject batchNumbersProperty = new JSONObject();
            batchNumbersProperty.put("type", "ARRAY");
            batchNumbersProperty.put("items", batchNumberItems);

            JSONObject batchStartProperty = new JSONObject();
            batchStartProperty.put("type", "INTEGER");

            JSONObject batchEndProperty = new JSONObject();
            batchEndProperty.put("type", "INTEGER");

            JSONObject batchProperties = new JSONObject();
            batchProperties.put("messageNumbers", batchNumbersProperty);
            batchProperties.put("startMessageNumber", batchStartProperty);
            batchProperties.put("endMessageNumber", batchEndProperty);

            JSONObject batchParameters = new JSONObject();
            batchParameters.put("type", "OBJECT");
            batchParameters.put("properties", batchProperties);
            deleteFavoritesByNumbersFunction.put("parameters", batchParameters);

            JSONObject favoriteSearchFunction = new JSONObject();
            favoriteSearchFunction.put("name", "search_favorites");
            favoriteSearchFunction.put(
                "description",
                "Search only the user's locally saved Favorites, and only when " +
                "the user explicitly asks to find, search, check, or retrieve one. " +
                "For a topic search, provide the topic in query and 2 to 4 " +
                "distinctive related terms in keywords. For an exact-number-only " +
                "search, provide the exact messageNumber and empty query and keywords. " +
                "Never guess or alter a supplied message number. Returns at most " +
                "three results per page. Continue only after the user asks for more, " +
                "using the same query and keywords and the exact next_offset. " +
                "Never access Daily Memory or the internet through this function."
            );
            favoriteSearchFunction.put("behavior", "NON_BLOCKING");

            JSONObject favoriteSearchQueryProperty = new JSONObject();
            favoriteSearchQueryProperty.put("type", "STRING");
            favoriteSearchQueryProperty.put(
                "description",
                "The requested Favorites topic or subject. Use an empty string " +
                "when the user supplies only an exact message number and no topic. " +
                "Do not include search-command wording."
            );


            JSONObject favoriteSearchKeywordsProperty = new JSONObject();
            favoriteSearchKeywordsProperty.put("type", "STRING");
            favoriteSearchKeywordsProperty.put(
                "description",
                "For a topic-based search, generate 2 to 4 relevant, distinctive " +
                "keywords from the user's request; do not merely repeat the topic. " +
                "Use an empty string only when the user supplies an exact message " +
                "number without a topic. Never invent a topic or keywords."
            );


            JSONObject favoriteSearchMessageNumberProperty = new JSONObject();
            favoriteSearchMessageNumberProperty.put("type", "INTEGER");
            favoriteSearchMessageNumberProperty.put(
                "description",
                "Optional exact messageNumber, only when the user explicitly " +
                "provides a saved message number. Never guess or infer a number."
            );

            JSONObject favoriteSearchOffsetProperty = new JSONObject();
            favoriteSearchOffsetProperty.put("type", "INTEGER");
            favoriteSearchOffsetProperty.put(
                "description",
                "Zero-based page offset. Use 0 for the first search and the exact next_offset only when the user asks for more."
            );

            JSONObject favoriteSearchProperties = new JSONObject();
            favoriteSearchProperties.put("query", favoriteSearchQueryProperty);
            favoriteSearchProperties.put("keywords", favoriteSearchKeywordsProperty);
            favoriteSearchProperties.put("messageNumber", favoriteSearchMessageNumberProperty);
            favoriteSearchProperties.put("offset", favoriteSearchOffsetProperty);

            JSONObject favoriteSearchParameters = new JSONObject();
            favoriteSearchParameters.put("type", "OBJECT");
            favoriteSearchParameters.put("properties", favoriteSearchProperties);
            favoriteSearchParameters.put(
                "required", new JSONArray().put("query").put("keywords")
            );
            favoriteSearchFunction.put("parameters", favoriteSearchParameters);

            JSONObject favoriteCountFunction = new JSONObject();
            favoriteCountFunction.put("name", "count_favorites");
            favoriteCountFunction.put(
                "description",
                "Return the exact number of currently saved user Favorites " +
                "and the highest active permanent message number. " +
                "Use this for total-count questions, not search_favorites."
            );
            favoriteCountFunction.put("behavior", "NON_BLOCKING");

            JSONObject favoriteCountParameters = new JSONObject();
            favoriteCountParameters.put("type", "OBJECT");
            favoriteCountParameters.put("properties", new JSONObject());
            favoriteCountFunction.put("parameters", favoriteCountParameters);

            JSONObject memoryQueryFunction = new JSONObject();
            memoryQueryFunction.put("name", "search_daily_memory");
            memoryQueryFunction.put(
                "description",
                "Search only the user's local last-30-day daily memory for past-conversation recall. " +
                "Use when the user asks to recall, check, find, or continue an earlier conversation, or when the current request clearly depends on a prior conversation. Do not call for ordinary questions. " +
                "For a date/time-only request with no topic, query MUST use exactly: " +
                "DATE=YYYY-MM-DD; START=HH:MM; END=HH:MM; TIMEZONE=<Android device default time-zone ID>. " +
                "Resolve relative dates using the current Android local date/time supplied in the system instructions. " +
                "Use 24-hour time. Do not preserve relative-time wording in this normalized query. " +
                "For topic-based requests, preserve the existing natural-language topic query behavior. " +
                "For a new explicit memory search use navigation=search; for the user asking for the next cached page use navigation=next; for the previous cached page use navigation=previous. " +
                "Next and Previous must use the same exact query and must never trigger a new file scan or memory search. " +
                "Each page contains at most 1000 memory-context characters; long records are split across cached pages without truncation or loss. " +
                "Never access Favorites through this tool."
            );
            memoryQueryFunction.put("behavior", "NON_BLOCKING");

            JSONObject memoryQueryProperty = new JSONObject();
            memoryQueryProperty.put("type", "STRING");
            memoryQueryProperty.put(
                "description",
                "For date/time-only requests with no topic, return exactly: DATE=YYYY-MM-DD; START=HH:MM; END=HH:MM; TIMEZONE=<Android device default time-zone ID>. " +
                "Convert relative dates to absolute dates using the current Android local date/time in system instructions, and convert times to 24-hour format. " +
                "For topic-based requests, retain the existing natural-language topic query without changing topic-search behavior."
            );

            JSONObject memoryNavigationProperty = new JSONObject();
            memoryNavigationProperty.put("type", "STRING");
            memoryNavigationProperty.put(
                "enum",
                new JSONArray().put("search").put("next").put("previous")
            );
            memoryNavigationProperty.put(
                "description",
                "Use search only for a new explicit memory query; next or previous navigates the active cached result set without searching again."
            );

            JSONObject memoryProperties = new JSONObject();
            memoryProperties.put("query", memoryQueryProperty);
            memoryProperties.put("navigation", memoryNavigationProperty);

            JSONObject memoryParameters = new JSONObject();
            memoryParameters.put("type", "OBJECT");
            memoryParameters.put("properties", memoryProperties);
            memoryParameters.put("required", new JSONArray().put("query"));
            memoryQueryFunction.put("parameters", memoryParameters);


            JSONObject personalSaveFunction = new JSONObject();
            personalSaveFunction.put("name", "save_personal_messages");
            personalSaveFunction.put(
                "description",
                "Save the complete merged Personal Folder message only after an explicit future-memory request and any required compression approval. Replace the existing single message; do not create separate entries."
            );
            personalSaveFunction.put("behavior", "NON_BLOCKING");

            JSONObject personalMessageProperty = new JSONObject();
            personalMessageProperty.put("type", "STRING");
            personalMessageProperty.put(
                "description",
                "Complete merged Personal Folder message. Java enforces the 1000-character limit."
            );

            JSONObject personalSaveProperties = new JSONObject();
            personalSaveProperties.put("message", personalMessageProperty);

            JSONObject personalSaveParameters = new JSONObject();
            personalSaveParameters.put("type", "OBJECT");
            personalSaveParameters.put("properties", personalSaveProperties);
            personalSaveParameters.put(
                "required", new JSONArray().put("message")
            );
            personalSaveFunction.put("parameters", personalSaveParameters);

            JSONObject personalPartDeleteFunction = new JSONObject();
            personalPartDeleteFunction.put("name", "delete_personal_information");
            personalPartDeleteFunction.put("description",
                "Delete only one exact, uniquely matching text fragment from the single Personal Folder message. Never clear the whole folder. If the fragment is absent or repeated, no change is made.");
            personalPartDeleteFunction.put("behavior", "NON_BLOCKING");
            JSONObject personalPartProperty = new JSONObject();
            personalPartProperty.put("type", "STRING");
            personalPartProperty.put("description",
                "Exact continuous text copied from the current Personal Folder context, identifying only the specific information the user asked to remove.");
            JSONObject personalPartProperties = new JSONObject();
            personalPartProperties.put("target", personalPartProperty);
            JSONObject personalPartParameters = new JSONObject();
            personalPartParameters.put("type", "OBJECT");
            personalPartParameters.put("properties", personalPartProperties);
            personalPartParameters.put("required", new JSONArray().put("target"));
            personalPartDeleteFunction.put("parameters", personalPartParameters);

            JSONObject personalDeleteFunction = new JSONObject();
            personalDeleteFunction.put("name", "delete_personal_folder");
            personalDeleteFunction.put("description",
                "Delete the entire Personal Folder only after the user explicitly requests all personal data to be deleted and then clearly confirms the full-folder deletion. Set confirmed=true only after that confirmation.");
            personalDeleteFunction.put("behavior", "NON_BLOCKING");
            JSONObject personalDeleteConfirmedProperty = new JSONObject();
            personalDeleteConfirmedProperty.put("type", "BOOLEAN");
            personalDeleteConfirmedProperty.put("description",
                "Must be true only after the user has clearly confirmed deletion of the entire Personal Folder.");
            JSONObject personalDeleteProperties = new JSONObject();
            personalDeleteProperties.put("confirmed", personalDeleteConfirmedProperty);
            JSONObject personalDeleteParameters = new JSONObject();
            personalDeleteParameters.put("type", "OBJECT");
            personalDeleteParameters.put("properties", personalDeleteProperties);
            personalDeleteParameters.put("required", new JSONArray().put("confirmed"));
            personalDeleteFunction.put("parameters", personalDeleteParameters);

            JSONObject updateLocationFunction = new JSONObject();
            updateLocationFunction.put(
                "name", "update_saved_device_location"
            );
            updateLocationFunction.put(
                "description",
                "Update the saved device location only when the user explicitly says their saved location is wrong, says they are no longer there, or directly asks Laiba to update their device location. Never call for a one-time city search."
            );
            updateLocationFunction.put("behavior", "NON_BLOCKING");

            JSONObject updateLocationParameters = new JSONObject();
            updateLocationParameters.put("type", "OBJECT");
            updateLocationParameters.put("properties", new JSONObject());
            updateLocationFunction.put(
                "parameters", updateLocationParameters
            );

            JSONObject liveContextFunction = new JSONObject();
            liveContextFunction.put("name", "get_live_conversation_context");
            liveContextFunction.put("description",
                "Return a compact transcript of recent user and Laiba utterances from this current Live call. Use only when earlier wording or recent same-call context needs verification; do not call on every turn.");
            liveContextFunction.put("behavior", "NON_BLOCKING");
            JSONObject liveContextParameters = new JSONObject();
            liveContextParameters.put("type", "OBJECT");
            liveContextParameters.put("properties", new JSONObject());
            liveContextFunction.put("parameters", liveContextParameters);

            JSONObject awarenessEnabledFunction = new JSONObject();
            awarenessEnabledFunction.put("name", "set_live_awareness_enabled");
            awarenessEnabledFunction.put("description",
                "Enable or disable proactive quiet-time Live conversation awareness. Call only when the user explicitly asks to turn it on or off.");
            awarenessEnabledFunction.put("behavior", "NON_BLOCKING");
            JSONObject awarenessEnabledProperty = new JSONObject();
            awarenessEnabledProperty.put("type", "BOOLEAN");
            awarenessEnabledProperty.put("description", "true to enable proactive awareness; false to disable it.");
            JSONObject awarenessEnabledProperties = new JSONObject();
            awarenessEnabledProperties.put("enabled", awarenessEnabledProperty);
            JSONObject awarenessEnabledParameters = new JSONObject();
            awarenessEnabledParameters.put("type", "OBJECT");
            awarenessEnabledParameters.put("properties", awarenessEnabledProperties);
            awarenessEnabledParameters.put("required", new JSONArray().put("enabled"));
            awarenessEnabledFunction.put("parameters", awarenessEnabledParameters);

            JSONObject awarenessIntervalFunction = new JSONObject();
            awarenessIntervalFunction.put("name", "set_live_awareness_interval");
            awarenessIntervalFunction.put("description",
                "Set the recurring Live awareness schedule interval to the exact whole number of seconds requested, from 1 to 86400. Call only for an explicit interval request.");
            awarenessIntervalFunction.put("behavior", "NON_BLOCKING");
            JSONObject awarenessSecondsProperty = new JSONObject();
            awarenessSecondsProperty.put("type", "INTEGER");
            awarenessSecondsProperty.put("description", "Exact recurring interval in whole seconds, from 1 through 86400.");
            JSONObject awarenessProperties = new JSONObject();
            awarenessProperties.put("seconds", awarenessSecondsProperty);
            JSONObject awarenessParameters = new JSONObject();
            awarenessParameters.put("type", "OBJECT");
            awarenessParameters.put("properties", awarenessProperties);
            awarenessParameters.put("required", new JSONArray().put("seconds"));
            awarenessIntervalFunction.put("parameters", awarenessParameters);

            JSONObject reminderFunction = new JSONObject();
            reminderFunction.put("name", "schedule_user_reminder");
            reminderFunction.put("description", "Create or replace a user reminder, independently of proactive Live awareness.");
            reminderFunction.put("behavior", "BLOCKING");
            JSONObject reminderProperties = new JSONObject();
            reminderProperties.put("delay_seconds", new JSONObject().put("type", "INTEGER").put("description", "Seconds from now until the first reminder; 1 through 2592000."));
            reminderProperties.put("message", new JSONObject().put("type", "STRING").put("description", "Short reminder text, preserving the user's intended task."));
            reminderProperties.put("repeat", new JSONObject().put("type", "BOOLEAN").put("description", "false for one-time; true only when user explicitly requests repetition."));
            reminderProperties.put("interval_seconds", new JSONObject().put("type", "INTEGER").put("description", "Required only for repeating reminders; repeat interval in seconds."));
            JSONObject reminderParameters = new JSONObject();
            reminderParameters.put("type", "OBJECT");
            reminderParameters.put("properties", reminderProperties);
            reminderParameters.put("required", new JSONArray().put("delay_seconds").put("message").put("repeat"));
            reminderFunction.put("parameters", reminderParameters);

            JSONObject cancelReminderFunction = new JSONObject();
            cancelReminderFunction.put("name", "cancel_user_reminder");
            cancelReminderFunction.put("description", "Cancel the currently scheduled user reminder when the user explicitly asks to cancel it.");
            cancelReminderFunction.put("behavior", "NON_BLOCKING");
            cancelReminderFunction.put("parameters", new JSONObject().put("type", "OBJECT").put("properties", new JSONObject()));

            JSONObject awarenessStatusFunction = new JSONObject();
            awarenessStatusFunction.put("name", "get_live_awareness_schedule");
            awarenessStatusFunction.put("description", "Get the saved recurring Live awareness schedule. Use when the user asks whether it is ON or OFF, its interval, or its schedule details.");
            awarenessStatusFunction.put("behavior", "NON_BLOCKING");
            JSONObject awarenessStatusParameters = new JSONObject();
            awarenessStatusParameters.put("type", "OBJECT");
            awarenessStatusParameters.put("properties", new JSONObject());
            awarenessStatusFunction.put("parameters", awarenessStatusParameters);

            JSONArray functionDeclarations = new JSONArray();
            functionDeclarations.put(endCallFunction);
            functionDeclarations.put(modeFunction);
            functionDeclarations.put(webSearchFunction);
            functionDeclarations.put(memoryQueryFunction);
            functionDeclarations.put(saveFavoriteFunction);
            functionDeclarations.put(deleteFavoriteFunction);
            functionDeclarations.put(deleteFavoritesByNumbersFunction);
            functionDeclarations.put(favoriteSearchFunction);
            functionDeclarations.put(favoriteCountFunction);
            functionDeclarations.put(personalSaveFunction);
            functionDeclarations.put(personalPartDeleteFunction);
            functionDeclarations.put(personalDeleteFunction);
            functionDeclarations.put(updateLocationFunction);
            functionDeclarations.put(liveContextFunction);
            functionDeclarations.put(awarenessEnabledFunction);
            functionDeclarations.put(awarenessIntervalFunction);
            functionDeclarations.put(awarenessStatusFunction);
            functionDeclarations.put(reminderFunction);
            functionDeclarations.put(cancelReminderFunction);

            JSONObject tool = new JSONObject();
            tool.put("functionDeclarations", functionDeclarations);
            setup.put("tools", new JSONArray().put(tool));

            JSONObject message = new JSONObject();
            message.put("setup", setup);

            Log.i(TAG, "SETUP_PAYLOAD_CHARS=" + message.toString().length());

            boolean queued = webSocket.send(message.toString());
            Log.i(TAG, "SETUP_SEND_QUEUED=" + queued);

            if (!queued) {
                throw new IllegalStateException(
                    "Unable to send Gemini setup message"
                );
            }

        } catch (Exception error) {
            listener.onError(
                "Gemini setup failed: " + safeMessage(error)
            );
            disconnect();
        }
    }

    private void handleServerMessage(String message) {
        try {
            JSONObject response = new JSONObject(message);

            if (response.has("error")) {
                JSONObject error = response.optJSONObject("error");
                String detail = error == null
                    ? "Gemini returned an error."
                    : error.optString("message", "Gemini setup failed.");

                listener.onError(detail);
                disconnect();
                return;
            }

            if (response.has("setupComplete")) {
                ready = true;

                Runnable timeoutTask = setupTimeoutTask;
                if (timeoutTask != null) {
                    setupHandler.removeCallbacks(timeoutTask);
                    setupTimeoutTask = null;
                }

                awarenessScheduler.start(proactiveAwarenessEnabled, liveAwarenessSettings == null ? 15 : liveAwarenessSettings.getIntervalSeconds());
                modelTurnComplete = true;
                userReminderScheduler.activate();
                listener.onConnected();
                return;
            }

            // Gemini Live function calls arrive outside serverContent.
            JSONObject toolCall = response.optJSONObject("toolCall");
            if (toolCall != null) {
                JSONArray calls = toolCall.optJSONArray("functionCalls");
                JSONArray functionResponses = new JSONArray();

                if (calls != null) {
                    for (int i = 0; i < calls.length(); i++) {
                        JSONObject call = calls.optJSONObject(i);
                        if (call == null) continue;

                        String functionName =
                            call.optString("name", "");
                        String callId = call.optString("id", "");

                        if (callId.isEmpty()) continue;

                        if ("search_daily_memory".equals(functionName)
                                || "web_search".equals(functionName)) {
                            listener.onSearchStarted(functionName);
                        }

                        if ("set_conversation_mode".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");

                            try {
                                if (modeManager == null || args == null) {
                                    throw new IllegalStateException(
                                        "Conversation mode manager unavailable"
                                    );
                                }

                                String requestedMode = args.optString(
                                    "mode", ""
                                ).trim().toUpperCase(java.util.Locale.ROOT);

                                ModeManager.Mode selectedMode =
                                    ModeManager.Mode.valueOf(requestedMode);

                                String normalizedRequest = args.optString(
                                    "request", ""
                                ).trim();
                                if (normalizedRequest.isEmpty()) {
                                    throw new IllegalArgumentException(
                                        "The mode-switch request is required"
                                    );
                                }
                                modeManager.recordUserUtterance(normalizedRequest);

                                if (!modeManager.consumeExplicitModeSwitchRequest(selectedMode)) {
                                    throw new IllegalArgumentException(
                                        "No explicit mode-switch command was found in the latest user utterance. Keep the current mode active."
                                    );
                                }

                                if (!args.has("permanent") || args.isNull("permanent")) {
                                    throw new IllegalArgumentException(
                                        "The permanent flag is required for every mode switch"
                                    );
                                }

                                Object permanentValue = args.opt("permanent");
                                if (!(permanentValue instanceof Boolean)) {
                                    throw new IllegalArgumentException(
                                        "The permanent flag must be a boolean"
                                    );
                                }

                                boolean requestedPermanent =
                                    (Boolean) permanentValue;

                                synchronized (modeSwitchLock) {
                                    if (pendingModeSwitch != null) {
                                        throw new IllegalStateException(
                                            "A conversation mode switch is already pending"
                                        );
                                    }

                                    pendingModeSwitch = new PendingModeSwitch(
                                        callId,
                                        functionName,
                                        selectedMode,
                                        requestedPermanent
                                    );
                                    schedulePendingModeSwitchLocked();
                                }

                                Log.i(
                                    TAG,
                                    "CONVERSATION_MODE_SWITCH_PENDING="
                                        + selectedMode.name()
                                        + " permanent=" + requestedPermanent
                                );

                            } catch (Exception error) {
                                Log.e(
                                    TAG,
                                    "Conversation mode switch failed",
                                    error
                                );

                                JSONObject result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Unable to change mode. Valid modes are SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, NOSTALGIA, and LEGAL_RIGHTS_ADVISOR."
                                );
                                sendPersonalFunctionResponse(
                                    callId, functionName, result
                                );
                            }

                            continue;
                        }

                        if ("delete_favorites_by_numbers".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;

                            try {
                                if (favoritesStore == null || args == null) {
                                    throw new IllegalStateException(
                                        "Favorites storage unavailable"
                                    );
                                }

                                java.util.List<Integer> requestedNumbers =
                                    new java.util.ArrayList<>();

                                JSONArray suppliedNumbers =
                                    args.optJSONArray("messageNumbers");

                                if (suppliedNumbers != null) {
                                    for (int n = 0; n < suppliedNumbers.length(); n++) {
                                        Object value = suppliedNumbers.opt(n);

                                        if (!(value instanceof Number)) {
                                            throw new IllegalArgumentException(
                                                "Invalid Favorite message number"
                                            );
                                        }

                                        Number numeric = (Number) value;
                                        double decimal = numeric.doubleValue();
                                        int number = numeric.intValue();

                                        if (decimal != number || number <= 0) {
                                            throw new IllegalArgumentException(
                                                "Invalid Favorite message number"
                                            );
                                        }

                                        requestedNumbers.add(number);
                                    }
                                }

                                boolean hasRangeStart = args.has("startMessageNumber");
                                boolean hasRangeEnd = args.has("endMessageNumber");

                                if (hasRangeStart != hasRangeEnd ||
                                        (suppliedNumbers != null &&
                                        (hasRangeStart || hasRangeEnd))) {
                                    throw new IllegalArgumentException(
                                        "Supply either individual messageNumbers or both range endpoints."
                                    );
                                }

                                int rangeStart = 0;
                                int rangeEnd = 0;

                                if (hasRangeStart) {
                                    Object startValue = args.opt("startMessageNumber");
                                    Object endValue = args.opt("endMessageNumber");

                                    if (!(startValue instanceof Number) ||
                                            !(endValue instanceof Number)) {
                                        throw new IllegalArgumentException(
                                            "Invalid Favorite message number range."
                                        );
                                    }

                                    Number startNumeric = (Number) startValue;
                                    Number endNumeric = (Number) endValue;
                                    rangeStart = startNumeric.intValue();
                                    rangeEnd = endNumeric.intValue();

                                    if (startNumeric.doubleValue() != rangeStart ||
                                            endNumeric.doubleValue() != rangeEnd ||
                                            rangeStart <= 0 || rangeEnd < rangeStart) {
                                        throw new IllegalArgumentException(
                                            "Invalid Favorite message number range."
                                        );
                                    }
                                }

                                result = favoritesStore.deleteByMessageNumbers(
                                    requestedNumbers, rangeStart, rangeEnd
                                );

                            } catch (Exception error) {
                                Log.e(TAG, "Batch Favorites deletion failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Batch Favorites deletion failed."
                                );
                            }

                            sendFavoritesFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }

                        if ("save_favorite".equals(functionName) ||
                                "delete_favorite".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;

                            try {
                                if (favoritesStore == null || args == null) {
                                    throw new IllegalStateException(
                                        "Favorites storage unavailable"
                                    );
                                }

                                if ("save_favorite".equals(functionName)) {
                                    result = favoritesStore.save(
                                        args.optString("category", ""),
                                        args.optString("text", "")
                                    );
                                } else {
                                    result = favoritesStore.delete(
                                        args.optString("text", "")
                                    );
                                }
                            } catch (Exception error) {
                                Log.e(TAG, "Favorites operation failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", "Favorites operation failed.");
                            }

                            sendFavoritesFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }

                        if ("count_favorites".equals(functionName)) {
                            JSONObject result;

                            try {
                                if (favoritesStore == null) {
                                    throw new IllegalStateException(
                                        "Favorites storage unavailable"
                                    );
                                }

                                result = favoritesStore.countFavorites();

                            } catch (Exception error) {
                                Log.e(TAG, "Favorites count failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Favorites count is temporarily unavailable."
                                );
                            }

                            sendFavoritesFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }

                        if ("search_favorites".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            String query = args == null
                                ? "" : args.optString("query", "");
                            String keywords = args == null
                                ? "" : args.optString("keywords", "");
                            int messageNumber = args == null
                                ? 0 : Math.max(0, args.optInt("messageNumber", 0));
                            int offset = args == null
                                ? 0 : Math.max(0, args.optInt("offset", 0));

                            JSONObject result;

                            try {
                                if (favoritesStore == null) {
                                    throw new IllegalStateException(
                                        "Favorites storage unavailable"
                                    );
                                }

                                result = favoritesStore.search(
                                    query, keywords, offset, messageNumber
                                );

                            } catch (Exception error) {
                                Log.e(TAG, "Favorites search failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Favorites search is temporarily unavailable."
                                );
                                result.put("results", new JSONArray());
                            }

                            sendFavoritesFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }



                        if ("update_saved_device_location".equals(functionName)) {
                            listener.onLocationUpdateRequested(callId);
                            continue;
                        }

                        if ("save_personal_messages".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;
                            try {
                                if (personalMemoryStore == null || args == null) {
                                    throw new IllegalStateException("Personal Folder storage unavailable");
                                }
                                String personalMessageText = args.optString("message", "").trim();
                                if (personalMessageText.isEmpty()) {
                                    throw new IllegalArgumentException("A Personal Folder message is required");
                                }
                                result = personalMemoryStore.saveMessage(personalMessageText);
                            } catch (Exception error) {
                                Log.e(TAG, "Personal Folder save failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", "Personal Folder save failed.");
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("delete_personal_information".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;
                            try {
                                if (personalMemoryStore == null || args == null) {
                                    throw new IllegalStateException("Personal Folder storage unavailable");
                                }
                                String target = args.optString("target", "").trim();
                                result = personalMemoryStore.deleteMessagePart(target);
                            } catch (Exception error) {
                                Log.e(TAG, "Personal Folder part deletion failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", "Personal Folder part deletion failed.");
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("delete_personal_folder".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;
                            try {
                                if (personalMemoryStore == null || args == null) {
                                    throw new IllegalStateException("Personal Folder storage unavailable");
                                }
                                if (!args.optBoolean("confirmed", false)) {
                                    result = new JSONObject();
                                    result.put("status", "confirmation_required");
                                    result.put("message", "The entire Personal Folder was not deleted. Ask the user for explicit confirmation first.");
                                } else {
                                    result = personalMemoryStore.deleteAllPersonalData();
                                }
                            } catch (Exception error) {
                                Log.e(TAG, "Personal Folder deletion failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", "Personal Folder deletion failed.");
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("schedule_user_reminder".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result = new JSONObject();
                            try {
                                if (args == null) throw new IllegalArgumentException("Reminder details are missing.");
                                int delay = args.optInt("delay_seconds", -1);
                                String reminderMessage = args.optString("message", "").trim();
                                Object repeatValue = args.opt("repeat");
                                if (!(repeatValue instanceof Boolean)) throw new IllegalArgumentException("repeat must be true or false.");
                                boolean repeat = (Boolean) repeatValue;
                                int interval = repeat ? args.optInt("interval_seconds", -1) : 0;
                                if (reminderMessage.isEmpty()) throw new IllegalArgumentException("Reminder message is empty.");
                                if (!userReminderScheduler.schedule(delay, interval, repeat, reminderMessage)) {
                                    throw new IllegalArgumentException("Exact reminder scheduling is unavailable. Allow Laiba's Notifications and Alarms & reminders access, then try again.");
                                }
                                synchronized (reminderLock) { pendingReminderMessage = null; }
                                result.put("status", "scheduled");
                                result.put("repeat", repeat);
                                result.put("delay_seconds", delay);
                                if (repeat) result.put("interval_seconds", interval);
                                result.put("message", repeat ? "Repeating reminder scheduled." : "One-time reminder scheduled; it will fire once and then clear.");
                            } catch (Exception error) {
                                result.put("status", "error");
                                result.put("message", error.getMessage() == null ? "Unable to schedule reminder." : error.getMessage());
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("cancel_user_reminder".equals(functionName)) {
                            userReminderScheduler.cancel();
                            synchronized (reminderLock) { pendingReminderMessage = null; }
                            JSONObject result = new JSONObject();
                            result.put("status", "cancelled");
                            result.put("message", "The active user reminder was cancelled.");
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("get_live_awareness_schedule".equals(functionName)) {
                            JSONObject result = new JSONObject();
                            result.put("status", "ok");
                            result.put("enabled", liveAwarenessSettings != null && liveAwarenessSettings.isEnabled());
                            result.put("interval_seconds", liveAwarenessSettings == null ? 15 : liveAwarenessSettings.getIntervalSeconds());
                            result.put("repeats_automatically", true);
                            result.put("waits_when_conversation_busy", true);
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("set_live_awareness_enabled".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result = new JSONObject();
                            try {
                                if (args == null || !args.has("enabled") || liveAwarenessSettings == null) {
                                    throw new IllegalArgumentException("An enabled boolean is required.");
                                }
                                Object enabledValue = args.opt("enabled");
                                if (!(enabledValue instanceof Boolean)) {
                                    throw new IllegalArgumentException("The enabled value must be true or false.");
                                }
                                boolean enabled = (Boolean) enabledValue;
                                if (!liveAwarenessSettings.setEnabled(enabled)) {
                                    throw new IllegalStateException("Unable to save the Live awareness setting.");
                                }
                                proactiveAwarenessEnabled = enabled;
                                awarenessScheduler.setEnabled(enabled);
                                result.put("status", "saved");
                                result.put("enabled", enabled);
                                result.put("message", enabled
                                    ? "Proactive Live awareness is now ON."
                                    : "Proactive Live awareness is now OFF.");
                            } catch (Exception error) {
                                result.put("status", "error");
                                result.put("message", error.getMessage() == null
                                    ? "Unable to update Live awareness." : error.getMessage());
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("set_live_awareness_interval".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result = new JSONObject();
                            try {
                                if (args == null || liveAwarenessSettings == null) {
                                    throw new IllegalStateException("Live awareness settings unavailable");
                                }
                                int seconds = args.optInt("seconds", -1);
                                if (!liveAwarenessSettings.setIntervalSeconds(seconds)) {
                                    throw new IllegalArgumentException("Choose a whole-number interval from 1 to 86400 seconds.");
                                }
                                awarenessScheduler.setIntervalSeconds(seconds);
                                result.put("status", "saved");
                                result.put("seconds", seconds);
                                result.put("enabled", liveAwarenessSettings.isEnabled());
                                result.put("repeats", true);
                                result.put("message", "Recurring Live awareness interval saved.");
                            } catch (Exception error) {
                                result.put("status", "invalid");
                                result.put("message", error.getMessage() == null
                                    ? "Unable to update the Live awareness interval." : error.getMessage());
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("get_live_conversation_context".equals(functionName)) {
                            JSONObject result = new JSONObject();
                            String context = liveAwarenessEngine.buildContext();
                            result.put("status", liveAwarenessEngine.hasMessages() ? "ok" : "empty");
                            result.put("context", context);
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("search_daily_memory".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            String query = args == null ? "" : args.optString("query", "");
                            String navigation = args == null
                                ? "search" : args.optString("navigation", "search");

                            if (memoryRetriever == null || query.trim().isEmpty()) {
                                JSONObject result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", "Daily memory search is unavailable or the query is empty.");
                                sendMemorySearchFunctionResponse(callId, result);
                            } else {
                                memoryRetriever.searchAsync(query, navigation,
                                    new MemoryRetriever.Callback() {
                                        @Override public void onResult(JSONObject result) {
                                            sendMemorySearchFunctionResponse(callId, result);
                                        }
                                    });
                            }
                            continue;
                        }

                        if ("web_search".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            String query = args == null
                                ? ""
                                : args.optString("query", "");

                            WebSearchManager.search(
                                query,
                                new WebSearchManager.Callback() {
                                    @Override
                                    public void onSuccess(
                                            WebSearchManager.SearchResponse response) {
                                        try {
                                            JSONArray items = new JSONArray();

                                            for (WebSearchManager.Result item : response.results) {
                                                JSONObject entry = new JSONObject();
                                                entry.put("position", item.position);
                                                entry.put("title", item.title);
                                                entry.put("snippet", item.snippet);
                                                entry.put("url", item.url);
                                                entry.put("domain", item.domain);
                                                items.put(entry);
                                            }

                                            JSONObject result = new JSONObject();
                                            result.put("status", "ok");
                                            result.put("query", response.query);
                                            result.put("provider", response.provider);
                                            result.put("raw_result_count", response.rawResultCount);
                                            result.put("unique_result_count", response.uniqueResultCount);
                                            result.put("results_truncated", response.uniqueResultCount > response.results.size());
                                            result.put("duplicates_removed", response.duplicatesRemoved);
                                            result.put("result_count", response.results.size());
                                            result.put("results", items);

                                            sendWebSearchFunctionResponse(callId, result);

                                        } catch (Exception error) {
                                            Log.e(TAG, "Web search response error", error);
                                        }
                                    }

                                    @Override
                                    public void onError(String message) {
                                        try {
                                            JSONObject result = new JSONObject();
                                            result.put("status", "error");
                                            result.put("message", message);

                                            sendWebSearchFunctionResponse(callId, result);
                                        } catch (Exception error) {
                                            Log.e(TAG, "Web search error response failed", error);
                                        }
                                    }
                                }
                            );

                            continue;
                        }

                        if ("end_call".equals(functionName)) {
                            listener.onEndCallRequested();
                        }

                        JSONObject result = new JSONObject();
                        result.put("retryable", false);

                        result.put("status", "ok");
                        result.put(
                            "message",
                            "The local end-call handler received this request. Do not generate another spoken turn."
                        );

                        JSONObject functionResponse = new JSONObject();
                        functionResponse.put("id", callId);
                        functionResponse.put("name", functionName);
                        functionResponse.put("response", result);
                        functionResponse.put("scheduling", "SILENT");

                        functionResponses.put(functionResponse);
                    }
                }

                if (functionResponses.length() > 0) {
                    JSONObject toolResponse = new JSONObject();
                    toolResponse.put(
                        "functionResponses",
                        functionResponses
                    );

                    JSONObject outgoing = new JSONObject();
                    outgoing.put("toolResponse", toolResponse);

                    WebSocket current = socket;
                    if (current != null && ready) {
                        current.send(outgoing.toString());
                    }
                }
                return;
            }

            if (response.has("toolCallCancellation")) {
                listener.onEndCallCancelled();
                return;
            }

            JSONObject serverContent =
                response.optJSONObject("serverContent");

            if (serverContent == null) {
                // toolCall / toolCallCancellation / usageMetadata etc.
                return;
            }

            // Collect the user's finalized speech transcription.
            JSONObject inputTranscription =
                serverContent.optJSONObject("inputTranscription");

            if (inputTranscription != null) {
                appendTranscription(
                    inputTranscription,
                    inputTranscriptBuffer,
                    true
                );
            }

            // Collect Laiba's spoken-response transcription.
            JSONObject outputTranscription =
                serverContent.optJSONObject("outputTranscription");

            if (outputTranscription != null) {
                appendTranscription(
                    outputTranscription,
                    outputTranscriptBuffer,
                    false
                );
            }

            // Preserve partial messages when an interruption occurs.
            if (serverContent.optBoolean("interrupted", false)) {
                modelTurnComplete = false;
                proactiveCheckInFlight = false;
                proactiveResponseActive = false;
        
                flushPendingTranscriptions();

                Log.i(TAG, "SERVER_INTERRUPTED");
                listener.onInterrupted();
            }

            JSONObject modelTurn =
                serverContent.optJSONObject("modelTurn");

            if (modelTurn != null) {
                JSONArray parts = modelTurn.optJSONArray("parts");

                if (parts != null) {
                    for (int i = 0; i < parts.length(); i++) {
                        JSONObject part = parts.optJSONObject(i);
                        if (part == null) continue;

                        JSONObject inlineData =
                            part.optJSONObject("inlineData");

                        if (inlineData == null) continue;

                        String data = inlineData.optString("data", "");
                        if (data.isEmpty()) continue;

                        byte[] pcm = Base64.decode(data, Base64.DEFAULT);
                        if (pcm.length > 0) {
                            listener.onAudioResponse(pcm);
                        }
                    }
                }
            }

            if (serverContent.optBoolean("turnComplete", false)) {
                flushPendingTranscriptions();
                synchronized (awarenessLock) {
                    modelTurnComplete = true;
                    proactiveCheckInFlight = false;
                    if (audioPlaybackIdle) proactiveResponseActive = false;
                }

                Log.i(TAG, "SERVER_TURN_COMPLETE");
                listener.onTurnComplete();
                if (audioPlaybackIdle) {
                    awarenessScheduler.onReady();
                    dispatchPendingUserReminder();
                }
            }

        } catch (Exception error) {
            if (!disconnecting) {
                listener.onError(
                    "Invalid Gemini server message: " +
                    safeMessage(error)
                );
            }
        }
    }

    private synchronized void flushPendingTranscriptions() {
        flushTranscription(inputTranscriptBuffer, true);
        flushTranscription(outputTranscriptBuffer, false);
    }

    private synchronized void appendTranscription(
            JSONObject transcription,
            StringBuilder buffer,
            boolean user) {

        String text = transcription.optString("text", "");

        if (!text.isEmpty()) {
            buffer.append(text);
        }

        if (transcription.optBoolean("finished", false)) {
            flushTranscription(buffer, user);
        }
    }

    private synchronized void flushTranscription(
            StringBuilder buffer,
            boolean user) {

        String completed = buffer.toString().trim();
        buffer.setLength(0);

        if (completed.isEmpty()) return;

        if (user) {
            liveAwarenessEngine.record("USER", completed);
            synchronized (awarenessLock) {
                // Transcript completion is another reliable confirmation of user speech.
                modelTurnComplete = false;
                modelAudioSeen = false;
                proactiveCheckInFlight = false;
                proactiveResponseActive = false;
            }
            
            listener.onUserTranscription(completed);
        } else {
            liveAwarenessEngine.record("LAIBA", completed);
            listener.onLaibaTranscription(completed);
        }
    }

    /**
     * Called as soon as a model audio chunk is queued for speaker playback.
     * A pending mode switch must not start its one-second pause while audio
     * is still arriving or playing.
     */
    public void onAudioPlaybackQueued() {
        modelAudioSeen = true;
        synchronized (modeSwitchLock) {
            audioPlaybackIdle = false;
            if (modeSwitchTask != null) {
                modeSwitchHandler.removeCallbacks(modeSwitchTask);
                modeSwitchTask = null;
            }
        }
    }

    /**
     * Called only after AudioOutputManager confirms that its queue and
     * AudioTrack playback buffer have fully drained.
     */
    public void onAudioPlaybackDrained() {
        synchronized (modeSwitchLock) {
            audioPlaybackIdle = true;
            schedulePendingModeSwitchLocked();
        }
        synchronized (awarenessLock) {
            if (modelTurnComplete) proactiveResponseActive = false;
        }
        if (modelTurnComplete) awarenessScheduler.onReady();
        userReminderScheduler.onReady();
        dispatchPendingUserReminder();
    }

    /** Suppress speaker loopback only while a proactive response is playing. */
    public boolean shouldSuppressMicrophoneDuringProactivePlayback() {
        return proactiveResponseActive && !audioPlaybackIdle;
    }

    /** User speech defers delivery while Gemini processes it; the clock keeps running. */
    public void onMicrophoneActivity() {
        synchronized (awarenessLock) {
            if (modelTurnComplete && audioPlaybackIdle) {
                modelTurnComplete = false;
                proactiveCheckInFlight = false;
                proactiveResponseActive = false;
            }
        }
    }

    private boolean deliverUserReminder(String reminderMessage) {
        if (!ready || disconnecting) return false;
        synchronized (reminderLock) {
            if (!audioPlaybackIdle || !modelTurnComplete) {
                pendingReminderMessage = reminderMessage;
                Log.i(TAG, "USER_REMINDER_QUEUED_UNTIL_LIVE_AUDIO_IDLE");
                return true;
            }
        }
        return sendUserReminderNow(reminderMessage);
    }

    private boolean sendUserReminderNow(String reminderMessage) {
        if (!ready || disconnecting || !audioPlaybackIdle || !modelTurnComplete) return false;
        try {
            String prompt = "USER REMINDER — This is a reminder the user explicitly scheduled. Speak it naturally and briefly in the active mode and language. Do not mention internal tools or scheduling mechanics. Reminder: " + reminderMessage;
            JSONObject part = new JSONObject().put("text", prompt);
            JSONObject content = new JSONObject().put("role", "user").put("parts", new JSONArray().put(part));
            JSONObject clientContent = new JSONObject().put("turns", new JSONArray().put(content)).put("turnComplete", true);
            boolean sent = socket != null && socket.send(new JSONObject().put("clientContent", clientContent).toString());
            if (sent) {
                synchronized (awarenessLock) { modelTurnComplete = false; }
            }
            Log.i(TAG, "USER_REMINDER_DELIVERED=" + sent);
            return sent;
        } catch (Exception error) {
            Log.e(TAG, "USER_REMINDER_DELIVERY_FAILED", error);
            return false;
        }
    }

    private void dispatchPendingUserReminder() {
        if (!ready || disconnecting || !audioPlaybackIdle || !modelTurnComplete) return;
        String pending;
        synchronized (reminderLock) {
            pending = pendingReminderMessage;
            pendingReminderMessage = null;
        }
        if (pending == null) return;
        if (!sendUserReminderNow(pending)) {
            ReminderNotificationSystem.startVoice(appContext, System.currentTimeMillis(), pending);
        }
    }

    private void speakPendingReminderLocally() {
        String pending;
        synchronized (reminderLock) {
            pending = pendingReminderMessage;
            pendingReminderMessage = null;
        }
        if (pending != null) {
            ReminderNotificationSystem.startVoice(appContext, System.currentTimeMillis(), pending);
        }
    }

    private boolean runProactiveAwarenessCheck() {
        synchronized (awarenessLock) {
            if (!ready || disconnecting || !proactiveAwarenessEnabled ||
                    !modelTurnComplete || !audioPlaybackIdle ||
                    proactiveCheckInFlight || !liveAwarenessEngine.hasMessages()) return false;
            proactiveCheckInFlight = true;
            proactiveResponseActive = true;
            modelTurnComplete = false;
        }
        try {
            String recentContext = liveAwarenessEngine.buildContext();
            String prompt = "INTERNAL LIVE AWARENESS CHECK — this is not a user utterance and must never be mentioned. "
                + "Your task is to restart the conversation now. You MUST produce one short spoken response in Laiba's active mode, naturally continuing the latest user topic or asking one relevant follow-up question that invites the user to respond. Do not wait for a new user question and do not remain silent merely because the user is quiet. Never give a generic timer/check-in announcement or repeat prior content. Remain silent only if the context clearly shows goodbye/end-call or contains no usable conversation topic.\\n\\n"
                + recentContext;
            JSONObject part = new JSONObject().put("text", prompt);
            JSONObject content = new JSONObject();
            content.put("role", "user");
            content.put("parts", new JSONArray().put(part));
            JSONObject clientContent = new JSONObject();
            clientContent.put("turns", new JSONArray().put(content));
            clientContent.put("turnComplete", true);
            JSONObject outgoing = new JSONObject();
            outgoing.put("clientContent", clientContent);
            WebSocket current = socket;
            boolean sent = current != null && ready && !disconnecting && current.send(outgoing.toString());
            Log.i(TAG, "PROACTIVE_AWARENESS_SENT=" + sent + " intervalSeconds=" + awarenessScheduler.getIntervalSeconds());
            if (!sent) {
                synchronized (awarenessLock) {
                    proactiveCheckInFlight = false;
                    proactiveResponseActive = false;
                    modelTurnComplete = true;
                }
            }
            return sent;
        } catch (Exception error) {
            synchronized (awarenessLock) {
                proactiveCheckInFlight = false;
                proactiveResponseActive = false;
                modelTurnComplete = true;
            }
            Log.e(TAG, "Proactive awareness request failed", error);
            return false;
        }
    }

    private void schedulePendingModeSwitchLocked() {
        if (pendingModeSwitch == null || !audioPlaybackIdle ||
                modeSwitchTask != null || disconnecting) {
            return;
        }

        Runnable task = this::completePendingModeSwitch;
        modeSwitchTask = task;
        modeSwitchHandler.postDelayed(task, MODE_SWITCH_PAUSE_MS);
    }

    private void completePendingModeSwitch() {
        PendingModeSwitch pending;

        synchronized (modeSwitchLock) {
            if (pendingModeSwitch == null || !audioPlaybackIdle ||
                    disconnecting) {
                modeSwitchTask = null;
                return;
            }

            pending = pendingModeSwitch;
            pendingModeSwitch = null;
            modeSwitchTask = null;
        }

        JSONObject result = new JSONObject();

        try {
            boolean selected;

            if (pending.permanent) {
                selected = modeManager.selectPermanentMode(pending.mode);
            } else {
                selected = modeManager.selectMode(pending.mode);
            }

            if (!selected) {
                throw new IllegalStateException(
                    "Conversation mode selection failed"
                );
            }

            result.put("status", "ok");
            result.put("active_mode", modeManager.getActiveModeName());
            result.put("permanent", modeManager.isPermanentMode());
            result.put("mode_prompt", modeManager.getActivePrompt());
            result.put(
                "instruction",
                "The transition sentence has finished and the one-second pause is complete. The requested mode is now active. First, speak one brief, natural activation acknowledgement in the newly activated mode's own personality and style, clearly confirming that this mode is now active. Do not use the previous mode's style for this acknowledgement. Then continue using the supplied mode_prompt from this point onward. Never speak, quote, or summarize the prompt itself."
            );

            Log.i(
                TAG,
                "CONVERSATION_MODE_CHANGED="
                    + modeManager.getActiveModeName()
                    + " permanent="
                    + modeManager.isPermanentMode()
            );

        } catch (Exception error) {
            Log.e(TAG, "Delayed conversation mode switch failed", error);
            try {
                result.put("status", "error");
                result.put(
                    "message",
                    "Unable to change mode. Keep the previous mode active."
                );
            } catch (Exception ignored) {
            }
        }

        sendPersonalFunctionResponse(
            pending.callId,
            pending.functionName,
            result
        );
    }

    /**
     * Discards a pending mode transition when the voice session is stopped.
     */
    public void cancelPendingModeSwitch() {
        synchronized (modeSwitchLock) {
            if (modeSwitchTask != null) {
                modeSwitchHandler.removeCallbacks(modeSwitchTask);
                modeSwitchTask = null;
            }
            pendingModeSwitch = null;
            audioPlaybackIdle = true;
        }
    }

    private void sendFavoritesFunctionResponse(
            String callId,
            String functionName,
            JSONObject result) {
        try {
            JSONObject functionResponse = new JSONObject();
            functionResponse.put("id", callId);
            functionResponse.put("name", functionName);
            functionResponse.put("response", result);
            functionResponse.put("scheduling", "WHEN_IDLE");

            JSONArray responses = new JSONArray();
            responses.put(functionResponse);

            JSONObject toolResponse = new JSONObject();
            toolResponse.put("functionResponses", responses);

            JSONObject outgoing = new JSONObject();
            outgoing.put("toolResponse", toolResponse);

            WebSocket current = socket;
            if (current != null && ready && !disconnecting) {
                current.send(outgoing.toString());
            } else {
                Log.w(TAG, "Favorites response skipped: socket unavailable");
            }
        } catch (Exception error) {
            Log.e(TAG, "Favorites response failed", error);
        }
    }



    public void sendLocationUpdateResult(
            String callId, JSONObject result) {
        sendPersonalFunctionResponse(
            callId, "update_saved_device_location", result
        );
    }

    private void sendPersonalFunctionResponse(
            String callId,
            String functionName,
            JSONObject result) {
        try {
            JSONObject functionResponse = new JSONObject();
            functionResponse.put("id", callId);
            functionResponse.put("name", functionName);
            functionResponse.put("response", result);
            functionResponse.put("scheduling", "WHEN_IDLE");

            JSONArray responses = new JSONArray();
            responses.put(functionResponse);

            JSONObject toolResponse = new JSONObject();
            toolResponse.put("functionResponses", responses);

            JSONObject outgoing = new JSONObject();
            outgoing.put("toolResponse", toolResponse);

            WebSocket current = socket;
            if (current != null && ready && !disconnecting) {
                current.send(outgoing.toString());
            } else {
                Log.w(TAG, "Personal Folder response skipped: socket unavailable");
            }
        } catch (Exception error) {
            Log.e(TAG, "Personal Folder response failed", error);
        }
    }

    private void sendMemorySearchFunctionResponse(
            String callId, JSONObject result) {
        try {
            JSONObject functionResponse = new JSONObject();
            functionResponse.put("id", callId);
            functionResponse.put("name", "search_daily_memory");
            functionResponse.put("response", result);
            functionResponse.put("scheduling", "WHEN_IDLE");

            JSONArray responses = new JSONArray();
            responses.put(functionResponse);

            JSONObject toolResponse = new JSONObject();
            toolResponse.put("functionResponses", responses);

            JSONObject outgoing = new JSONObject();
            outgoing.put("toolResponse", toolResponse);

            WebSocket current = socket;
            if (current != null && ready && !disconnecting) {
                current.send(outgoing.toString());
            } else {
                Log.w(TAG, "Memory search response skipped: socket not ready");
            }
        } catch (Exception error) {
            Log.e(TAG, "Unable to send memory search response", error);
        }
    }

    private void sendWebSearchFunctionResponse(
            String callId, JSONObject result) {
        try {
            JSONObject functionResponse = new JSONObject();
            functionResponse.put("id", callId);
            functionResponse.put("name", "web_search");
            functionResponse.put("response", result);
            functionResponse.put("scheduling", "WHEN_IDLE");

            JSONArray responses = new JSONArray();
            responses.put(functionResponse);

            JSONObject toolResponse = new JSONObject();
            toolResponse.put("functionResponses", responses);

            JSONObject outgoing = new JSONObject();
            outgoing.put("toolResponse", toolResponse);

            WebSocket current = socket;
            if (current != null && ready && !disconnecting) {
                boolean sent = current.send(outgoing.toString());
                Log.i(TAG, "WEB_SEARCH_RESPONSE_SENT=" + sent);
            } else {
                Log.w(TAG, "Web search response skipped: socket not ready");
            }
        } catch (Exception error) {
            Log.e(TAG, "Unable to send web search response", error);
        }
    }


    public boolean sendAudio(byte[] pcmData) {
        WebSocket current = socket;

        if (!ready || current == null ||
                pcmData == null || pcmData.length == 0) {
            return false;
        }

        try {
            JSONObject audio = new JSONObject();
            audio.put("mimeType", "audio/pcm;rate=16000");
            audio.put(
                "data",
                Base64.encodeToString(pcmData, Base64.NO_WRAP)
            );

            JSONObject realtimeInput = new JSONObject();
            realtimeInput.put("audio", audio);

            JSONObject message = new JSONObject();
            message.put("realtimeInput", realtimeInput);

            return current.send(message.toString());

        } catch (Exception error) {
            listener.onError(
                "Audio transmission failed: " +
                safeMessage(error)
            );
            return false;
        }
    }

    public synchronized void disconnect() {
        if (disconnecting) return;

        disconnecting = true;
        ready = false;
        
        cancelPendingModeSwitch();
        speakPendingReminderLocally();
        userReminderScheduler.stop();

        // Save both pending transcripts before closing the connection.
        flushPendingTranscriptions();

        WebSocket current = socket;

        if (current != null) {
            try {
                JSONObject input = new JSONObject();
                input.put("audioStreamEnd", true);

                JSONObject message = new JSONObject();
                message.put("realtimeInput", input);

                current.send(message.toString());
                current.close(1000, "Listening stopped");

            } catch (Exception ignored) {
                current.cancel();
            }
        } else {
            cleanup();
        }
    }

    private synchronized void cleanup() {
        ready = false;
        speakPendingReminderLocally();
        userReminderScheduler.stop();

        cancelPendingModeSwitch();

        Runnable timeoutTask = setupTimeoutTask;
        if (timeoutTask != null) {
            setupHandler.removeCallbacks(timeoutTask);
            setupTimeoutTask = null;
        }

        socket = null;

        if (client != null) {
            client.dispatcher().cancelAll();
            client.connectionPool().evictAll();
            client = null;
        }
    }

    private static String describeWebSocketFailure(
            Throwable error, Response response) {

        String message = safeMessage(error);

        if (response == null) {
            return message;
        }

        String body = "";
        try {
            if (response.body() != null) {
                body = response.body().string();
            }
        } catch (Exception ignored) {
        }

        String detail = "";
        try {
            JSONObject json = new JSONObject(body);
            JSONObject apiError = json.optJSONObject("error");
            if (apiError != null) {
                detail = apiError.optString("message", "");
            }
        } catch (Exception ignored) {
        }

        if (detail.trim().isEmpty()) {
            detail = body.trim();
        }

        if (detail.length() > 350) {
            detail = detail.substring(0, 350);
        }

        if (detail.isEmpty()) {
            detail = message;
        }

        return "HTTP " + response.code() + ": " + detail;
    }

    private static String safeMessage(Throwable error) {
        if (error == null || error.getMessage() == null) {
            return "Unknown error";
        }

        return error.getMessage();
    }

    public boolean isReady() {
        return ready;
    }
}
