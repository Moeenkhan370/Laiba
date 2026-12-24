package com.laiba.assistant;

import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;

/** Persistent user-owned schedule entries, separate from OS-backed reminders. */
public final class ScheduleStore {
    private static final String TAG = "LAIBA_SCHEDULE";
    private final File scheduleFile;

    public ScheduleStore(File appFilesDirectory) {
        if (appFilesDirectory == null) throw new IllegalArgumentException("App files directory is required");
        scheduleFile = new File(appFilesDirectory, "schedules.json");
    }

    public synchronized JSONObject save(String dateTime, String title, String details) throws Exception {
        String when = dateTime == null ? "" : dateTime.trim();
        String name = title == null ? "" : title.trim();
        String note = details == null ? "" : details.trim();
        if (when.isEmpty() || name.isEmpty()) return result("invalid", "Title and date/time are required.");
        if (when.length() > 160 || name.length() > 180 || note.length() > 2000) {
            return result("invalid", "Schedule details are too long.");
        }
        JSONArray entries = readEntries();
        long id = System.currentTimeMillis() * 1000L;
        while (findIndex(entries, id) >= 0) id++;
        JSONObject item = new JSONObject();
        item.put("id", id);
        item.put("date_time", when);
        item.put("title", name);
        item.put("details", note);
        item.put("created_at", System.currentTimeMillis());
        entries.put(item);
        if (!writeEntries(entries)) return result("error", "Could not save schedules.json.");
        JSONObject response = result("saved", "Schedule saved.");
        response.put("schedule_id", id);
        response.put("title", name);
        response.put("date_time", when);
        return response;
    }

    public synchronized JSONArray search(String query) throws Exception {
        JSONArray matches = new JSONArray();
        if (query == null || query.trim().isEmpty()) return matches;
        MemoryAnalyzer analyzer = new MemoryAnalyzer();
        String specificQuery = query.toLowerCase(java.util.Locale.ROOT)
            .replaceAll("(?iu)\\b(reminders?|schedules?|events?|appointments?|یاددہانی|یاددہانیاں|شیڈول)\\b", " ")
            .trim();
        boolean broadQuery = !analyzer.hasSearchTerms(specificQuery);
        JSONArray entries = readEntries();
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;
            String searchable = item.optString("title", "") + " "
                + item.optString("date_time", "") + " "
                + item.optString("details", "");
            double score = broadQuery ? 1.0 : analyzer.score(query, searchable);
            if (score <= 0.0) continue;
            JSONObject match = new JSONObject(item.toString());
            match.put("type", "schedule");
            match.put("relevance", score);
            matches.put(match);
        }
        return matches;
    }

    public synchronized JSONObject delete(long scheduleId) throws Exception {
        if (scheduleId <= 0L) return result("invalid", "A valid schedule_id is required.");
        JSONArray entries = readEntries();
        int index = findIndex(entries, scheduleId);
        if (index < 0) return result("not_found", "Schedule not found.");
        entries.remove(index);
        if (!writeEntries(entries)) return result("error", "Could not update schedules.json.");
        JSONObject response = result("deleted", "Requested schedule deleted.");
        response.put("schedule_id", scheduleId);
        return response;
    }

    private JSONArray readEntries() {
        if (!scheduleFile.isFile()) return new JSONArray();
        try (FileInputStream input = new FileInputStream(scheduleFile);
             java.io.ByteArrayOutputStream output = new java.io.ByteArrayOutputStream()) {
            byte[] buffer = new byte[4096];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            return new JSONArray(new String(output.toByteArray(), StandardCharsets.UTF_8));
        } catch (Exception error) {
            Log.e(TAG, "Could not read schedules.json", error);
            return new JSONArray();
        }
    }

    private boolean writeEntries(JSONArray entries) {
        File directory = scheduleFile.getParentFile();
        if (directory != null && !directory.exists() && !directory.mkdirs()) return false;
        File temporary = new File(directory, "schedules.json.tmp");
        byte[] data = entries.toString().getBytes(StandardCharsets.UTF_8);
        try (FileOutputStream output = new FileOutputStream(temporary)) {
            output.write(data);
            output.flush();
            output.getFD().sync();
        } catch (Exception error) {
            Log.e(TAG, "Could not write temporary schedules file", error);
            return false;
        }
        if (temporary.renameTo(scheduleFile)) return true;
        try (FileOutputStream output = new FileOutputStream(scheduleFile)) {
            output.write(data);
            output.flush();
            output.getFD().sync();
            return temporary.delete() || !temporary.exists();
        } catch (Exception error) {
            Log.e(TAG, "Could not commit schedules.json", error);
            return false;
        }
    }

    private static int findIndex(JSONArray entries, long id) {
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item != null && item.optLong("id", 0L) == id) return i;
        }
        return -1;
    }

    private static JSONObject result(String status, String message) throws Exception {
        return new JSONObject().put("status", status).put("message", message);
    }
}
