package com.laiba.assistant;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/** Async, read-only retrieval facade for the configurable daily memory reader. */
public final class MemoryRetriever {
    private static final String TAG = "LAIBA_MEMORY_SEARCH";

    // Shared bounded pool: at most three memory searches run at once.
    private static final ExecutorService SEARCH_EXECUTOR =
        Executors.newFixedThreadPool(3, new ThreadFactory() {
            private final AtomicInteger threadNumber = new AtomicInteger();

            @Override
            public Thread newThread(Runnable task) {
                Thread thread = new Thread(
                    task,
                    "LaibaMemorySearch-" + threadNumber.incrementAndGet()
                );
                thread.setDaemon(true);
                return thread;
            }
        });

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
                    // Preserve the original query and the same fallback
                    // queries, but prepare them before starting any search.
                    List<String> searchQueries = new ArrayList<>();
                    searchQueries.add(query);

                    // Pagination remains a single search, exactly as before.
                    if (offset <= 0) {
                        List<String> fallbackQueries =
                            new MemoryAnalyzer().fallbackQueries(query);

                        for (String fallbackQuery : fallbackQueries) {
                            if (MemoryAnalyzer.normalize(fallbackQuery)
                                    .equals(MemoryAnalyzer.normalize(query))) {
                                continue;
                            }

                            searchQueries.add(fallbackQuery);
                        }
                    }

                    JSONObject searchResult;

                    // Avoid executor overhead when there is only one query.
                    if (searchQueries.size() == 1) {
                        searchResult = new MemorySearchEngine().search(
                            records, query, offset);
                    } else {
                        // Run the same searches concurrently against the
                        // same completed, read-only memory record list.
                        List<Future<JSONObject>> tasks = new ArrayList<>();

                        for (int i = 0; i < searchQueries.size(); i++) {
                            final String currentQuery = searchQueries.get(i);
                            final int currentOffset = i == 0 ? offset : 0;

                            tasks.add(SEARCH_EXECUTOR.submit(
                                new Callable<JSONObject>() {
                                    @Override
                                    public JSONObject call() {
                                        return new MemorySearchEngine().search(
                                            records, currentQuery, currentOffset);
                                    }
                                }
                            ));
                        }

                        // Collect and compare in the original query order.
                        // Strictly-greater comparison preserves tie behavior.
                        searchResult = tasks.get(0).get();
                        double bestScore = bestRelevance(searchResult);

                        for (int i = 1; i < tasks.size(); i++) {
                            JSONObject fallbackResult = tasks.get(i).get();
                            double fallbackScore =
                                bestRelevance(fallbackResult);

                            if (fallbackScore > bestScore) {
                                searchResult = fallbackResult;
                                bestScore = fallbackScore;
                            }
                        }
                    }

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
