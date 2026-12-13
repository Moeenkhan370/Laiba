package com.laiba.assistant;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** Async, read-only retrieval facade for the configurable daily memory reader. */
public final class MemoryRetriever {
    private static final String TAG = "LAIBA_MEMORY_SEARCH";

    public interface Callback {
        void onResult(JSONObject result);
    }

    private final File appFilesDirectory;

    public MemoryRetriever(File appFilesDirectory) {
        if (appFilesDirectory == null) {
            throw new IllegalArgumentException("App files directory is required");
        }
        this.appFilesDirectory = appFilesDirectory;
    }

    public void searchAsync(final String query, final int offset, final Callback callback) {
        if (callback == null) throw new IllegalArgumentException("Callback is required");

        final List<MemoryRecord> records = new ArrayList<>();
        final JsonlMemoryReader reader;
        try {
            MemoryScanner scanner = new MemoryScanner(
                appFilesDirectory, "memory/daily", 30);
            reader = new JsonlMemoryReader(scanner);
        } catch (Exception error) {
            Log.e(TAG, "Unable to initialize daily memory reader", error);
            callback.onResult(errorResult());
            return;
        }

        reader.readAsync(new JsonlMemoryReader.Callback() {
            @Override public void onRecord(MemoryRecord record) {
                records.add(record);
            }

            @Override public void onComplete(long recordsRead) {
                try {
                    // Forward Gemini's original inquiry unchanged.
                    // Do not generate or search fallback queries.
                    JSONObject searchResult =
                        new MemorySearchEngine().search(
                            records, query, offset);

                    JSONObject compactContext =
                        new MemoryContextBuilder().build(searchResult);

                    callback.onResult(compactContext);
                } catch (Exception error) {
                    if (error instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                    }
                    Log.e(TAG, "Search processing failed", error);
                    callback.onResult(errorResult());
                } finally {
                    reader.close();
                }
            }

            @Override public void onError(Exception error) {
                Log.e(TAG, "Daily memory read failed", error);
                reader.close();
                callback.onResult(errorResult());
            }
        });
    }

    private double bestRelevance(JSONObject result) {
        if (result == null) return -1.0;

        JSONArray results = result.optJSONArray("results");
        if (results == null || results.length() == 0) {
            return -1.0;
        }

        double best = -1.0;

        for (int i = 0; i < results.length(); i++) {
            JSONObject item = results.optJSONObject(i);
            if (item == null) continue;

            best = Math.max(
                best,
                item.optDouble("relevance", 0.0)
            );
        }

        return best;
    }

    private JSONObject errorResult() {
        JSONObject result = new JSONObject();
        try {
            result.put("status", "error");
            result.put("message", "Daily memory is temporarily unavailable.");
        } catch (Exception ignored) { }
        return result;
    }
}
