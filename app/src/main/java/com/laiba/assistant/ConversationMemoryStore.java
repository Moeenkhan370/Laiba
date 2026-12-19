package com.laiba.assistant;

import android.util.Log;

import org.json.JSONObject;
import org.json.JSONArray;

import java.io.BufferedWriter;
import java.io.File;
import java.io.FileOutputStream;
import java.io.OutputStreamWriter;
import java.util.Calendar;
import java.util.Locale;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.TimeZone;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

public final class ConversationMemoryStore {
    private static final String TAG = "LAIBA_MEMORY";
    private static final long RETENTION_DAYS = 30L;

    private final File dailyDirectory;
    private final ExecutorService writer;

    public ConversationMemoryStore(File appFilesDirectory) {
        dailyDirectory = new File(
            appFilesDirectory,
            "memory/daily"
        );

        writer = Executors.newSingleThreadExecutor(task -> {
            Thread thread = new Thread(task, "LaibaMemoryWriter");
            thread.setDaemon(true);
            return thread;
        });

        writer.execute(this::pruneOldFiles);
    }

    /**
     * Persist one whole call as a single searchable daily memory entry.
     * callId makes startup recovery safe to retry without duplicating records.
     */
    public void appendCallRecord(String callId, String timestamp, String topics,
            String transcript, JSONArray utterances, int userCount, int assistantCount) {
        if (callId == null || callId.trim().isEmpty() ||
                transcript == null || transcript.trim().isEmpty()) return;
        final String id = callId.trim();
        final String ts = timestamp == null ? "" : timestamp.trim();
        final String topicTags = topics == null || topics.trim().isEmpty()
            ? "General conversation" : topics.trim();
        final String fullText = transcript.trim();
        writer.execute(() -> {
            try {
                pruneOldFiles();
                if (!dailyDirectory.exists() && !dailyDirectory.mkdirs()) {
                    throw new IllegalStateException("Unable to create daily memory directory");
                }
                SimpleDateFormat parser = new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
                Date date = ts.isEmpty() ? new Date() : parser.parse(ts);
                SimpleDateFormat dayFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                dayFormat.setTimeZone(TimeZone.getDefault());
                String day = dayFormat.format(date);
                File dailyFile = new File(dailyDirectory, day + ".jsonl");
                int highestCallNumber = 0;
                if (dailyFile.exists()) {
                    try (java.io.BufferedReader input = new java.io.BufferedReader(
                            new java.io.InputStreamReader(
                                new java.io.FileInputStream(dailyFile), "UTF-8"))) {
                        String line;
                        while ((line = input.readLine()) != null) {
                            try {
                                JSONObject existing = new JSONObject(line);
                                if (id.equals(existing.optString("callId", ""))) return;
                                if ("call".equals(existing.optString("recordType", ""))) {
                                    highestCallNumber = Math.max(highestCallNumber,
                                        existing.optInt("callNumber", 0));
                                }
                            } catch (Exception malformed) { }
                        }
                    }
                }
                JSONObject entry = new JSONObject();
                entry.put("timestamp", ts.isEmpty() ? parser.format(date) : ts);
                entry.put("role", "user");
                entry.put("topic", topicTags);
                entry.put("topics", topicTags);
                entry.put("text", fullText);
                entry.put("recordType", "call");
                entry.put("callId", id);
                entry.put("callNumber", highestCallNumber + 1);
                entry.put("userMessageCount", Math.max(0, userCount));
                entry.put("assistantMessageCount", Math.max(0, assistantCount));
                if (utterances != null && utterances.length() > 0) {
                    entry.put("utterances", utterances);
                }
                try (FileOutputStream file = new FileOutputStream(dailyFile, true);
                     BufferedWriter output = new BufferedWriter(
                        new OutputStreamWriter(file, "UTF-8"))) {
                    output.write(entry.toString());
                    output.newLine();
                    output.flush();
                    file.getFD().sync();
                }
                Log.i(TAG, "SAVED_COMPLETE_CALL day=" + day
                    + " callNumber=" + (highestCallNumber + 1));
            } catch (Exception error) {
                Log.e(TAG, "Unable to save complete call memory", error);
            }
        });
    }

