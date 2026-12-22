package com.laiba.assistant;

import android.util.Log;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
import java.text.ParsePosition;
import java.text.SimpleDateFormat;
import java.util.Locale;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Streams daily JSONL records on a dedicated background thread.
 * Callbacks execute on that worker thread, not the Android UI thread.
 */
public final class JsonlMemoryReader {
    private static final String TAG = "LAIBA_MEMORY_READER";

    public interface Callback {
        void onRecord(MemoryRecord record);
        void onComplete(long recordsRead);
        void onError(Exception error);
    }

    private final MemoryScanner scanner;
    private final ExecutorService reader;

    public JsonlMemoryReader(MemoryScanner scanner) {
        if (scanner == null) {
            throw new IllegalArgumentException(
                "MemoryScanner is required");
        }

        this.scanner = scanner;

        reader = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(
                task, "LaibaMemoryReader");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * Reads files oldest-first and records line-by-line.
     * No file is created, changed, or deleted.
     */
    public void readAsync(Callback callback) {
        if (callback == null) {
            throw new IllegalArgumentException(
                "Callback is required");
        }

        reader.execute(() -> {
            long sequence = 0;

            try {
                List<File> files = scanner.scan();

                for (File file : files) {
                    try (BufferedReader input =
                            new BufferedReader(
                                new InputStreamReader(
                                    new FileInputStream(file),
                                    StandardCharsets.UTF_8))) {

                        String line;
                        long lineNumber = 0;

                        while ((line = input.readLine()) != null) {
                            lineNumber++;

                            if (line.trim().isEmpty()) {
                                continue;
                            }

                            MemoryRecord record;

                            try {
                                JSONObject json =
                                    new JSONObject(line);

                                String timestamp =
                                    json.optString("timestamp", "");

                                String role = normalizeRole(
                                    json.optString("role", ""));

                                String topic =
                                    json.optString("topic", "").trim();

                                String text =
                                    json.optString("text", "");

                                if (!isValidTimestamp(timestamp) ||
                                        role == null ||
                                        topic.isEmpty() ||
                                        text.trim().isEmpty()) {
                                    continue;
                                }

                                JSONArray validUtterances = null;
                                JSONArray sourceUtterances = json.optJSONArray("utterances");
                                if (sourceUtterances != null) {
                                    JSONArray cleanUtterances = new JSONArray();
                                    for (int u = 0; u < sourceUtterances.length(); u++) {
                                        JSONObject utterance = sourceUtterances.optJSONObject(u);
                                        if (utterance == null) continue;
                                        String utteranceTimestamp =
                                            utterance.optString("timestamp", "");
                                        String utteranceRole = normalizeRole(
                                            utterance.optString("role", ""));
                                        String utteranceText =
                                            utterance.optString("text", "").trim();
                                        if (!isValidTimestamp(utteranceTimestamp) ||
                                                utteranceRole == null ||
                                                utteranceText.isEmpty()) {
                                            continue;
                                        }
                                        JSONObject cleanUtterance = new JSONObject();
                                        cleanUtterance.put("timestamp", utteranceTimestamp);
                                        cleanUtterance.put("role", utteranceRole);
                                        cleanUtterance.put("text", utteranceText);
                                        cleanUtterances.put(cleanUtterance);
                                    }
                                    if (cleanUtterances.length() > 0) {
                                        validUtterances = cleanUtterances;
                                    }
                                }

                                sequence++;

                                record = new MemoryRecord(
                                    timestamp,
                                    role,
                                    topic,
                                    text,
                                    file.getName(),
                                    lineNumber,
                                    sequence,
                                    json.optString("callId", ""),
                                    json.optInt("callNumber", 0),
                                    json.optString("topics", topic),
                                    json.optInt("userMessageCount", 0),
                                    json.optInt("assistantMessageCount", 0),
                                    validUtterances
                                );

                            } catch (Exception malformed) {
                                Log.w(
                                    TAG,
                                    "Skipping malformed JSONL: "
                                    + file.getName()
                                    + ":" + lineNumber
                                );
                                continue;
                            }

                            // Keep callback failures separate from JSON parsing.
                            callback.onRecord(record);
                        }
                    }
                }

                callback.onComplete(sequence);

            } catch (Exception error) {
                Log.e(TAG, "Memory reading failed", error);
                callback.onError(error);
            }
        });
    }

    private static boolean isValidTimestamp(String timestamp) {
        if (timestamp == null ||
                !timestamp.matches(
                    "\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}[+-]\\d{4}")) {
            return false;
        }

        SimpleDateFormat formatter = new SimpleDateFormat(
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
            Locale.US
        );
        formatter.setLenient(false);

        ParsePosition position = new ParsePosition(0);

        return formatter.parse(timestamp, position) != null &&
            position.getIndex() == timestamp.length();
    }

    private static String normalizeRole(String role) {
        if ("user".equalsIgnoreCase(role)) {
            return "user";
        }

        if ("assistant".equalsIgnoreCase(role) ||
                "laiba".equalsIgnoreCase(role)) {
            return "assistant";
        }

        return null;
    }

    public void close() {
        reader.shutdown();
    }
}
