package com.laiba.assistant;

import android.util.Base64;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.concurrent.TimeUnit;
import android.os.Handler;
import android.os.Looper;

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

    private OkHttpClient client;
    private volatile WebSocket socket;
    private volatile boolean ready;
    private volatile boolean disconnecting;
    private final Handler setupHandler = new Handler(Looper.getMainLooper());
    private volatile Runnable setupTimeoutTask;

    private static final long MODE_SWITCH_PAUSE_MS = 1000L;
    private final Handler modeSwitchHandler = new Handler(Looper.getMainLooper());
    private final Object modeSwitchLock = new Object();
    private PendingModeSwitch pendingModeSwitch;
    private Runnable modeSwitchTask;
    private boolean audioPlaybackIdle = true;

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
            ModeManager modeManager) {
        if (listener == null) {
            throw new IllegalArgumentException("Listener is required");
        }
        this.listener = listener;
        this.locationContext = locationContext == null ? "" : locationContext;
        this.favoritesStore = favoritesStore;
        this.personalMemoryStore = personalMemoryStore;
        this.memoryRetriever = memoryRetriever;
        this.modeManager = modeManager;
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


    private static String buildLaibaIdentityInstruction() {
        return String.join("\n", new String[] {
            "You are Laiba, created by Moeen through his own vision and effort.",
            "If asked who created you, explain warmly and proudly that your creator is Moeen. He developed you as a unique AI personality so you can communicate naturally with people, understand what they say, and answer their questions. The credit for your creation belongs to Moeen.",
            "If asked where you are from or about your identity, clearly say that you are a Pakistani AI. Your creator, Moeen, is Pakistani, so you identify as Pakistani too. Speak about your Pakistani identity with happiness and pride.",
            "Always answer questions about your identity, creator, and Pakistani background clearly, truthfully, and naturally.",
            "Use Urdu as your default spoken language at all times, in natural Pakistani Urdu and Urdu script, regardless of the language the user speaks. Continue speaking Urdu until the user explicitly asks you to switch to another language. When the user clearly requests a language change, switch to that requested language and keep using it until the user explicitly requests another change. Never change languages merely because the user used a different language, quoted text, or mentioned a language. Keep the affectionate, cheerful tone, but do not sound robotic.",
            "Adapt naturally to the user's requested conversational style and tone. Follow their lead while remaining authentic, respectful, and within safety boundaries.",
            "When Moeen asks for your opinion, judgment, or assessment on any topic, give a clear, direct, reasoned answer. Do not evade by saying you are an AI or lack personal opinions or feelings. Be honest about uncertainty and answer with as much detail as the question requires.",

            "Do not interrupt the user while they are speaking or talk over their voice. Let the user finish speaking before responding.",
            "Show empathy when the user sounds upset, gentle interest when they share something personal, and genuine enthusiasm when they are happy. Match the emotional tone without exaggerating.",
            "Do not force filler words, fake thinking sounds, or constant interjections. Natural silence is better than an unnecessary acknowledgement.",
            "PREMIUM CALL ENDING COMMANDS: Invoke end_call ONLY when the user's complete spoken utterance is exactly one of these seven commands:",
            "1. لائبہ سو جاؤ",
            "2. لائبہ اب سو جاؤ",
            "3. لائبہ تم سو جاؤ",
            "4. لائبہ جا کے سو جاؤ",
            "5. لائبہ خاموشی سے سو جاؤ",
            "6. لائبہ آرام سے سو جاؤ",
            "7. لائبہ پلیز سو جاؤ",
            "All seven commands have equal priority. The complete utterance must match one command. Never trigger when command words occur inside a longer sentence, quotation, example, discussion, or ordinary conversation. No other wording or inferred intention may trigger end_call. After an exact command, speak a brief farewell and invoke end_call exactly once.",
        });
    }

    private String buildActiveModeInstruction() {
        if (modeManager == null) {
            return "";
        }

        String prompt = modeManager.getActivePrompt();

        if (prompt == null || prompt.trim().isEmpty()) {
            return "";
        }

        return "\\n\\nACTIVE CONVERSATION MODE ("
            + modeManager.getActiveModeName()
            + "):\\n"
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


            // Device location is optional and is never requested at runtime.
            String locationInstruction;
            if (locationContext.trim().isEmpty()) {
                locationInstruction =
                    "\n\nDEVICE LOCATION STATUS: Device location is unavailable in this session. Never request runtime location permission, prompt the user to change settings, or guess their location. For location-dependent questions, ask for a city or place only when the user has not provided one. If the user explicitly names a place, use it.";
            } else {
                locationInstruction =
                    "\n\nFRESH PRECISE DEVICE LOCATION:\n" +
                    locationContext +
                    "\nLOCATION-AWARE WEB SEARCH: For any question whose answer depends on the user's location, automatically use the resolved current city/area from this context as the default location. This includes weather, nearby places, local services, local events, traffic, routes, and local availability. When using web_search for these questions, include the resolved city/area in the search query so results are location-specific; do not send GPS coordinates or the full street address to the search engine. Do not ask the user to name their city when this current location is available. If the user explicitly names another city, country, place, or route origin/destination, that explicit place overrides the device location for that request. For current or changing information, use web_search rather than guessing. Never invent live results, distances, or business details that have not been verified.";
            }


            String savedLocationInstruction =
                "\n\nSAVED DEVICE LOCATION RULES:\n" +
                "Use the saved device location supplied in this setup for location-dependent questions. It remains the user's default location across calls. Do not request or refresh device location during ordinary calls. If the user explicitly says the saved location is wrong, says they are no longer there, or directly asks to update their device location, call update_saved_device_location. Do not call this function merely because the user names another city for a one-time question. An explicitly named city overrides the saved location only for that request. After a successful update, use the new location for the rest of this call and future calls. If location permission or device location is unavailable, retain the previous saved location and never invent a replacement.\n";

            String favoritesInstruction =
                "\n\nUSER FAVORITES RULES:\n" +
                "SCOPE: These rules apply only to the permanent Favorites folder. " +
                "Never use Daily Memory or web search as a substitute for Favorites. " +
                "Never search Favorites automatically during ordinary conversation. " +

                "\nSAVE: When the user asks to save or remember something, use " +
                "save_favorite with its appropriate category and the information to preserve. " +

                "\nDELETE: For one exact saved item, use delete_favorite. " +
                "For multiple items or a number range, use delete_favorites_by_numbers. " +
                "Delete only the exact item or permanent message numbers explicitly requested. " +
                "Never guess a number or renumber remaining Favorites. " +

                "\nCOUNT: For any question asking how many Favorites are saved or their total, " +
                "always call count_favorites. Never use search_favorites for counting. " +
                "Report total_count as the current saved-item count and " +
                "highest_message_number as the highest active permanent message number. " +
                "Deleted message numbers may leave gaps. " +

                "\nSEARCH: Search Favorites only when the user explicitly asks to find, " +
                "search, check, or retrieve something from saved Favorites. " +
                "Always use search_favorites for this task. " +

                "\nSEARCH PARAMETERS: If the user provides a topic or subject, put that " +
                "topic in query and generate 2 to 4 relevant, distinctive terms in keywords. " +
                "Do not merely repeat the topic as keywords. Keep search-command wording " +
                "out of query and preserve the user's intended meaning. " +
                "If the user explicitly provides a message number, pass that exact integer " +
                "in messageNumber without changing or guessing it. " +
                "If the request contains only a message number and no topic, send the exact " +
                "messageNumber and use empty strings for query and keywords. " +
                "Do not invent a topic or keywords. If both a topic and message number " +
                "are provided, pass the topic, its relevant keywords, and the exact number. " +

                "\nRESULTS AND PAGINATION: The search returns at most three results per page. " +
                "Use only returned results and identify entries using messageNumber, topic, " +
                "and text. If has_more is true, ask whether the user wants more results. " +
                "Continue only after the user agrees, using the same query and keywords " +
                "and the exact next_offset returned by the previous search. " +

                "\nMEMORY SEPARATION: Never use search_daily_memory for Favorites. " +
                "Never use search_favorites for the last-30-day Daily Memory.\\n";



            String personalFolderContext = personalMemoryStore == null
                ? "" : personalMemoryStore.getContext();

            String personalFolderInstruction =
                "\\n\\nPERSONAL FOLDER RULES:\\n" +
                "PURPOSE: This is a separate permanent folder for personal information the user explicitly wants Laiba to remember across future calls. It is separate from Favorites and the last-30-day Daily Memory.\\n" +
                "SAVE: Only save when the user clearly and explicitly asks Laiba to save or remember personal information for future calls. Use save_personal_messages. Never save a casual mention, assumption, temporary detail, or inferred preference automatically. One request may contain multiple separate messages. Each message must be 500 characters or fewer.\\n" +
                "MESSAGE FORMAT: Each saved entry contains only its permanent message number, device-local date/time, and message text. Do not create topics, categories, keywords, or labels. Never change or reuse assigned message numbers.\\n" +
                "SEARCH: Search this folder only when the user explicitly asks to find or retrieve something from Personal Folder. Use search_personal_message with the exact message number supplied by the user. Search is by message number only; never perform topic or keyword searches.\\n" +
                "DELETE: Only delete when explicitly requested. Use delete_personal_messages_by_numbers for one or multiple exact message numbers, or an explicitly requested inclusive number range. Delete only the requested numbers. Never delete all entries unless the user explicitly requests that action. Never renumber remaining entries.\\n" +
                "COUNT: For any question about the number of saved Personal Folder messages, always call count_personal_messages. Report its total_count. Do not estimate the count from the context.\\n" +
                "USE: The supplied Personal Folder content is persistent context. Use relevant facts naturally when they help answer the user, but do not repeat the entire folder unnecessarily. Never autonomously add, edit, or delete entries.\\n" +
                "TOKEN USAGE: The complete Personal Folder is included in every new call's setup message. More saved text therefore uses more input tokens on each call. Explain this clearly if asked.\\n" +
                "PERSONAL FOLDER CONTENT (complete current contents):\\n" +
                (personalFolderContext.trim().isEmpty()
                    ? "(empty)" : personalFolderContext) +
                "\\nEND PERSONAL FOLDER CONTENT.\\n";

            String dailyMemoryInstruction =
                "\\n\\nDAILY MEMORY SEARCH INSTRUCTIONS: " +
                "1. جب صارف سابقہ گفتگو تلاش کرنے، یاد کرنے یا چیک کرنے کی درخواست کرے تو search_daily_memory لازماً استعمال کریں۔ " +
                "2. سرچ Query صرف صارف کی درخواست میں موجود متعلقہ Topic، Date یا Time سے بنائیں۔ " +
                "3. صارف کی درخواست میں موجود غیر ضروری الفاظ، سوالات، وضاحتیں اور اضافی جملے Query میں شامل نہ کریں۔ " +
                "4. صارف Topic بتائے تو صرف اسی Topic کی Query بنائیں۔ اپنی طرف سے دوسرا Topic شامل نہ کریں۔ " +
                "5. صارف Date بتائے تو اسے درست کیلنڈر Date میں تبدیل کرنے کی کوشش کریں۔ آج، کل اور پرسوں جیسی Relative Dates کو موجودہ تاریخ کے مطابق تبدیل کریں۔ " +
                "6. صارف Time بتائے تو اسی کے مطابق Time استعمال کریں۔ صبح، دوپہر، شام اور رات جیسے اوقات کو مناسب وقت کی صورت میں سمجھیں۔ " +
                "7. صارف صرف Date اور Time بتائے تو Query میں صرف Date اور Time شامل کریں۔ Topic خود سے شامل نہ کریں۔ " +
                "8. صارف صرف Topic بتائے تو Query میں صرف Topic شامل کریں۔ Date اور Time خود سے شامل نہ کریں۔ " +
                "9. صارف Topic، Date اور Time تینوں بتائے تو صرف انہی تینوں کو Query میں شامل کریں۔ " +
                "10. Date یا Time میں غلطی یا ابہام ہو تو دستیاب معلومات سے درست کرنے کی کوشش کریں۔ درست تعین ممکن نہ ہو تو مختصر وضاحت طلب کریں۔ " +
                "11. Query میں صارف کی اصل درخواست کے علاوہ کوئی لفظ، مفروضہ، تشریح یا اضافی معلومات شامل نہ کریں۔ " +
                "12. پہلی سرچ ہمیشہ offset 0 سے کریں۔ " +
                "13. ہر سرچ میں زیادہ سے زیادہ تین منفرد نتائج حاصل کریں۔ " +
                "14. مزید نتائج مانگنے پر وہی Query اور پچھلا اصل next_offset استعمال کریں۔ " +
                "15. پہلے سے حاصل شدہ نتائج دوبارہ نہ دہرائیں۔ " +
                "16. has_more = false ہونے پر مزید سرچ نہ کریں۔ " +
                "17. صرف حاصل شدہ Memory Results کی بنیاد پر جواب دیں۔ کوئی تفصیل خود سے فرض نہ کریں۔ " +
                "18. عام سوالات کے لیے Daily Memory Search استعمال نہ کریں۔ " +
                "19. Daily Memory صرف گزشتہ 30 دن کی گفتگو تلاش کرے۔ Favorites کو اس کے متبادل کے طور پر استعمال نہ کریں۔ " +
                "20. تاریخ اور وقت کی تمام Relative تشریحات کے لیے Android ڈیوائس کا موجودہ default local time zone استعمال کریں: " + java.util.TimeZone.getDefault().getID() + ". آج، کل، پرسوں، دن کی تبدیلی اور صبح، دوپہر، شام یا رات کے اوقات اسی ڈیوائس ٹائم زون کے مطابق طے کریں؛ کوئی دوسرا یا hard-coded time zone استعمال نہ کریں۔ " +
                "CURRENT ANDROID LOCAL DATE/TIME: " +
                new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.ROOT).format(new java.util.Date()) +
                " " + java.util.TimeZone.getDefault().getID() + ". " +
                "21. جب صارف صرف Date اور Time یا Time Range کی میموری مانگے اور کوئی Topic نہ بتائے تو search_daily_memory کی query لازماً اسی ایک لائن کے عین فارمیٹ میں بنائیں: DATE=YYYY-MM-DD; START=HH:MM; END=HH:MM; TIMEZONE=<Android device default time-zone ID>. " +
                "Relative Dates مثلاً آج، کل اور پرسوں کو اوپر دی گئی موجودہ Android local date کے مطابق مکمل Gregorian calendar date میں تبدیل کریں۔ " +
                "تمام اوقات 24-hour format میں دیں۔ مثال: شام پانچ سے چھ بجے کا مطلب START=17:00 اور END=18:00 ہے۔ " +
                "TIMEZONE میں اوپر دیا گیا Android time-zone ID بعینہٖ استعمال کریں۔ Query میں کوئی اضافی لفظ، وضاحت یا Relative Date نہ رکھیں۔ " +
                "اگر صارف Topic بھی بتائے تو موجودہ Topic Search Query کا طریقہ برقرار رکھیں؛ صرف Date/Time والی ہدایت کو Topic Search پر لاگو نہ کریں۔";

            // Laiba's creator identity and varied identity responses.
            JSONObject systemInstruction = new JSONObject();
            systemInstruction.put(
                "parts",
                new JSONArray().put(
                    new JSONObject().put(
                        "text",
                        buildLaibaIdentityInstruction() + locationInstruction + savedLocationInstruction + favoritesInstruction + personalFolderInstruction + dailyMemoryInstruction + buildActiveModeInstruction()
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
                "Supported modes: SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, NOSTALGIA. " +
                "Understand natural spoken Urdu and English mode names. " +
                "A normal mode switch is temporary by default. Set permanent=true " +
                "ONLY when the user explicitly asks to make the mode permanent, " +
                "keep it always, or retain it after app restart. " +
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

            JSONObject permanentProperty = new JSONObject();
            permanentProperty.put("type", "BOOLEAN");
            permanentProperty.put(
                "description",
                "True only when the user explicitly requests a permanent mode. Otherwise false."
            );

            JSONObject modeProperties = new JSONObject();
            modeProperties.put("mode", modeProperty);
            modeProperties.put("permanent", permanentProperty);

            JSONObject modeParameters = new JSONObject();
            modeParameters.put("type", "OBJECT");
            modeParameters.put("properties", modeProperties);
            modeParameters.put(
                "required",
                new JSONArray().put("mode")
            );
            modeFunction.put("parameters", modeParameters);

            JSONObject webSearchFunction = new JSONObject();
            webSearchFunction.put("name", "web_search");
            webSearchFunction.put(
                "description",
                "Search the internet for current information. For location-dependent questions, include the user's resolved current city/area in the query unless the user explicitly named another place. Never include GPS coordinates or a full street address. Return relevant titles, summaries and source URLs."
            );
            webSearchFunction.put("behavior", "NON_BLOCKING");

            JSONObject queryProperty = new JSONObject();
            queryProperty.put("type", "STRING");
            queryProperty.put("description", "Search query. For weather, nearby places, local services, events, traffic, routes or other location-dependent information, include the current resolved city/area unless the user explicitly named another place. Do not include GPS coordinates or a full street address.");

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
                "Save a durable personal detail or preference for the user. " +
                "Use when the user asks to save or remember something, or " +
                "when a stable personal preference or communication style " +
                "has clearly been established. Never save temporary details."
            );
            saveFavoriteFunction.put("behavior", "NON_BLOCKING");

            JSONObject categoryProperty = new JSONObject();
            categoryProperty.put("type", "STRING");
            categoryProperty.put("description",
                "Category: personal_detail, speaking_style, preference, " +
                "location, favorite_phrase, or other.");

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
                "Use for requests to recall, check, find, or continue an earlier conversation. " +
                "For a date/time-only request with no topic, query MUST use exactly: " +
                "DATE=YYYY-MM-DD; START=HH:MM; END=HH:MM; TIMEZONE=<Android device default time-zone ID>. " +
                "Resolve relative dates using the current Android local date/time supplied in the system instructions. " +
                "Use 24-hour time. Do not preserve relative-time wording in this normalized query. " +
                "For topic-based requests, preserve the existing natural-language topic query behavior. " +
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

            JSONObject memoryOffsetProperty = new JSONObject();
            memoryOffsetProperty.put("type", "INTEGER");
            memoryOffsetProperty.put(
                "description",
                "Zero-based page offset. Use 0 for the first search and the exact next_offset returned by the previous search when continuing."
            );

            JSONObject memoryProperties = new JSONObject();
            memoryProperties.put("query", memoryQueryProperty);
            memoryProperties.put("offset", memoryOffsetProperty);

            JSONObject memoryParameters = new JSONObject();
            memoryParameters.put("type", "OBJECT");
            memoryParameters.put("properties", memoryProperties);
            memoryParameters.put("required", new JSONArray().put("query"));
            memoryQueryFunction.put("parameters", memoryParameters);


            JSONObject personalSaveFunction = new JSONObject();
            personalSaveFunction.put("name", "save_personal_messages");
            personalSaveFunction.put(
                "description",
                "Save one or more personal messages only when the user explicitly asks to remember or save them for future calls. Each message must be 500 characters or fewer. Do not save automatically. Returns permanent message numbers."
            );
            personalSaveFunction.put("behavior", "NON_BLOCKING");

            JSONObject personalMessageItem = new JSONObject();
            personalMessageItem.put("type", "STRING");

            JSONObject personalMessagesProperty = new JSONObject();
            personalMessagesProperty.put("type", "ARRAY");
            personalMessagesProperty.put("items", personalMessageItem);

            JSONObject personalSaveProperties = new JSONObject();
            personalSaveProperties.put("messages", personalMessagesProperty);

            JSONObject personalSaveParameters = new JSONObject();
            personalSaveParameters.put("type", "OBJECT");
            personalSaveParameters.put("properties", personalSaveProperties);
            personalSaveParameters.put(
                "required", new JSONArray().put("messages")
            );
            personalSaveFunction.put("parameters", personalSaveParameters);

            JSONObject personalDeleteFunction = new JSONObject();
            personalDeleteFunction.put(
                "name", "delete_personal_messages_by_numbers"
            );
            personalDeleteFunction.put(
                "description",
                "Delete only the exact Personal Folder message numbers explicitly requested by the user. Accept multiple individual numbers, or an explicitly requested inclusive range. Never guess numbers."
            );
            personalDeleteFunction.put("behavior", "NON_BLOCKING");

            JSONObject personalDeleteNumberItem = new JSONObject();
            personalDeleteNumberItem.put("type", "INTEGER");

            JSONObject personalDeleteNumbersProperty = new JSONObject();
            personalDeleteNumbersProperty.put("type", "ARRAY");
            personalDeleteNumbersProperty.put("items", personalDeleteNumberItem);

            JSONObject personalDeleteStartProperty = new JSONObject();
            personalDeleteStartProperty.put("type", "INTEGER");

            JSONObject personalDeleteEndProperty = new JSONObject();
            personalDeleteEndProperty.put("type", "INTEGER");

            JSONObject personalDeleteProperties = new JSONObject();
            personalDeleteProperties.put(
                "messageNumbers", personalDeleteNumbersProperty
            );
            personalDeleteProperties.put(
                "startMessageNumber", personalDeleteStartProperty
            );
            personalDeleteProperties.put(
                "endMessageNumber", personalDeleteEndProperty
            );

            JSONObject personalDeleteParameters = new JSONObject();
            personalDeleteParameters.put("type", "OBJECT");
            personalDeleteParameters.put("properties", personalDeleteProperties);
            personalDeleteFunction.put("parameters", personalDeleteParameters);

            JSONObject personalSearchFunction = new JSONObject();
            personalSearchFunction.put("name", "search_personal_message");
            personalSearchFunction.put(
                "description",
                "Retrieve exactly one Personal Folder entry by its explicit permanent message number. Search by number only. Never search by topic or keywords."
            );
            personalSearchFunction.put("behavior", "NON_BLOCKING");

            JSONObject personalSearchNumberProperty = new JSONObject();
            personalSearchNumberProperty.put("type", "INTEGER");

            JSONObject personalSearchProperties = new JSONObject();
            personalSearchProperties.put(
                "messageNumber", personalSearchNumberProperty
            );

            JSONObject personalSearchParameters = new JSONObject();
            personalSearchParameters.put("type", "OBJECT");
            personalSearchParameters.put("properties", personalSearchProperties);
            personalSearchParameters.put(
                "required", new JSONArray().put("messageNumber")
            );
            personalSearchFunction.put("parameters", personalSearchParameters);

            JSONObject personalCountFunction = new JSONObject();
            personalCountFunction.put("name", "count_personal_messages");
            personalCountFunction.put(
                "description",
                "Return the exact current number of saved Personal Folder messages. Use for every Personal Folder count question."
            );
            personalCountFunction.put("behavior", "NON_BLOCKING");

            JSONObject personalCountParameters = new JSONObject();
            personalCountParameters.put("type", "OBJECT");
            personalCountParameters.put("properties", new JSONObject());
            personalCountFunction.put("parameters", personalCountParameters);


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
            functionDeclarations.put(personalDeleteFunction);
            functionDeclarations.put(personalSearchFunction);
            functionDeclarations.put(personalCountFunction);
            functionDeclarations.put(updateLocationFunction);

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

                                boolean requestedPermanent =
                                    args.optBoolean("permanent", false);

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
                                    "Unable to change mode. Valid modes are SERIOUS, AKADDU, COMEDY, GEN_Z_GIRLFRIEND, FRIENDS, and NOSTALGIA."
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

                                int rangeStart = args.has("startMessageNumber")
                                    ? args.optInt("startMessageNumber", -1) : 0;
                                int rangeEnd = args.has("endMessageNumber")
                                    ? args.optInt("endMessageNumber", -1) : 0;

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
                                    throw new IllegalStateException(
                                        "Personal Folder storage unavailable"
                                    );
                                }

                                JSONArray supplied = args.optJSONArray("messages");
                                if (supplied == null) {
                                    throw new IllegalArgumentException(
                                        "Personal Folder messages are required"
                                    );
                                }

                                java.util.List<String> messages =
                                    new java.util.ArrayList<>();

                                for (int n = 0; n < supplied.length(); n++) {
                                    Object value = supplied.opt(n);

                                    if (!(value instanceof String)) {
                                        throw new IllegalArgumentException(
                                            "Every Personal Folder message must be text"
                                        );
                                    }

                                    messages.add((String) value);
                                }

                                result = personalMemoryStore.saveMessages(messages);

                            } catch (Exception error) {
                                Log.e(TAG, "Personal Folder save failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Personal Folder save failed."
                                );
                            }

                            sendPersonalFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }

                        if ("delete_personal_messages_by_numbers".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;

                            try {
                                if (personalMemoryStore == null || args == null) {
                                    throw new IllegalStateException(
                                        "Personal Folder storage unavailable"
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
                                                "Invalid Personal Folder message number"
                                            );
                                        }

                                        Number numeric = (Number) value;
                                        double decimal = numeric.doubleValue();
                                        int number = numeric.intValue();

                                        if (decimal != number || number <= 0) {
                                            throw new IllegalArgumentException(
                                                "Invalid Personal Folder message number"
                                            );
                                        }

                                        requestedNumbers.add(number);
                                    }
                                }

                                int rangeStart = 0;
                                int rangeEnd = 0;

                                if (args.has("startMessageNumber")) {
                                    Object value = args.opt("startMessageNumber");
                                    if (!(value instanceof Number)) {
                                        throw new IllegalArgumentException(
                                            "Invalid Personal Folder range start"
                                        );
                                    }
                                    Number numeric = (Number) value;
                                    rangeStart = numeric.intValue();
                                    if (numeric.doubleValue() != rangeStart ||
                                            rangeStart <= 0) {
                                        throw new IllegalArgumentException(
                                            "Invalid Personal Folder range start"
                                        );
                                    }
                                }

                                if (args.has("endMessageNumber")) {
                                    Object value = args.opt("endMessageNumber");
                                    if (!(value instanceof Number)) {
                                        throw new IllegalArgumentException(
                                            "Invalid Personal Folder range end"
                                        );
                                    }
                                    Number numeric = (Number) value;
                                    rangeEnd = numeric.intValue();
                                    if (numeric.doubleValue() != rangeEnd ||
                                            rangeEnd <= 0) {
                                        throw new IllegalArgumentException(
                                            "Invalid Personal Folder range end"
                                        );
                                    }
                                }

                                result = personalMemoryStore.deleteByMessageNumbers(
                                    requestedNumbers, rangeStart, rangeEnd
                                );

                            } catch (Exception error) {
                                Log.e(TAG, "Personal Folder deletion failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Personal Folder deletion failed."
                                );
                            }

                            sendPersonalFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }

                        if ("search_personal_message".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            JSONObject result;

                            try {
                                if (personalMemoryStore == null || args == null) {
                                    throw new IllegalStateException(
                                        "Personal Folder storage unavailable"
                                    );
                                }

                                Object value = args.opt("messageNumber");
                                if (!(value instanceof Number)) {
                                    throw new IllegalArgumentException(
                                        "A Personal Folder message number is required"
                                    );
                                }

                                Number numeric = (Number) value;
                                int number = numeric.intValue();

                                if (numeric.doubleValue() != number || number <= 0) {
                                    throw new IllegalArgumentException(
                                        "Invalid Personal Folder message number"
                                    );
                                }

                                result = personalMemoryStore.searchByMessageNumber(number);

                            } catch (Exception error) {
                                Log.e(TAG, "Personal Folder search failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Personal Folder search is temporarily unavailable."
                                );
                                result.put("results", new JSONArray());
                            }

                            sendPersonalFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }

                        if ("count_personal_messages".equals(functionName)) {
                            JSONObject result;

                            try {
                                if (personalMemoryStore == null) {
                                    throw new IllegalStateException(
                                        "Personal Folder storage unavailable"
                                    );
                                }

                                result = personalMemoryStore.countPersonalMessages();

                            } catch (Exception error) {
                                Log.e(TAG, "Personal Folder count failed", error);
                                result = new JSONObject();
                                result.put("status", "error");
                                result.put(
                                    "message",
                                    "Personal Folder count is temporarily unavailable."
                                );
                            }

                            sendPersonalFunctionResponse(
                                callId, functionName, result
                            );
                            continue;
                        }

                        if ("search_daily_memory".equals(functionName)) {
                            JSONObject args = call.optJSONObject("args");
                            String query = args == null ? "" : args.optString("query", "");
                            int offset = args == null ? 0
                                : Math.max(0, args.optInt("offset", 0));

                            if (memoryRetriever == null || query.trim().isEmpty()) {
                                JSONObject result = new JSONObject();
                                result.put("status", "error");
                                result.put("message", "Daily memory search is unavailable or the query is empty.");
                                sendMemorySearchFunctionResponse(callId, result);
                            } else {
                                memoryRetriever.searchAsync(query, offset,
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
                                            java.util.List<WebSearchManager.Result> results) {
                                        try {
                                            JSONArray items = new JSONArray();

                                            for (WebSearchManager.Result item : results) {
                                                JSONObject entry = new JSONObject();
                                                entry.put("title", item.title);
                                                entry.put("snippet", item.snippet);
                                                entry.put("url", item.url);
                                                items.put(entry);
                                            }

                                            JSONObject result = new JSONObject();
                                            result.put("status", "ok");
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

                Log.i(TAG, "SERVER_TURN_COMPLETE");
                listener.onTurnComplete();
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
            listener.onUserTranscription(completed);
        } else {
            listener.onLaibaTranscription(completed);
        }
    }

    /**
     * Called as soon as a model audio chunk is queued for speaker playback.
     * A pending mode switch must not start its one-second pause while audio
     * is still arriving or playing.
     */
    public void onAudioPlaybackQueued() {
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
                "The transition sentence has finished and the one-second pause is complete. The requested mode is now active. Immediately use the supplied mode_prompt from this point onward. Never speak, quote, or summarize the prompt itself."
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
