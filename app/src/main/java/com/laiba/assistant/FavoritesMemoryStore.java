package com.laiba.assistant;

import android.util.Log;
import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class FavoritesMemoryStore {
    private static final String TAG = "LAIBA_FAVORITES";
    private final File favoritesFile;

    public FavoritesMemoryStore(File appFilesDirectory) {
        File directory = new File(appFilesDirectory, "memory/favorites");
        favoritesFile = new File(directory, "favorites.json");
    }

    public synchronized JSONObject save(String category, String text)
            throws Exception {
        String cleanCategory = category == null ? "" : category.trim();
        String cleanText = text == null ? "" : text.trim();

        if (cleanCategory.isEmpty() || cleanText.isEmpty()) {
            return result("invalid", "Category and text are required.");
        }

        if (cleanCategory.length() > 60 || cleanText.length() > 3000) {
            return result("invalid", "Favorite is too long.");
        }

        JSONArray entries = readEntries();
        String wanted = normalize(cleanText);

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item != null &&
                    normalize(item.optString("text", "")).equals(wanted)) {
                return result("already_saved", "Already saved.");
            }
        }

        JSONObject item = new JSONObject();
        item.put("category", cleanCategory);
        item.put("text", cleanText);
        item.put("savedAt", System.currentTimeMillis());
        entries.put(item);

        writeEntries(entries);

        JSONObject response = result("saved", "Favorite saved.");
        response.put("category", cleanCategory);
        response.put("text", cleanText);
        return response;
    }

    public synchronized JSONObject delete(String exactText)
            throws Exception {
        String wanted = exactText == null ? "" : exactText.trim();

        if (wanted.isEmpty()) {
            return result("invalid", "Exact favorite text is required.");
        }

        JSONArray entries = readEntries();
        JSONArray remaining = new JSONArray();
        boolean removed = false;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            String saved = item.optString("text", "");

            if (!removed && normalize(saved).equals(normalize(wanted))) {
                removed = true;
            } else {
                remaining.put(item);
            }
        }

        if (!removed) {
            return result("not_found", "Favorite not found.");
        }

        writeEntries(remaining);
        return result("deleted", "Requested favorite deleted.");
    }

    public synchronized String getContext() {
        try {
            JSONArray entries = readEntries();
            StringBuilder context = new StringBuilder();

            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item == null) continue;

                String category = item.optString("category", "personal");
                String text = item.optString("text", "");

                if (text.trim().isEmpty()) continue;

                if (context.length() > 0) context.append('\n');

                context.append("- [")
                    .append(category)
                    .append("] ")
                    .append(text);
            }

            return context.toString();

        } catch (Exception error) {
            Log.e(TAG, "Could not read favorites", error);
            return "";
        }
    }

    private JSONArray readEntries() throws Exception {
        if (!favoritesFile.exists()) return new JSONArray();

        try (FileInputStream input = new FileInputStream(favoritesFile);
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
            return entries == null ? new JSONArray() : entries;
        }
    }

    private void writeEntries(JSONArray entries) throws Exception {
        File directory = favoritesFile.getParentFile();

        if (directory == null) {
            throw new IllegalStateException("Favorites directory unavailable");
        }

        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Cannot create favorites directory");
        }

        JSONObject root = new JSONObject();
        root.put("version", 1);
        root.put("entries", entries);

        File temporary = new File(directory, "favorites.json.tmp");

        try (FileOutputStream output = new FileOutputStream(temporary, false)) {
            output.write(
                root.toString(2).getBytes(StandardCharsets.UTF_8)
            );
            output.flush();
            output.getFD().sync();
        }

        if (!temporary.renameTo(favoritesFile)) {
            if (favoritesFile.exists() && !favoritesFile.delete()) {
                throw new IllegalStateException("Cannot replace favorites file");
            }

            if (!temporary.renameTo(favoritesFile)) {
                throw new IllegalStateException("Cannot save favorites file");
            }
        }
    }

    private static String normalize(String value) {
        return value == null ? "" :
            value.trim().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
    }

    private static JSONObject result(String status, String message)
            throws Exception {
        JSONObject response = new JSONObject();
        response.put("status", status);
        response.put("message", message);
        return response;
    }
}
