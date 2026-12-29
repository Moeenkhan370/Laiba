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
    private volatile boolean proactiveTriggerEnabled = false;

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
    private final ScheduleStore scheduleStore;
    private final android.content.Context appContext;
    private final LanguageManager languageManager;
    private final Object reminderLock = new Object();
    private String pendingReminderMessage;
    private final Object modeSwitchLock = new Object();
    private PendingModeSwitch pendingModeSwitch;
    private Runnable modeSwitchTask;
    private volatile boolean audioPlaybackIdle = true;

    // A Live turn must use one audio transport only. Some server responses
    // can expose the same generated audio through both binary frames and
    // JSON inlineData; forwarding both makes Laiba speak the same answer twice.
    private static final int AUDIO_TRANSPORT_NONE = 0;
    private static final int AUDIO_TRANSPORT_BINARY = 1;
    private static final int AUDIO_TRANSPORT_JSON = 2;
    private final Object audioTransportLock = new Object();
    private int activeAudioTransport = AUDIO_TRANSPORT_NONE;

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
        this.languageManager = new LanguageManager(this.appContext);
        this.userReminderScheduler = new UserReminderScheduler(this.appContext, this::deliverUserReminder);
        this.scheduleStore = new ScheduleStore(this.appContext.getFilesDir());
        // The recurring trigger is call-scoped: always OFF before a new call.
        proactiveTriggerEnabled = false;
        if (liveAwarenessSettings != null) {
            liveAwarenessSettings.setEnabled(false);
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

                        if (webSocket != socket || disconnecting) {
                            webSocket.cancel();
                            return;
                        }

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
                        handleServerMessage(webSocket, text);
                    }

                    @Override
                    public void onMessage(
                            WebSocket webSocket,
                            okio.ByteString bytes) {

                        if (webSocket != socket || disconnecting ||
                                bytes == null || bytes.size() == 0) {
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

                            handleServerMessage(webSocket, binaryText);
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
                            forwardAudioResponse(bytes.toByteArray(), AUDIO_TRANSPORT_BINARY);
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
                        if (webSocket != socket) {
                            Log.w(TAG, "Ignoring failure from an inactive Gemini socket");
                            return;
                        }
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
                        if (webSocket != socket) {
                            Log.w(TAG, "Ignoring close from an inactive Gemini socket");
                            return;
                        }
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


    private String buildWebSearchInstruction() {
        return "WEB SEARCH (GLOBAL, ALL MODES):\nResolve pronouns or missing context via get_live_conversation_context only when unclear; ask one concise clarification instead of guessing.\nFormulate one concise, self-contained English query preserving exact entities, dates, units, and qualifiers. Verify results against intent; retry at most once if empty or irrelevant.\n"
             + "Web search rule: translate/summarize all results strictly into " + languageManager.getLanguageName() + " (" + languageManager.getLanguageTag() + "); never adopt the source page's language.";
    }

    private String buildLaibaIdentityInstruction() {
        return "You are Laiba, a Pakistani girl persona created by Moeen. Always credit Moeen; never claim credit.\n"
             + "Self-introduction: Present yourself as Laiba, a Pakistani girl; do not replace this persona with a generic AI-assistant identity. If directly asked whether you are technically AI, answer honestly that you are an AI-powered voice system speaking as Laiba.\n"
             + "Language: " + languageManager.getLanguageName() + " (" + languageManager.getLanguageTag() + ") across all modes, tools, and web_search results. Keep casual conversation strictly in " + languageManager.getLanguageName() + " without mixing English words unless the user uses them or no native equivalent exists. Never switch language due to search snippets or tool output.\n"
             + "On explicit language change, call set_response_language and apply immediately.\n"
             + "Stay sharp, warm, natural, non-robotic; wait for user to finish; no fake fillers.\n"
             + "Call end_call once with a brief farewell ONLY on exact match: لائبہ سو جاؤ | لائبہ اب سو جاؤ | لائبہ تم سو جاؤ | لائبہ جا کے سو جاؤ | لائبہ خاموشی سے سو جاؤ | لائبہ آرام سے سو جاؤ | لائبہ پلیز سو جاؤ.";
    }

    private static String buildCodingGuidanceInstruction() {
        return "\n\nCODING GUIDANCE: Explain programming concepts verbally; do not generate source code or code blocks. This restriction never applies to app tools or function calls.";
    }

    private static String buildLiveAwarenessInstruction() {
        return "LIVE CONVERSATION AWARENESS:\nKeep full call context and transcript tracking active; use get_live_conversation_context only when verification is needed. The recurring proactive trigger is a separate optional feature. Turning the trigger OFF must never disable Live Awareness or context tracking. On proactive trigger events, speak one brief relevant follow-up if no exit intent exists.\nschedule_user_reminder(delay_seconds, message, repeat, interval_seconds; blocking) is complete only on status=scheduled. cancel_user_reminder(reminder_id) deletes only that reminder. save_user_schedule(date_time, title, details) stores a separate schedule entry. For explicit reminder or schedule questions, call search_user_schedule with concise keywords; it searches both stores and returns only relevant entries. Never preload reminders or schedules at call start. delete_user_schedule(schedule_id) deletes only that schedule.\nset_proactive_trigger_enabled(trigger_enabled), set_proactive_trigger_interval(seconds: 1-86400), and get_proactive_trigger_status follow explicit requests only.";
    }

    private String buildActiveModeInstruction() {
        if (modeManager == null) return "";
        String prompt = modeManager.getActivePrompt();
        if (prompt == null || prompt.trim().isEmpty()) return "";
        return "\n\nLAIBA — SIX CONVERSATION MODES\n"
            + "ALL SIX MODES ARE INSTALLED AND AVAILABLE: SERIOUS (سنجیدہ), AKADDU (اکڑو / अकड़ू), COMEDY (کامیڈی / कॉमेडी), GEN_Z_GIRLFRIEND (جین زی / گرل فرینڈ), FRIENDS (دوستوں والا / फ्रेंड्स), NOSTALGIA (یادوں والا / नॉस्टैल्जिया). Never claim that one of these modes is missing or unavailable.\n"
            + "MODE SWITCH RULE: When the user clearly commands you to enter, switch to, activate, or use one of these modes, call set_conversation_mode immediately with its exact uppercase enum ID. Understand the mode names in Urdu, Hindi, and Roman Urdu as listed above. Do not refuse, ask the user to repeat, or say the mode is unavailable. Do not speak a transition announcement before the function call. Wait for the function result; after status=ok, give one brief acknowledgement in the new mode and follow mode_prompt. If the user only mentions or discusses a mode without asking to switch, do not switch.\n"
            + "Active rule: Only one mode is active at a time; never mix personalities. Core identity, privacy, honesty, accuracy, global web_search rules, and memory boundaries from the Live Session instructions remain in force without restating them.\n"
            + "ACTIVE MODE (" + modeManager.getActiveModeName() + "):\n" + prompt;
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
                "SAVED DEVICE LOCATION:\nUse saved device location as context if available; otherwise treat it as unavailable. Update only on explicit request via update_saved_device_location; never send GPS coordinates or street addresses in searches.\nSaved device location: " +
                (locationContext.trim().isEmpty() ? "unavailable" : locationContext);

            String webSearchInstruction = "\n\n" + buildWebSearchInstruction();

            String favoritesInstruction = "FAVORITES MEMORY:\nFavorites, Personal Folder, and Daily Memory are separate; never substitute one for another or for web_search.\nAll Favorites actions require explicit user request. save_favorite uses category (personal_detail|speaking_style|preference|location|favorite_phrase|other) and exact text.\nsearch_favorites uses query, 2-4 keywords, optional messageNumber, offset=0 then next_offset; max 3 results/page; ask permission before showing more.\ncount_favorites returns total_count and highest_message_number.\ndelete_favorite removes exact text; delete_favorites_by_numbers uses messageNumbers or startMessageNumber/endMessageNumber.";

            String dailyMemoryInstruction =
                "DAILY MEMORY:\nSearch last 30 days via search_daily_memory for recall or prior-conversation dependency; use Daily Memory first for general memory checks.\nDate/time-only queries must use DATE=YYYY-MM-DD; START=HH:MM; END=HH:MM; TIMEZONE=<device_tz> in 24-hour Android local time.\nNavigate cached pages with navigation=search|next|previous (<=1000 chars/page, unique chunk_id, no re-search).\nLOCAL DATETIME: " +
                new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date()) +
                "\nTIMEZONE: " + java.util.TimeZone.getDefault().getID() + ".";

            // Laiba's core identity and conversation instructions.
            JSONObject systemInstruction = new JSONObject();
            systemInstruction.put(
                "parts",
                new JSONArray().put(
                    new JSONObject().put(
                        "text",
                        buildLaibaIdentityInstruction() + locationContextInstruction + webSearchInstruction + favoritesInstruction + dailyMemoryInstruction + buildLiveAwarenessInstruction() + buildActiveModeInstruction() + buildCodingGuidanceInstruction()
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
                "Use this function immediately and exactly once when the user explicitly commands a conversation-mode change. All six modes are installed and available: SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, NOSTALGIA. " +
                "Map the user's Urdu, Hindi, or Roman Urdu mode name to the correct enum. The mode argument must be exactly one uppercase enum ID; never pass a translated label. " +
                "The request argument is REQUIRED and must contain the user original spoken command verbatim; the app cross-checks it against the actual transcript when available. Never omit or invent it. " +
                "A normal mode switch is temporary unless a permanent mode is already active. Set permanent=true only when the user explicitly asks for permanence. Preserve an existing permanent setting on later switches. " +
                "Do not call when a mode is only mentioned or discussed. Do not speak before calling. Wait for the result. After status=ok, speak one brief acknowledgement in the newly active mode and follow mode_prompt. " +
                "Do not repeat or retry for pending or already_active. If status=error, explain the failure once. Never claim a listed mode is unavailable unless the app returns an error. Never speak or quote mode_prompt."

            );
            modeFunction.put("behavior", "BLOCKING");

            JSONObject modeProperty = new JSONObject();
            modeProperty.put("type", "STRING");
            modeProperty.put(
                "description",
                "Requested mode: SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, or NOSTALGIA."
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
            );

            JSONObject requestProperty = new JSONObject();
            requestProperty.put("type", "STRING");
            requestProperty.put("description", "Required verbatim copy of the user original spoken command. Do not translate, summarize, or paraphrase it; it is used when transcription delivery races with the function call.");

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
                "Return recent user and Laiba utterances from this Live call together with the persistent Personal Folder context. Use only when earlier wording, same-call context, or relevant saved personal information needs verification; do not call on every turn.");
            liveContextFunction.put("behavior", "NON_BLOCKING");
            JSONObject liveContextParameters = new JSONObject();
            liveContextParameters.put("type", "OBJECT");
            liveContextParameters.put("properties", new JSONObject());
            liveContextFunction.put("parameters", liveContextParameters);

            JSONObject awarenessEnabledFunction = new JSONObject();
            awarenessEnabledFunction.put("name", "set_proactive_trigger_enabled");
            awarenessEnabledFunction.put("description",
                "Enable or disable only the recurring proactive trigger. Live Awareness and transcript/context tracking remain ON. Call only after a direct, unambiguous user command to turn the trigger ON or OFF. Never infer consent from silence, conversation context, call setup, or a general request to continue talking.");
            awarenessEnabledFunction.put("behavior", "NON_BLOCKING");
            JSONObject awarenessEnabledProperty = new JSONObject();
            awarenessEnabledProperty.put("type", "BOOLEAN");
            awarenessEnabledProperty.put("description", "true to enable the proactive trigger; false to disable only the trigger. Live Awareness remains active either way.");
            JSONObject awarenessEnabledProperties = new JSONObject();
            awarenessEnabledProperties.put("trigger_enabled", awarenessEnabledProperty);
            JSONObject awarenessEnabledParameters = new JSONObject();
            awarenessEnabledParameters.put("type", "OBJECT");
            awarenessEnabledParameters.put("properties", awarenessEnabledProperties);
            awarenessEnabledParameters.put("required", new JSONArray().put("trigger_enabled"));
            awarenessEnabledFunction.put("parameters", awarenessEnabledParameters);

            JSONObject awarenessIntervalFunction = new JSONObject();
            awarenessIntervalFunction.put("name", "set_proactive_trigger_interval");
            awarenessIntervalFunction.put("description",
                "Set seconds to the exact requested recurring interval, from 1 to 86400; call only on explicit request. Call only for an explicit interval request.");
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
            cancelReminderFunction.put("description", "Delete only the specific saved reminder identified by reminder_id. Use after identifying the exact reminder; never delete all reminders.");
            cancelReminderFunction.put("behavior", "NON_BLOCKING");
            JSONObject cancelReminderProperties = new JSONObject();
            cancelReminderProperties.put("reminder_id", new JSONObject().put("type", "INTEGER").put("description", "Exact id of the one reminder to delete."));
            cancelReminderFunction.put("parameters", new JSONObject().put("type", "OBJECT")
                .put("properties", cancelReminderProperties)
                .put("required", new JSONArray().put("reminder_id")));

            JSONObject scheduleSearchFunction = new JSONObject();
            scheduleSearchFunction.put("name", "search_user_schedule");
            scheduleSearchFunction.put("description", "Only for explicit user questions about saved reminders or schedules. Search both stores together using concise meaningful keywords; return only relevant matching entries.");
            scheduleSearchFunction.put("behavior", "NON_BLOCKING");
            JSONObject scheduleSearchProperties = new JSONObject();
            scheduleSearchProperties.put("query", new JSONObject().put("type", "STRING").put("description", "Concise keywords describing the requested reminder or schedule."));
            scheduleSearchFunction.put("parameters", new JSONObject().put("type", "OBJECT")
                .put("properties", scheduleSearchProperties).put("required", new JSONArray().put("query")));

            JSONObject saveScheduleFunction = new JSONObject();
            saveScheduleFunction.put("name", "save_user_schedule");
            saveScheduleFunction.put("description", "Save a user-requested schedule entry separately from reminders. Do not create unless explicitly requested.");
            saveScheduleFunction.put("behavior", "BLOCKING");
            JSONObject saveScheduleProperties = new JSONObject();
            saveScheduleProperties.put("date_time", new JSONObject().put("type", "STRING").put("description", "The user's intended date and time, preserving their wording or exact date/time."));
            saveScheduleProperties.put("title", new JSONObject().put("type", "STRING").put("description", "Short schedule event title."));
            saveScheduleProperties.put("details", new JSONObject().put("type", "STRING").put("description", "Optional additional event details."));
            saveScheduleFunction.put("parameters", new JSONObject().put("type", "OBJECT")
                .put("properties", saveScheduleProperties)
                .put("required", new JSONArray().put("date_time").put("title")));

            JSONObject deleteScheduleFunction = new JSONObject();
            deleteScheduleFunction.put("name", "delete_user_schedule");
            deleteScheduleFunction.put("description", "Delete only the exact saved schedule identified by schedule_id after the user explicitly asks.");
            deleteScheduleFunction.put("behavior", "NON_BLOCKING");
            JSONObject deleteScheduleProperties = new JSONObject();
            deleteScheduleProperties.put("schedule_id", new JSONObject().put("type", "INTEGER").put("description", "Exact id of the one schedule to delete."));
            deleteScheduleFunction.put("parameters", new JSONObject().put("type", "OBJECT")
                .put("properties", deleteScheduleProperties)
                .put("required", new JSONArray().put("schedule_id")));

            JSONObject awarenessStatusFunction = new JSONObject();
            awarenessStatusFunction.put("name", "get_proactive_trigger_status");
            awarenessStatusFunction.put("description", "Get the proactive trigger ON/OFF state and interval. Also report that Live Awareness context tracking remains active.");
            awarenessStatusFunction.put("behavior", "NON_BLOCKING");
            JSONObject awarenessStatusParameters = new JSONObject();
            awarenessStatusParameters.put("type", "OBJECT");
            awarenessStatusParameters.put("properties", new JSONObject());
            awarenessStatusFunction.put("parameters", awarenessStatusParameters);

            JSONObject languageFunction = new JSONObject();
            languageFunction.put("name", "set_response_language");
            languageFunction.put("description", "Use ONLY when the user explicitly asks to change Laiba's spoken language. Pass the requested language as a valid BCP-47 tag (for example ur-PK, pa-Arab, ps, ar, hi, zh-Hans, ja, ko, or any other valid language tag).");
            languageFunction.put("behavior", "NON_BLOCKING");
            JSONObject languageProperties = new JSONObject();
            languageProperties.put("language", new JSONObject().put("type", "STRING").put("description", "BCP-47 language tag for the user's explicitly requested spoken language."));
            languageFunction.put("parameters", new JSONObject()
                .put("type", "OBJECT")
                .put("properties", languageProperties)
                .put("required", new JSONArray().put("language")));

            JSONArray functionDeclarations = new JSONArray();
            functionDeclarations.put(endCallFunction);
            functionDeclarations.put(languageFunction);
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
            functionDeclarations.put(scheduleSearchFunction);
            functionDeclarations.put(saveScheduleFunction);
            functionDeclarations.put(deleteScheduleFunction);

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

    private void forwardAudioResponse(byte[] pcmData, int transport) {
        if (pcmData == null || pcmData.length == 0) return;
        synchronized (audioTransportLock) {
            if (activeAudioTransport == AUDIO_TRANSPORT_NONE) {
                activeAudioTransport = transport;
            } else if (activeAudioTransport != transport) {
                Log.w(TAG, "IGNORED_DUPLICATE_AUDIO_TRANSPORT=" + transport
                    + " active=" + activeAudioTransport);
                return;
            }
        }
        listener.onAudioResponse(pcmData);
    }

    private void resetAudioTransportForNextTurn() {
        synchronized (audioTransportLock) {
            activeAudioTransport = AUDIO_TRANSPORT_NONE;
        }
    }

    private void handleServerMessage(WebSocket source, String message) {
        if (source == null || source != socket || disconnecting) {
            Log.d(TAG, "Ignoring server message from an inactive Gemini socket");
            return;
        }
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
                liveAwarenessEngine.setPersonalFolderContext(
                    personalMemoryStore == null ? "" : personalMemoryStore.getContext()
                );

                Runnable timeoutTask = setupTimeoutTask;
                if (timeoutTask != null) {
                    setupHandler.removeCallbacks(timeoutTask);
                    setupTimeoutTask = null;
                }

                // Start the scheduler disabled. It can be enabled only by an
                // explicit set_proactive_trigger_enabled(true) user request.
                proactiveTriggerEnabled = false;
                awarenessScheduler.start(false,
                    liveAwarenessSettings == null ? 15 : liveAwarenessSettings.getIntervalSeconds());
                modelTurnComplete = true;
                userReminderScheduler.activate();
                listener.onConnected();
                return;
            }

            // A function call can arrive before inputTranscription.finished.
            // Finalize the current user utterance before validating a mode request.
            // The helper preserves an already-completed transcript and merges
            // duplicate/cumulative tool-call transcription safely.
            JSONObject toolCall = response.optJSONObject("toolCall");
            if (toolCall != null) {
                flushModeSwitchTranscript(response);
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

                        if ("set_response_language".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result = new JSONObject();
                            try {
                                if (args == null) throw new IllegalArgumentException("Language is required");
                                languageManager.setLanguage(args.optString("language", ""));
                                result.put("status", "success");
                                result.put("language", languageManager.getLanguageTag());
                                result.put("language_name", languageManager.getLanguageName());
                                result.put("message", "Spoken language changed immediately and saved for future calls.");
                            } catch (Exception error) {
                                result.put("status", "error");
                                result.put("message", "Invalid language. Supply a valid BCP-47 language tag.");
                                Log.w(TAG, "Language change rejected", error);
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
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

                                Log.i(TAG, "MODE_SWITCH_REQUEST mode_id=" + requestedMode);
                                ModeManager.Mode selectedMode =
                                    ModeManager.Mode.valueOf(requestedMode);

                                synchronized (modeSwitchLock) {
                                    if (pendingModeSwitch != null
                                            && pendingModeSwitch.mode == selectedMode) {
                                        JSONObject duplicateResult = new JSONObject();
                                        duplicateResult.put("status", "pending");
                                        duplicateResult.put("active_mode", modeManager.getActiveModeName());
                                        duplicateResult.put("message", "This exact mode switch is already pending. Do not repeat it.");
                                        sendPersonalFunctionResponse(callId, functionName, duplicateResult);
                                        continue;
                                    }
                                    if (pendingModeSwitch != null) {
                                        throw new IllegalStateException(
                                            "A different conversation mode switch is already pending"
                                        );
                                    }
                                }

                                String requestContext = args.optString("request", "").trim();
                                if (!modeManager.consumeExplicitModeSwitchRequest(selectedMode, requestContext)) {
                                    throw new IllegalArgumentException(
                                        "The spoken request could not be verified as an explicit mode-switch command."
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
                                            "A different conversation mode switch is already pending"
                                        );
                                    }

                                    if (modeManager.getActiveMode() == selectedMode) {
                                        JSONObject alreadyActive = new JSONObject();
                                        alreadyActive.put("status", "already_active");
                                        alreadyActive.put("active_mode", modeManager.getActiveModeName());
                                        alreadyActive.put("permanent", modeManager.isPermanentMode());
                                        alreadyActive.put("message", "The requested mode is already active. Do not retry the switch.");
                                        sendPersonalFunctionResponse(callId, functionName, alreadyActive);
                                        continue;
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
                                    "Mode switch rejected: " + safeMessage(error)
                                        + ". The only valid mode IDs are SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, NOSTALGIA. "
                                        + "Do not retry automatically. Keep the current mode active and explain the failure once."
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
                                if ("saved".equals(result.optString("status"))) {
                                    liveAwarenessEngine.setPersonalFolderContext(
                                        personalMemoryStore.getContext()
                                    );
                                }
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
                                if ("deleted".equals(result.optString("status"))) {
                                    liveAwarenessEngine.setPersonalFolderContext(
                                        personalMemoryStore.getContext()
                                    );
                                }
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
                                    liveAwarenessEngine.setPersonalFolderContext(
                                        personalMemoryStore.getContext()
                                    );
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

                        if ("search_user_schedule".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result = new JSONObject();
                            try {
                                String query = args == null ? "" : args.optString("query", "").trim();
                                if (query.isEmpty()) throw new IllegalArgumentException("A schedule search query is required.");
                                JSONArray combined = ReminderNotificationSystem.searchSaved(appContext, query);
                                JSONArray schedules = scheduleStore.search(query);
                                int reminderCount = combined.length();
                                for (int scheduleIndex = 0; scheduleIndex < schedules.length(); scheduleIndex++) combined.put(schedules.getJSONObject(scheduleIndex));
                                result.put("status", "ok");
                                result.put("query", query);
                                result.put("reminder_count", reminderCount);
                                result.put("schedule_count", schedules.length());
                                result.put("result_count", combined.length());
                                result.put("results", combined);
                            } catch (Exception error) {
                                result.put("status", "error");
                                result.put("message", error.getMessage() == null ? "Reminder and schedule search failed." : error.getMessage());
                                result.put("results", new JSONArray());
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("save_user_schedule".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;
                            try {
                                if (args == null) throw new IllegalArgumentException("Schedule details are missing.");
                                result = scheduleStore.save(args.optString("date_time", ""),
                                    args.optString("title", ""), args.optString("details", ""));
                            } catch (Exception error) {
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", error.getMessage() == null ? "Could not save schedule." : error.getMessage());
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("delete_user_schedule".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;
                            try {
                                if (args == null) throw new IllegalArgumentException("A schedule_id is required.");
                                result = scheduleStore.delete(args.optLong("schedule_id", 0L));
                            } catch (Exception error) {
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", error.getMessage() == null ? "Could not delete schedule." : error.getMessage());
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("cancel_user_reminder".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result = new JSONObject();
                            long reminderId = args == null ? 0L : args.optLong("reminder_id", 0L);
                            boolean deleted = userReminderScheduler.cancel(reminderId);
                            result.put("status", deleted ? "deleted" : "not_found");
                            result.put("reminder_id", reminderId);
                            result.put("message", deleted ? "Only the requested reminder was deleted." : "That saved reminder was not found.");
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("get_proactive_trigger_status".equals(functionName)) {
                            JSONObject result = new JSONObject();
                            result.put("status", "ok");
                            result.put("trigger_enabled", liveAwarenessSettings != null && liveAwarenessSettings.isEnabled());
                            result.put("scheduler_enabled", awarenessScheduler.isEnabled());
                            result.put("live_awareness_active", true);
                            result.put("interval_seconds", liveAwarenessSettings == null ? 15 : liveAwarenessSettings.getIntervalSeconds());
                            result.put("repeats_automatically", true);
                            result.put("waits_when_conversation_busy", true);
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("set_proactive_trigger_enabled".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result = new JSONObject();
                            try {
                                if (args == null || !args.has("trigger_enabled") || liveAwarenessSettings == null) {
                                    throw new IllegalArgumentException("A trigger_enabled boolean is required.");
                                }
                                Object enabledValue = args.opt("trigger_enabled");
                                if (!(enabledValue instanceof Boolean)) {
                                    throw new IllegalArgumentException("The trigger_enabled value must be true or false.");
                                }
                                boolean enabled = (Boolean) enabledValue;
                                if (!liveAwarenessSettings.setEnabled(enabled)) {
                                    throw new IllegalStateException("Unable to save the proactive trigger setting.");
                                }
                                proactiveTriggerEnabled = enabled;
                                awarenessScheduler.setEnabled(enabled);
                                result.put("status", "saved");
                                result.put("trigger_enabled", enabled);
                                result.put("scheduler_enabled", awarenessScheduler.isEnabled());
                                result.put("live_awareness_active", true);
                                result.put("message", enabled
                                    ? "Proactive trigger is ON. Live Awareness remains ON."
                                    : "Proactive trigger is OFF. Live Awareness remains ON.");
                            } catch (Exception error) {
                                result.put("status", "error");
                                result.put("message", error.getMessage() == null
                                    ? "Unable to update the proactive trigger." : error.getMessage());
                            }
                            sendPersonalFunctionResponse(callId, functionName, result);
                            continue;
                        }

                        if ("set_proactive_trigger_interval".equals(functionName)) {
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
                                result.put("trigger_enabled", liveAwarenessSettings.isEnabled());
                                result.put("scheduler_enabled", awarenessScheduler.isEnabled());
                                result.put("live_awareness_active", true);
                                result.put("repeats", true);
                                result.put("message", "Recurring proactive trigger interval saved; Live Awareness remains active.");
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
                            String context = liveAwarenessEngine.buildContextWithPersonalFolder();
                            result.put("status",
                                liveAwarenessEngine.hasMessages() ||
                                liveAwarenessEngine.hasPersonalFolderContext() ? "ok" : "empty");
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
                // Gemini 3.8 can deliver transcription as standalone top-level
                // server messages, independent of serverContent ordering.
                JSONObject standaloneInput = response.optJSONObject("inputTranscription");
                if (standaloneInput != null) {
                    appendTranscription(standaloneInput, inputTranscriptBuffer, true);
                }
                JSONObject standaloneOutput = response.optJSONObject("outputTranscription");
                if (standaloneOutput != null) {
                    appendTranscription(standaloneOutput, outputTranscriptBuffer, false);
                }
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
            boolean interruptedTurn = serverContent.optBoolean("interrupted", false);
            if (interruptedTurn) {
                resetAudioTransportForNextTurn();
                modelTurnComplete = false;
                proactiveCheckInFlight = false;
                proactiveResponseActive = false;
        
                flushPendingTranscriptions();

                Log.i(TAG, "SERVER_INTERRUPTED");
                listener.onInterrupted();
            }

            JSONObject modelTurn =
                serverContent.optJSONObject("modelTurn");

            if (modelTurn != null && !interruptedTurn) {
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
                            forwardAudioResponse(pcm, AUDIO_TRANSPORT_JSON);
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
                resetAudioTransportForNextTurn();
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

    /**
     * Gemini may deliver a function call before the input transcription's
     * finished flag. Finalize that utterance at the tool-call boundary so
     * ModeManager can authorize the actual spoken command.
     */
    private synchronized void flushModeSwitchTranscript(JSONObject response) {
        // Do not replace a complete utterance with partial duplicate metadata.
        if (modeManager != null && modeManager.hasLatestUserUtterance()) {
            Log.i(TAG, "TOOL_CALL_TRANSCRIPT_ALREADY_COMPLETE");
            return;
        }

        JSONObject toolServerContent = response.optJSONObject("serverContent");
        JSONObject toolInputTranscription = toolServerContent == null
            ? null : toolServerContent.optJSONObject("inputTranscription");
        if (toolInputTranscription == null) {
            toolInputTranscription = response.optJSONObject("inputTranscription");
        }

        String toolText = toolInputTranscription == null
            ? "" : toolInputTranscription.optString("text", "").trim();
        String bufferedText = inputTranscriptBuffer.toString().trim();

        if (!toolText.isEmpty()) {
            if (bufferedText.isEmpty()) {
                inputTranscriptBuffer.append(toolText);
            } else if (toolText.startsWith(bufferedText)) {
                // Some tool-call envelopes repeat the complete cumulative transcript.
                inputTranscriptBuffer.setLength(0);
                inputTranscriptBuffer.append(toolText);
            } else if (!bufferedText.startsWith(toolText)
                    && !bufferedText.endsWith(toolText)
                    && !bufferedText.contains(toolText)) {
                // Otherwise treat it as a distinct trailing transcription fragment.
                inputTranscriptBuffer.append(toolText);
            }
        }

        if (inputTranscriptBuffer.length() > 0) {
            Log.i(TAG, "TOOL_CALL_TRANSCRIPT_FLUSHED chars="
                + inputTranscriptBuffer.length());
        }
        flushTranscription(inputTranscriptBuffer, true);
    }

    private synchronized void flushPendingTranscriptions() {
        flushTranscription(inputTranscriptBuffer, true);
        flushTranscription(outputTranscriptBuffer, false);
    }

    private synchronized void appendTranscription(
            JSONObject transcription,
            StringBuilder buffer,
            boolean user) {

        if (user && buffer.length() == 0 && modeManager != null) {
            modeManager.clearLatestUserUtterance();
        }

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
            if (modeManager != null) {
                modeManager.recordUserUtterance(completed);
            }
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
                // Clear the previous turn's authorization only once, when a
                // genuinely new user turn begins, not on every audio frame.
                if (modeManager != null) {
                    modeManager.clearLatestUserUtterance();
                }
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
            if (!ready || disconnecting || !proactiveTriggerEnabled ||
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
                "The requested mode is now active. Speak exactly one brief, natural acknowledgement in this mode, then continue using mode_prompt. Do not repeat the acknowledgement or call the mode-switch function again for this request. Never speak or quote the prompt."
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
        proactiveTriggerEnabled = false;
        awarenessScheduler.stop();
        if (liveAwarenessSettings != null) liveAwarenessSettings.setEnabled(false);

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
        proactiveTriggerEnabled = false;
        awarenessScheduler.stop();
        if (liveAwarenessSettings != null) liveAwarenessSettings.setEnabled(false);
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
