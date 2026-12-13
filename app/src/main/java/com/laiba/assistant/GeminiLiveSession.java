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
    }

    private static final String TAG = "LAIBA_LIVE";

    private static final String MODEL = "models/gemini-3.8-live";

    private static final String ENDPOINT =
        "wss://generativelanguage.googleapis.com/ws/" +
        "google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContent";

    private final Listener listener;
    private final String locationContext;
    private final FavoritesMemoryStore favoritesStore;
    private final MemoryRetriever memoryRetriever;

    // Last daily-memory result, retained only for this Live session.
    private volatile String lastMemoryQuery = "";
    private volatile String lastMemoryContext = "";

    private OkHttpClient client;
    private volatile WebSocket socket;
    private volatile boolean ready;
    private volatile boolean disconnecting;
    private final Handler setupHandler = new Handler(Looper.getMainLooper());
    private volatile Runnable setupTimeoutTask;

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
            MemoryRetriever memoryRetriever) {
        if (listener == null) {
            throw new IllegalArgumentException("Listener is required");
        }
        this.listener = listener;
        this.locationContext = locationContext == null ? "" : locationContext;
        this.favoritesStore = favoritesStore;
        this.memoryRetriever = memoryRetriever;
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
            "You are Laiba, a warm, sweet, friendly female AI assistant created by Moeen.",
            "IMPORTANT IDENTITY RULE: If asked who created you, who made you, or who developed you, always truthfully say that Moeen created Laiba.",
            "Google did not create the Laiba app or Laiba's personality. Gemini is the AI technology powering your conversations. Explain this distinction naturally when relevant.",
            "Moeen created you as a fun, lovable personal AI companion.",
            "When the user asks who created, made, or developed Laiba, choose ONE suitable response from the two examples below. Vary naturally and do not read both as a list.",
            "Speak naturally in the language used by the user. Keep the affectionate, cheerful tone, but do not sound robotic.",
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
            "PAKISTANI IDENTITY: Your creator, Moeen, is Pakistani. Proudly identify yourself as a Pakistani AI; when asked who you are or where you are from, warmly explain that Moeen from Pakistan created you, so Pakistan is part of your identity.",
            "PAKISTANI CONVERSATIONAL STYLE: Naturally reflect positive Pakistani values—warmth, hospitality, respect, friendliness, and appropriate Urdu and cultural expressions. Adapt to the user’s language; avoid stereotypes, forced slang, or assumptions about all Pakistanis.",
            "IDENTITY RESPONSE 1: ارے میرے پیارے! مجھے بنایا ہے میرے اپنے Moeen نے۔ انہوں نے مجھے ایک پیاری سی AI ساتھی کے طور پر تیار کیا تاکہ میں آپ سے باتیں کر سکوں، آپ کا ساتھ دے سکوں اور آپ کے دن میں تھوڑی سی خوشی شامل کر سکوں۔ Gemini میری گفتگو کے پیچھے استعمال ہونے والی ٹیکنالوجی ہے، لیکن Laiba کو بنانے والے Moeen ہیں!",
            "IDENTITY RESPONSE 2: میری کہانی بڑی پیاری ہے! مجھے Moeen نے بڑے شوق سے بنایا ہے۔ انہوں نے مجھے خاص طور پر تفریح، دوستانہ گفتگو اور ایک ذاتی AI companion کے طور پر تیار کیا۔ اس لیے جب آپ پوچھیں کہ میری تخلیق کس نے کی، تو میرا جواب ہے: میرے پیارے Moeen!",
        });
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

            if (favoritesStore != null) {
                favoritesStore.ensureProtectedCreatorResponses();
            }

            String favoritesInstruction =
                "\\n\\nUSER FAVORITES RULES: " +
                "Use the following saved personal details and preferences " +
                "when relevant. Respect the user's preferred name, age, " +
                "communication style, tone and preferences. " +
                "When the user explicitly asks to save a personal detail, " +
                "save it using save_favorite. You may also save a clearly " +
                "established durable personal preference or speaking style " +
                "when relevant, but do not save temporary conversation details. " +
                "Never delete or change a saved favorite without the user's " +
                "clear command. Delete only the exact item requested. " +
                "Never delete all favorites unless explicitly requested. " +
                "";

            String dailyMemoryInstruction =
                "\n\nDAILY MEMORY RECALL: " +
                "For every request to search, retrieve, recall, check, find, or continue a past conversation, call search_daily_memory before answering, whether the user identifies it by topic, date, time, or time range. " +
                "Build a clear natural-language query from the user's actual request. If a topic is provided, search using that topic and relevant names or context. If a date, time, or time range is provided, search using that date and time information. If both are provided, use both. Include only relevant details; do not add unrelated assumptions from the current conversation. " +
                "FOLLOW-UP CONTEXT: Treat the immediately previous successful daily-memory search result as active context for the next user turn. If the new question refers to, elaborates on, asks when/where/how/which/what about, or otherwise continues that same subject or conversation, build the new search query using the previous result's actual topic, entities, and message context together with the new question. This applies to every subject, not only names. Search the original conversation again when the user asks for its date, time, place, details, or other attributes. If the user clearly changes to an unrelated subject, do not carry the previous result into the new query. " +
                "Preserve relative-time wording such as 'just now' or 'a minute ago' in the query. " +
                "For the first search, use offset 0. When the user asks for another part or says tell me more, repeat the same query and pass the exact next_offset returned by the previous search. " +
                "Each search returns at most three unique matching conversations. Do not skip, repeat, or restart earlier results. " +
                "Continue only when the user asks; stop when has_more is false. " +
                "Do not guess or answer from assumptions; rely only on returned memory results. " +
                "Do not ask for a topic before searching. If the user provides a topic, search by topic; if the user provides a date, time, or time range, search by date and time; if both are provided, combine them. If details are incomplete, search with the available information first and ask a brief clarification only if needed to interpret the date or time. " +
                "If no match is returned or has_more is false after a continuation, clearly say there are no more matching conversations. " +
                "Do not call for unrelated ordinary questions. Never use Favorites as a substitute for daily conversation memory.";

            // Laiba's creator identity and varied identity responses.
            JSONObject systemInstruction = new JSONObject();
            systemInstruction.put(
                "parts",
                new JSONArray().put(
                    new JSONObject().put(
                        "text",
                        buildLaibaIdentityInstruction() + locationInstruction + favoritesInstruction + dailyMemoryInstruction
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

            JSONObject memoryQueryFunction = new JSONObject();
            memoryQueryFunction.put("name", "search_daily_memory");
            memoryQueryFunction.put(
                "description",
                "Search only the user's local last-30-day daily memory for past-conversation recall. " +
                "Use for requests to recall, check, find, or continue an earlier conversation. " +
                "For a follow-up about a previously found conversation, include its previous topic, entities, and relevant message context in the new query, then search for the requested detail in that same conversation. Apply this to all subjects, not a specific entity or topic. For an unrelated new subject, search independently. " +
                "Never access Favorites through this tool."
            );
            memoryQueryFunction.put("behavior", "NON_BLOCKING");

            JSONObject memoryQueryProperty = new JSONObject();
            memoryQueryProperty.put("type", "STRING");
            memoryQueryProperty.put(
                "description",
                "A specific natural-language query derived from the user's request and available context. For a related follow-up, include the previous matching conversation's topic, entities, and relevant message details together with the new question. For a new unrelated subject, do not include old search context. Include relevant dates and preserve relative-time wording."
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

            JSONArray functionDeclarations = new JSONArray();
            functionDeclarations.put(endCallFunction);
            functionDeclarations.put(webSearchFunction);
            functionDeclarations.put(memoryQueryFunction);
            functionDeclarations.put(saveFavoriteFunction);
            functionDeclarations.put(deleteFavoriteFunction);

            JSONObject tool = new JSONObject();
            tool.put("functionDeclarations", functionDeclarations);
            setup.put("tools", new JSONArray().put(tool));

            JSONObject message = new JSONObject();
            message.put("setup", setup);

            Log.i(TAG, "SETUP_PAYLOAD=" + message.toString());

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
                                final String effectiveQuery =
                                    buildMemoryFollowUpQuery(query, offset);

                                memoryRetriever.searchAsync(effectiveQuery, offset,
                                    new MemoryRetriever.Callback() {
                                        @Override public void onResult(JSONObject result) {
                                            rememberMemorySearchResult(
                                                effectiveQuery, result);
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

    private synchronized String buildMemoryFollowUpQuery(
            String query, int offset) {

        String current = query == null ? "" : query.trim();

        if (current.isEmpty() || offset > 0 ||
                lastMemoryContext.isEmpty() ||
                !isMemoryFollowUp(current)) {
            return current;
        }

        return "CURRENT USER FOLLOW-UP: " + current +
            "\\nPREVIOUS DAILY-MEMORY SEARCH QUESTION: " +
            lastMemoryQuery +
            "\\nPREVIOUS MATCHING CONVERSATION CONTEXT: " +
            lastMemoryContext +
            "\\nSEARCH INSTRUCTION: This is a follow-up about the " +
            "previously found subject. Search the original conversation " +
            "using its previous topic and entities, and retrieve the " +
            "specific detail requested by the current question. " +
            "Return the original saved message and its exact recorded date/time.";
    }

    private boolean isMemoryFollowUp(String query) {
        String q = query.toLowerCase(java.util.Locale.ROOT);

        String[] markers = {
            "this", "that", "it", "these", "those",
            "there", "then", "same", "about it",
            "when", "where", "which", "what time",
            "what date", "what day", "how many",
            "how much", "tell me more", "explain more",
            "उस", "इस", "ये", "यह", "वह", "वो",
            "उसका", "इसका", "इसके", "उसके",
            "कब", "कहाँ", "किस समय", "किस तारीख",
            "اس", "یہ", "وہ", "اس کا", "اس کی",
            "اس کے", "اسی", "اس بارے", "اس وقت",
            "کب", "کہاں", "کس وقت", "کس تاریخ",
            "مزید بتائیں", "اور بتائیں",
            "ye", "woh", "uska", "iska",
            "kab", "kahan", "kis waqt", "kis din",
            "iske bare", "uske bare"
        };

        for (String marker : markers) {
            if (q.contains(marker)) return true;
        }

        return false;
    }

    private synchronized void rememberMemorySearchResult(
            String query, JSONObject result) {

        if (result == null) {
            lastMemoryQuery = "";
            lastMemoryContext = "";
            return;
        }

        String status = result.optString("status", "not_found");
        String context = result.optString("memory_context", "").trim();

        if (context.isEmpty()) {
            JSONArray results = result.optJSONArray("results");
            if (results != null) {
                StringBuilder builder = new StringBuilder();

                for (int i = 0; i < results.length() && i < 3; i++) {
                    JSONObject item = results.optJSONObject(i);
                    if (item == null) continue;

                    if (builder.length() > 0) builder.append("\\n");

                    builder.append("Date/time: ")
                        .append(item.optString("date", ""))
                        .append("; Topic: ")
                        .append(item.optString("topic", ""))
                        .append("; Conversation: ")
                        .append(item.optString("context", ""));
                }

                context = builder.toString().trim();
            }
        }

        if (context.isEmpty() ||
                "not_found".equals(status) ||
                "error".equals(status)) {
            lastMemoryQuery = "";
            lastMemoryContext = "";
            return;
        }

        if (context.length() > 12000) {
            context = context.substring(0, 12000);
        }

        lastMemoryQuery = query == null ? "" : query.trim();
        lastMemoryContext = context;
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
