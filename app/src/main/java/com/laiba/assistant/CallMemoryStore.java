package com.laiba.assistant;

import android.util.Log;
import org.json.JSONObject;
import org.json.JSONArray;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.*;
/** Append-only durable journal for the active Live call. */
public final class CallMemoryStore {
    private static final String TAG = "LAIBA_CALL_MEMORY";
    private final File pendingFile;

    public CallMemoryStore(File appFilesDirectory) {
        pendingFile = new File(appFilesDirectory, "memory/pending/active-call.jsonl");
    }

    public synchronized void beginCall() throws Exception {
        if (pendingFile.exists() && pendingFile.length() > 0) {
            throw new IllegalStateException("An unfinished call journal must be recovered first.");
        }
        File dir = pendingFile.getParentFile();
        if (dir == null || (!dir.exists() && !dir.mkdirs())) {
            throw new IllegalStateException("Unable to create pending call directory.");
        }
        JSONObject header = new JSONObject();
        header.put("type", "start");
        header.put("callId", UUID.randomUUID().toString());
        header.put("startedAt", now());
        appendLine(header);
    }

    public synchronized void append(String speaker, String text) {
        if (speaker == null || text == null || text.trim().isEmpty()) return;
        if (!"USER".equalsIgnoreCase(speaker) && !"LAIBA".equalsIgnoreCase(speaker)) return;
        if (!pendingFile.exists()) {
            Log.w(TAG, "Transcript arrived without an active call journal.");
            return;
        }
        try {
            JSONObject item = new JSONObject();
            item.put("type", "message");
            item.put("role", "USER".equalsIgnoreCase(speaker) ? "USER" : "LAIBA");
            item.put("timestamp", now());
            item.put("text", text.trim());
            appendLine(item);
        } catch (Exception error) {
            Log.e(TAG, "Unable to journal completed call utterance", error);
        }
    }

    public synchronized boolean recoverPendingCall(ConversationMemoryStore store) {
        return finalizePendingCall(store);
    }

    public synchronized boolean finalizePendingCall(ConversationMemoryStore store) {
        if (!pendingFile.exists() || pendingFile.length() == 0) return true;
        if (store == null) return false;
        String callId = "", startedAt = "";
        StringBuilder transcript = new StringBuilder();
        JSONArray utterances = new JSONArray();
        int users = 0, laiba = 0;
        try (BufferedReader in = new BufferedReader(new InputStreamReader(
                new FileInputStream(pendingFile), StandardCharsets.UTF_8))) {
            String line;
            while ((line = in.readLine()) != null) {
                if (line.trim().isEmpty()) continue;
                try {
                    JSONObject item = new JSONObject(line);
                    if ("start".equals(item.optString("type", ""))) {
                        callId = item.optString("callId", callId);
                        startedAt = item.optString("startedAt", startedAt);
                    } else if ("message".equals(item.optString("type", ""))) {
                        String role = item.optString("role", "");
                        String timestamp = item.optString("timestamp", "");
                        String text = item.optString("text", "").trim();
                        if (text.isEmpty()) continue;
                        if (transcript.length() > 0) transcript.append('\n');
                        transcript.append(role).append(": ").append(text);
                        JSONObject utterance = new JSONObject();
                        utterance.put("role", role);
                        utterance.put("timestamp", timestamp);
                        utterance.put("text", text);
                        utterances.put(utterance);
                        if ("USER".equals(role)) users++;
                        if ("LAIBA".equals(role)) laiba++;
                    }
                } catch (Exception malformed) {
                    Log.w(TAG, "Skipping incomplete journal line.");
                }
            }
            if (callId.isEmpty() || transcript.length() == 0) {
                return !pendingFile.exists() || pendingFile.delete();
            }
            String topics = buildTopics(transcript.toString());
            store.appendCallRecord(callId, startedAt, topics, transcript.toString(), utterances, users, laiba);
            store.awaitPendingWrites();
            if (!store.containsCallRecord(callId, startedAt)) {
                Log.e(TAG, "Daily record verification failed; retaining journal.");
                return false;
            }
            boolean removed = pendingFile.delete();
            if (!removed) Log.w(TAG, "Saved call; pending journal cleanup will retry.");
            return removed;
        } catch (Exception error) {
            Log.e(TAG, "Call memory recovery failed; journal retained.", error);
            return false;
        }
    }

    private void appendLine(JSONObject item) throws Exception {
        File dir = pendingFile.getParentFile();
        if (dir == null || (!dir.exists() && !dir.mkdirs())) {
            throw new IllegalStateException("Unable to create call journal directory.");
        }
        try (FileOutputStream file = new FileOutputStream(pendingFile, true);
             BufferedWriter out = new BufferedWriter(new OutputStreamWriter(file, StandardCharsets.UTF_8))) {
            out.write(item.toString());
            out.newLine();
            out.flush();
            file.getFD().sync();
        }
    }

    private static String now() {
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
        fmt.setTimeZone(TimeZone.getDefault());
        return fmt.format(new Date());
    }

    private static String buildTopics(String transcript) {
        String clean = transcript.replaceAll("[^\\p{L}\\p{N}\\s]", " ");
        String[] words = clean.split("\\s+");
        String[] stop = {"USER","LAIBA","hello","hi","salam","assalam","walaikum",
            "السلام","علیکم","وعلیکم","جی","ہاں","نہیں","اچھا","the","and","you",
            "your","that","this","with","from","have","what","when","where","why","how"};
        Map<String,Integer> freq = new LinkedHashMap<>();
        for (String word : words) {
            String w = word.trim();
            if (w.length() < 3) continue;
            boolean skip = false;
            for (String x : stop) if (w.equalsIgnoreCase(x)) { skip = true; break; }
            if (skip) continue;
            String key = w.toLowerCase(Locale.ROOT);
            freq.put(key, freq.containsKey(key) ? freq.get(key) + 1 : 1);
        }
        List<Map.Entry<String,Integer>> ranked = new ArrayList<>(freq.entrySet());
        ranked.sort((a,b) -> Integer.compare(b.getValue(), a.getValue()));
        StringBuilder result = new StringBuilder();
        for (int i=0; i<ranked.size() && i<6; i++) {
            if (result.length()>0) result.append(" | ");
            result.append(ranked.get(i).getKey());
        }
        return result.length()==0 ? "General conversation" : result.toString();
    }
}
