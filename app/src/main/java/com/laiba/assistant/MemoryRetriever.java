package com.laiba.assistant;

import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Async, read-only retrieval facade with cached Next/Previous navigation. */
public final class MemoryRetriever {
    private static final String TAG = "LAIBA_MEMORY_SEARCH";

    public interface Callback {
        void onResult(JSONObject result);
    }

    private final File appFilesDirectory;
    private final MemoryPaginationCache paginationCache = new MemoryPaginationCache();

    public MemoryRetriever(File appFilesDirectory) {
        if (appFilesDirectory == null) {
            throw new IllegalArgumentException("App files directory is required");
        }
        this.appFilesDirectory = appFilesDirectory;
    }

    public void searchAsync(final String query, final String navigation,
            final Callback callback) {
        if (callback == null) throw new IllegalArgumentException("Callback is required");

        String action = navigation == null || navigation.trim().isEmpty()
            ? "search" : navigation.trim().toLowerCase();

        if (!"search".equals(action)) {
            callback.onResult(paginationCache.navigate(query, action));
            return;
        }

        if (query == null || query.trim().isEmpty()) {
            callback.onResult(errorResult("The memory question was empty."));
            return;
        }

        final List<MemoryRecord> records = new ArrayList<>();
        final JsonlMemoryReader reader;
        try {
            MemoryScanner scanner = new MemoryScanner(
                appFilesDirectory, "memory/daily", 30);
            reader = new JsonlMemoryReader(scanner);
        } catch (Exception error) {
            Log.e(TAG, "Unable to initialize daily memory reader", error);
            callback.onResult(errorResult("Daily memory is temporarily unavailable."));
            return;
        }

        reader.readAsync(new JsonlMemoryReader.Callback() {
            @Override public void onRecord(MemoryRecord record) {
                records.add(record);
            }

            @Override public void onComplete(long recordsRead) {
                try {
                    // Keep Gemini's original query unchanged; do not rewrite dates or topics.
                    JSONObject searchResult = new MemorySearchEngine().search(
                        records, query, 0);
                    callback.onResult(paginationCache.start(query, searchResult));
                } catch (Exception error) {
                    if (error instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    Log.e(TAG, "Search processing failed", error);
                    callback.onResult(errorResult("Daily memory search failed."));
                } finally {
                    reader.close();
                }
            }

            @Override public void onError(Exception error) {
                Log.e(TAG, "Daily memory read failed", error);
                reader.close();
                callback.onResult(errorResult("Daily memory is temporarily unavailable."));
            }
        });
    }

    private JSONObject errorResult(String message) {
        JSONObject result = new JSONObject();
        try {
            result.put("status", "error");
            result.put("message", message);
            result.put("results", new org.json.JSONArray());
            result.put("memory_context", "");
            result.put("has_more", false);
            result.put("has_previous", false);
        } catch (Exception ignored) { }
        return result;
    }
}