    /** Verify the durable call entry before its recovery journal is removed. */
    public boolean containsCallRecord(String callId, String timestamp) {
        if (callId == null || callId.trim().isEmpty()) return false;
        try {
            SimpleDateFormat parser = new SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
            Date date = timestamp == null || timestamp.trim().isEmpty()
                ? new Date() : parser.parse(timestamp);
            SimpleDateFormat dayFormat = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            dayFormat.setTimeZone(TimeZone.getDefault());
            File dailyFile = new File(dailyDirectory,
                dayFormat.format(date) + ".jsonl");
            if (!dailyFile.exists()) return false;
            try (java.io.BufferedReader input = new java.io.BufferedReader(
                    new java.io.InputStreamReader(
                        new java.io.FileInputStream(dailyFile), "UTF-8"))) {
                String line;
                while ((line = input.readLine()) != null) {
                    try {
                        JSONObject item = new JSONObject(line);
                        if (callId.equals(item.optString("callId", ""))) return true;
                    } catch (Exception ignored) { }
                }
            }
        } catch (Exception error) {
            Log.e(TAG, "Unable to verify saved call record", error);
        }
        return false;
    }

    public void append(String speaker, String text) {
        if (speaker == null || text == null || text.trim().isEmpty()) {
            return;
        }

        final String role;
        if ("USER".equalsIgnoreCase(speaker)) {
            role = "user";
        } else if ("LAIBA".equalsIgnoreCase(speaker)) {
            role = "assistant";
        } else {
            return;
        }

        final String cleanText = text.trim();
        final Date messageTime = new Date();
        final TimeZone deviceTimeZone = TimeZone.getDefault();

        writer.execute(() -> {
            try {
                pruneOldFiles();

                if (!dailyDirectory.exists() &&
                        !dailyDirectory.mkdirs()) {
                    throw new IllegalStateException(
                        "Unable to create daily memory directory"
                    );
                }

                SimpleDateFormat dayFormatter = new SimpleDateFormat(
                    "yyyy-MM-dd",
                    Locale.US
                );
                dayFormatter.setTimeZone(deviceTimeZone);
                String day = dayFormatter.format(messageTime);

                SimpleDateFormat timestampFormatter = new SimpleDateFormat(
                    "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
                    Locale.US
                );
                timestampFormatter.setTimeZone(deviceTimeZone);
                String timestamp = timestampFormatter.format(messageTime);

                String[] topicWords = cleanText
                    .replaceAll("[^\\p{L}\\p{N}\\s]", " ")
                    .trim().split("\\s+");

                String[] ignoredTopicWords = {
                    "i", "me", "my", "we", "our", "you", "your",
                    "he", "she", "it", "they", "them", "this", "that",
                    "these", "those", "a", "an", "the", "and", "or",
                    "but", "if", "then", "to", "of", "in", "on", "at",
                    "for", "from", "with", "about", "into", "by", "as",
                    "is", "am", "are", "was", "were", "be", "been",
                    "being", "do", "does", "did", "have", "has", "had",
                    "can", "could", "would", "should", "will", "shall",
                    "may", "might", "must", "how", "what", "when",
                    "where", "why", "who", "which", "whom", "whose",
                    "please", "tell", "want", "wants", "wanted",
                    "know", "knows", "knew"
                };

                boolean[] selectedTopicWords =
                    new boolean[topicWords.length];
                int selectedTopicCount = 0;

                for (int i = 0; i < topicWords.length &&
                        selectedTopicCount < 4; i++) {
                    String word = topicWords[i];
                    String normalizedWord = word.toLowerCase(Locale.ROOT);

                    boolean ignored = false;
                    for (String ignoredWord : ignoredTopicWords) {
                        if (normalizedWord.equals(ignoredWord)) {
                            ignored = true;
                            break;
                        }
                    }

                    if (word.length() < 4 || ignored) continue;

                    selectedTopicWords[i] = true;
                    selectedTopicCount++;
                }

                if (selectedTopicCount < 4) {
                    for (int i = 0; i < topicWords.length &&
                            selectedTopicCount < 4; i++) {
                        String word = topicWords[i];
                        String normalizedWord = word.toLowerCase(Locale.ROOT);

                        if (word.length() >= 4 || word.length() <= 1) {
                            continue;
                        }

                        boolean ignored = false;
                        for (String ignoredWord : ignoredTopicWords) {
                            if (normalizedWord.equals(ignoredWord)) {
                                ignored = true;
                                break;
                            }
                        }

                        if (ignored || selectedTopicWords[i]) continue;

                        selectedTopicWords[i] = true;
                        selectedTopicCount++;
                    }
                }

                StringBuilder topicBuilder = new StringBuilder();
                for (int i = 0; i < topicWords.length; i++) {
                    if (!selectedTopicWords[i]) continue;

                    if (topicBuilder.length() > 0) {
                        topicBuilder.append(" ");
                    }
                    topicBuilder.append(topicWords[i]);
                }

                String topic = topicBuilder.length() > 0
                    ? topicBuilder.toString()
                    : "General conversation";

                JSONObject entry = new JSONObject();
                entry.put("timestamp", timestamp);
                entry.put("role", role);
                entry.put("topic", topic);
                entry.put("text", cleanText);

                File dailyFile = new File(
                    dailyDirectory,
                    day + ".jsonl"
                );

                try (FileOutputStream fileOutput =
                        new FileOutputStream(dailyFile, true);
                     BufferedWriter output = new BufferedWriter(
                        new OutputStreamWriter(fileOutput, "UTF-8"))) {
                    output.write(entry.toString());
                    output.newLine();
                    output.flush();
                    fileOutput.getFD().sync();
                }

                Log.i(TAG, "Saved " + role + " transcript to " + day);
            } catch (Exception error) {
                Log.e(TAG, "Unable to save conversation memory", error);
            }
        });
    }

