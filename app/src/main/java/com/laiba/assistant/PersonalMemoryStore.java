package com.laiba.assistant;

import android.util.Log;
import android.util.AtomicFile;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;
import java.util.TimeZone;

public final class PersonalMemoryStore {
    private static final String TAG = "LAIBA_PERSONAL";
    private static final int MAX_MESSAGE_CHARS = 1000;

    private final File personalFile;
    private final File locationFile;

    public PersonalMemoryStore(File appFilesDirectory) {
        File directory = new File(appFilesDirectory, "memory/personal");
        personalFile = new File(directory, "personal.json");
        locationFile = new File(directory, "location.json");
    }

    public synchronized JSONObject saveMessage(String message)
            throws Exception {
        String clean = message == null ? "" : message.trim();
        if (clean.isEmpty()) return result("invalid", "Personal Folder message cannot be empty.");
        if (clean.length() > MAX_MESSAGE_CHARS) {
            return result("invalid", "The complete Personal Folder message must be compressed to 1000 characters or fewer.");
        }
        JSONArray entries = readEntries();
        SimpleDateFormat formatter = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSZ", Locale.US);
        formatter.setTimeZone(TimeZone.getDefault());
        String timestamp = formatter.format(new Date());
        JSONObject item = entries.length() > 0 ? entries.optJSONObject(0) : null;
        if (item == null) item = new JSONObject();
        item.put("timestamp", timestamp);
        item.put("text", clean);
        writeEntries(new JSONArray().put(item));
        JSONObject response = result("saved", "Personal Folder updated.");
        response.put("saved_count", 1);
        response.put("total_count", 1);
        response.put("timestamp", timestamp);
        return response;
    }

    public synchronized JSONObject deleteMessagePart(String target) throws Exception {
        String cleanTarget = target == null ? "" : target.trim();
        if (cleanTarget.isEmpty()) {
            return result("invalid", "A specific saved Personal Folder part is required.");
        }

        JSONArray entries = readEntries();
        JSONObject item = entries.length() > 0 ? entries.optJSONObject(0) : null;
        String current = item == null ? "" : item.optString("text", "").trim();
        if (current.isEmpty()) {
            return result("empty", "Personal Folder is already empty.");
        }

        int first = current.indexOf(cleanTarget);
        if (first < 0) {
            return result("not_found", "The specified text was not found. No data was changed.");
        }
        if (first != current.lastIndexOf(cleanTarget)) {
            return result("ambiguous", "The specified text appears more than once. No data was changed.");
        }
        if (cleanTarget.equals(current)) {
            return result("requires_full_folder_confirmation",
                "This target is the entire Personal Folder. Use the separately confirmed full-folder deletion.");
        }

        String updated = (current.substring(0, first)
            + current.substring(first + cleanTarget.length())).trim();
        while (!updated.isEmpty() && ",;|".indexOf(updated.charAt(0)) >= 0) {
            updated = updated.substring(1).trim();
        }
        while (!updated.isEmpty() && ",;|".indexOf(updated.charAt(updated.length() - 1)) >= 0) {
            updated = updated.substring(0, updated.length() - 1).trim();
        }
        if (updated.isEmpty()) {
            return result("requires_full_folder_confirmation",
                "Removing this part would empty the entire Personal Folder. No data was changed.");
        }

        JSONObject updatedItem = new JSONObject();
        updatedItem.put("timestamp", item.optString("timestamp", ""));
        updatedItem.put("text", updated);
        writeEntries(new JSONArray().put(updatedItem));

        JSONObject response = result("deleted", "Only the specified Personal Folder part was deleted.");
        response.put("remaining_chars", updated.length());
        return response;
    }

    public synchronized JSONObject deleteAllPersonalData() throws Exception {
        JSONArray entries = readEntries();
        int deletedCount = entries.length() > 0 ? 1 : 0;
        writeEntries(new JSONArray());
        JSONObject response = result(deletedCount == 0 ? "empty" : "deleted",
            deletedCount == 0 ? "Personal Folder is already empty." : "Personal Folder cleared.");
        response.put("deleted_count", deletedCount);
        response.put("total_count", 0);
        return response;
    }

    public synchronized String getContext() {
        try {
            JSONArray entries = readEntries();
            if (entries.length() == 0) return "";
            JSONObject item = entries.optJSONObject(0);
            return item == null ? "" : item.optString("text", "").trim();
        } catch (Exception error) {
            Log.e(TAG, "Unable to read Personal Folder", error);
            return "";
        }
    }

