package com.laiba.assistant;

import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStreamReader;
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

                            try {
                                JSONObject json =
                                    new JSONObject(line);

                                String timestamp =
                                    json.optString("timestamp", "");

                                String role = normalizeRole(
                                    json.optString("role", ""));

                                String text =
                                    json.optString("text", "");

                                if (timestamp.trim().isEmpty() ||
                                        role == null ||
                                        text.trim().isEmpty()) {
                                    continue;
                                }

                                sequence++;

                                callback.onRecord(
                                    new MemoryRecord(
                                        timestamp,
                                        role,
                                        text,
                                        file.getName(),
                                        lineNumber,
                                        sequence
                                    )
                                );

                            } catch (Exception malformed) {
                                Log.w(
                                    TAG,
                                    "Skipping malformed JSONL: "
                                    + file.getName()
                                    + ":" + lineNumber
                                );
                            }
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