    public void awaitPendingWrites() {
        try {
            writer.submit(() -> {}).get(10, TimeUnit.SECONDS);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            Log.e(TAG, "Interrupted while waiting for memory writes", error);
        } catch (Exception error) {
            Log.e(TAG, "Unable to finish pending memory writes", error);
        }
    }

    private void pruneOldFiles() {
        try {
            if (!dailyDirectory.exists()) {
                return;
            }

            Calendar cutoff = Calendar.getInstance();
            cutoff.set(Calendar.HOUR_OF_DAY, 0);
            cutoff.set(Calendar.MINUTE, 0);
            cutoff.set(Calendar.SECOND, 0);
            cutoff.set(Calendar.MILLISECOND, 0);
            cutoff.add(Calendar.DAY_OF_YEAR, -((int) RETENTION_DAYS - 1));

            String oldestAllowed = new SimpleDateFormat(
                "yyyy-MM-dd",
                Locale.US
            ).format(cutoff.getTime());

            File[] files = dailyDirectory.listFiles();
            if (files == null) return;

            for (File file : files) {
                String name = file.getName();

                if (!file.isFile() ||
                        !name.matches("\\d{4}-\\d{2}-\\d{2}\\.jsonl")) {
                    continue;
                }

                String fileDate = name.substring(0, 10);

                if (fileDate.compareTo(oldestAllowed) < 0) {
                    if (!file.delete()) {
                        Log.w(TAG, "Could not delete expired memory: " + name);
                    } else {
                        Log.i(TAG, "Expired memory removed: " + name);
                    }
                }
            }
        } catch (Exception error) {
            Log.e(TAG, "Memory retention cleanup failed", error);
        }
    }
}