    private JSONObject readLocationData() throws Exception {
        AtomicFile atomicFile = new AtomicFile(locationFile);

        try (FileInputStream input = atomicFile.openRead();
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {

            byte[] buffer = new byte[2048];
            int count;

            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }

            return new JSONObject(
                new String(output.toByteArray(), StandardCharsets.UTF_8)
            );
        }
    }

    public synchronized String getSavedLocationContext() {
        try {
            if (!locationFile.exists()) return "";
            return readLocationData().optString("locationContext", "");
        } catch (Exception error) {
            Log.e(TAG, "Unable to read saved device location", error);
            return "";
        }
    }

    public synchronized boolean isInitialLocationAttempted() {
        try {
            if (!locationFile.exists()) return false;
            return readLocationData().optBoolean("initialAttempted", false);
        } catch (Exception error) {
            Log.e(TAG, "Unable to read location attempt status", error);
            return true;
        }
    }

    public synchronized void markInitialLocationAttempted()
            throws Exception {
        writeLocationData(getSavedLocationContext(), true);
    }

    public synchronized void saveLocationContext(String context)
            throws Exception {
        if (context == null || context.trim().isEmpty()) {
            throw new IllegalArgumentException("Location context is empty.");
        }

        writeLocationData(context, true);
    }

    private void writeLocationData(String context, boolean attempted)
            throws Exception {
        File directory = locationFile.getParentFile();

        if (directory == null) {
            throw new IllegalStateException("Personal location directory unavailable.");
        }

        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Cannot create Personal location directory.");
        }

        JSONObject root = new JSONObject();
        root.put("locationContext", context == null ? "" : context);
        root.put("initialAttempted", attempted);
        root.put("updatedAt", System.currentTimeMillis());

        AtomicFile atomicFile = new AtomicFile(locationFile);
        FileOutputStream output = null;

        try {
            output = atomicFile.startWrite();
            output.write(
                root.toString(2).getBytes(StandardCharsets.UTF_8)
            );
            atomicFile.finishWrite(output);
            output = null;

        } catch (Exception error) {
            if (output != null) {
                atomicFile.failWrite(output);
            }
            throw error;
        }
    }

    private JSONArray readEntries() throws Exception {
        if (!personalFile.exists()) {
            return new JSONArray();
        }

        try (FileInputStream input = new FileInputStream(personalFile);
             ByteArrayOutputStream output = new ByteArrayOutputStream()) {

            byte[] buffer = new byte[4096];
            int count;

            while ((count = input.read(buffer)) != -1) {
                output.write(buffer, 0, count);
            }

            JSONObject root = new JSONObject(
                new String(output.toByteArray(), StandardCharsets.UTF_8)
            );

            JSONArray entries = root.optJSONArray("entries");
            if (entries == null) entries = new JSONArray();

            JSONArray normalized = new JSONArray();
            StringBuilder combined = new StringBuilder();
            String timestamp = "";
            boolean hadLegacyNumber = false;
            for (int i = 0; i < entries.length(); i++) {
                JSONObject old = entries.optJSONObject(i);
                if (old == null) continue;
                hadLegacyNumber = hadLegacyNumber || old.has("messageNumber");
                String text = old.optString("text", "").trim();
                if (text.isEmpty()) continue;
                if (combined.length() > 0) combined.append('\n');
                combined.append(text);
                if (timestamp.isEmpty()) timestamp = old.optString("timestamp", "");
            }
            if (combined.length() > 0) {
                JSONObject single = new JSONObject();
                single.put("timestamp", timestamp);
                single.put("text", combined.toString());
                normalized.put(single);
            }
            if (normalized.length() != entries.length() || hadLegacyNumber) writeEntries(normalized);
            return normalized;
        }
    }

    private void writeEntries(JSONArray entries) throws Exception {
        File directory = personalFile.getParentFile();

        if (directory == null) {
            throw new IllegalStateException("Personal Folder directory unavailable.");
        }

        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Cannot create Personal Folder directory.");
        }

        JSONObject root = new JSONObject();
        root.put("version", 1);
        root.put("entries", entries);

        File temporary = new File(directory, "personal.json.tmp");

        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(root.toString(2).getBytes(StandardCharsets.UTF_8));
            output.flush();
            output.getFD().sync();
        }

        if (!temporary.renameTo(personalFile)) {
            if (personalFile.exists() && !personalFile.delete()) {
                throw new IllegalStateException("Cannot replace Personal Folder file.");
            }

            if (!temporary.renameTo(personalFile)) {
                throw new IllegalStateException("Cannot save Personal Folder file.");
            }
        }
    }

    private static JSONObject result(String status, String message)
            throws Exception {
        JSONObject response = new JSONObject();
        response.put("status", status);
        response.put("message", message);
        return response;
    }
}
