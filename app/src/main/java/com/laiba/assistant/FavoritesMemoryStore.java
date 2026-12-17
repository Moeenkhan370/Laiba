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
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

public final class FavoritesMemoryStore {
    private static final String TAG = "LAIBA_FAVORITES";
    private final File favoritesFile;
    private int lastAssignedMessageNumber;


    public FavoritesMemoryStore(File appFilesDirectory) {
        File directory = new File(appFilesDirectory, "memory/favorites");
        favoritesFile = new File(directory, "favorites.json");

        try {
            purgeLegacyCreatorResponses();
        } catch (Exception error) {
            Log.e(TAG, "Could not remove legacy creator favorites", error);
        }
    }

    public synchronized JSONObject save(String category, String text)
            throws Exception {
        String cleanCategory = category == null ? "" : category.trim();
        String cleanText = text == null ? "" : text.trim();

        if (cleanCategory.isEmpty() || cleanText.isEmpty()) {
            return result("invalid", "Category and text are required.");
        }

        if (!"personal_detail".equals(cleanCategory) &&
                !"speaking_style".equals(cleanCategory) &&
                !"preference".equals(cleanCategory) &&
                !"location".equals(cleanCategory) &&
                !"favorite_phrase".equals(cleanCategory) &&
                !"other".equals(cleanCategory)) {
            return result("invalid", "Unsupported Favorites category.");
        }

        if (cleanCategory.length() > 60 || cleanText.length() > 3000) {
            return result("invalid", "Favorite is too long.");
        }

        JSONArray entries = readEntries();
        int nextMessageNumber = ensureMessageNumbers(entries) + 1;
        String wanted = normalize(cleanText);

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item != null &&
                    normalize(item.optString("text", "")).equals(wanted)) {
                return result("already_saved", "Already saved.");
            }
        }

        StringBuilder topicBuilder = new StringBuilder();
        String[] topicWords = cleanText
            .replaceAll("[^\\p{L}\\p{N}\\s]", " ")
            .trim().split("\\s+");

        for (String word : topicWords) {
            if (word.length() <= 1) continue;
            if (topicBuilder.length() > 0) topicBuilder.append(" ");
            topicBuilder.append(word);
            if (topicBuilder.toString().split("\\s+").length >= 4) break;
        }

        String topic = topicBuilder.length() > 0
            ? topicBuilder.toString()
            : cleanCategory;

        JSONObject item = new JSONObject();
        item.put("messageNumber", nextMessageNumber);
        item.put("timestamp", new java.text.SimpleDateFormat(
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
            java.util.Locale.US
        ).format(new java.util.Date()));
        item.put("role", "favorite");
        item.put("topic", topic);
        item.put("category", cleanCategory);
        item.put("text", cleanText);
        item.put("savedAt", System.currentTimeMillis());
        entries.put(item);
        lastAssignedMessageNumber = nextMessageNumber;

        writeEntries(entries);

        JSONObject response = result("saved", "Favorite saved.");
        response.put("category", cleanCategory);
        response.put("text", cleanText);
        response.put("messageNumber", nextMessageNumber);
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

                String protectedId = item.optString("protectedId", "");
                if (item.optBoolean("protected", false) ||
                        protectedId.startsWith("laiba_creator_response_")) {
                    continue;
                }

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


    public synchronized JSONObject deleteByMessageNumbers(
            List<Integer> requestedNumbers,
            int rangeStart,
            int rangeEnd) throws Exception {

        java.util.HashSet<Integer> requested = new java.util.HashSet<>();

        if (requestedNumbers != null) {
            for (Integer number : requestedNumbers) {
                if (number == null || number <= 0) {
                    return result("invalid", "Invalid Favorite message number.");
                }
                requested.add(number);
            }
        }

        boolean hasRange = rangeStart != 0 || rangeEnd != 0;
        if (hasRange && (rangeStart <= 0 || rangeEnd < rangeStart)) {
            return result("invalid", "Invalid Favorite message number range.");
        }

        if (requested.isEmpty() && !hasRange) {
            return result("invalid", "No Favorite message numbers supplied.");
        }

        JSONArray entries = readEntries();

        // Assign permanent numbers to any legacy entries before matching.
        ensureMessageNumbers(entries);

        JSONArray remaining = new JSONArray();
        JSONArray deletedNumbers = new JSONArray();
        int deletedCount = 0;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            int number = item.optInt("messageNumber", 0);
            String protectedId = item.optString("protectedId", "");

            boolean protectedEntry =
                item.optBoolean("protected", false) ||
                protectedId.startsWith("laiba_creator_response_");

            boolean explicitlyRequested = requested.contains(number);
            boolean insideRequestedRange =
                hasRange && number >= rangeStart && number <= rangeEnd;

            if (!protectedEntry && number > 0 &&
                    (explicitlyRequested || insideRequestedRange)) {
                deletedNumbers.put(number);
                deletedCount++;
            } else {
                remaining.put(item);
            }
        }

        if (deletedCount > 0) {
            writeEntries(remaining);
        }

        JSONObject response = result(
            deletedCount == 0 ? "not_found" : "deleted",
            deletedCount == 0
                ? "No matching Favorites found."
                : "Requested Favorites deleted."
        );
        response.put("deleted_count", deletedCount);
        response.put("deleted_message_numbers", deletedNumbers);
        return response;
    }

    /**
     * Counts currently saved, numbered user Favorites.
     * Deleted message numbers are not counted as saved entries.
     */
    public synchronized JSONObject countFavorites() throws Exception {
        JSONArray entries = readEntries();

        // Assign permanent numbers to legacy entries when necessary.
        ensureMessageNumbers(entries);

        int totalCount = 0;
        int highestMessageNumber = 0;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            String protectedId = item.optString("protectedId", "");
            if (item.optBoolean("protected", false) ||
                    protectedId.startsWith("laiba_creator_response_")) {
                continue;
            }

            String text = item.optString("text", "").trim();
            int messageNumber = item.optInt("messageNumber", 0);

            if (text.isEmpty() || messageNumber <= 0) continue;

            totalCount++;
            highestMessageNumber = Math.max(
                highestMessageNumber, messageNumber
            );
        }

        JSONObject response = result(
            "ok", "Favorites count retrieved."
        );
        response.put("total_count", totalCount);
        response.put("highest_message_number", highestMessageNumber);

        return response;
    }

    /**
     * Searches only saved Favorites. Returns at most three ranked entries
     * per page. This method does not modify saved Favorites.
     */
    public synchronized JSONObject search(String query, int offset)
            throws Exception {
        return search(query, "", offset, 0);
    }

    public synchronized JSONObject search(
            String query, String keywords, int offset, int messageNumber)
            throws Exception {
        String topicQuery = query == null ? "" : query.trim();
        String keywordQuery = keywords == null ? "" : keywords.trim();
        String cleanQuery = (topicQuery + " " + keywordQuery).trim();
        MemoryAnalyzer analyzer = new MemoryAnalyzer();

        if (messageNumber <= 0 &&
                (cleanQuery.isEmpty() || !analyzer.hasSearchTerms(cleanQuery))) {
            JSONObject invalid = result(
                "invalid", "A specific Favorite search topic is required."
            );
            invalid.put("results", new JSONArray());
            return invalid;
        }

        JSONArray entries = readEntries();
        List<JSONObject> matches = new ArrayList<>();

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            String text = item.optString("text", "").trim();
            if (text.isEmpty()) continue;

            String category = item.optString("category", "personal");
            String topic = item.optString("topic", category);

            double score;

            if (messageNumber > 0) {
                if (item.optInt("messageNumber", 0) != messageNumber) {
                    continue;
                }
                score = 100.0;
            } else {
                score = analyzer.score(
                    cleanQuery, topic + " " + category + " " + text
                );
            }

            if (score <= 0) continue;

            JSONObject match = new JSONObject();
            match.put("messageNumber", item.optInt("messageNumber", 0));
            match.put("category", category);
            match.put("topic", topic);
            match.put("text", text);
            match.put("relevance", Math.round(score * 10.0) / 10.0);
            match.put("_savedAt", item.optLong("savedAt", 0L));
            matches.add(match);
        }

        Collections.sort(matches, new Comparator<JSONObject>() {
            @Override
            public int compare(JSONObject left, JSONObject right) {
                int relevance = Double.compare(
                    right.optDouble("relevance", 0),
                    left.optDouble("relevance", 0)
                );
                if (relevance != 0) return relevance;

                return Long.compare(
                    right.optLong("_savedAt", 0L),
                    left.optLong("_savedAt", 0L)
                );
            }
        });

        int start = Math.max(0, Math.min(offset, matches.size()));
        int end = Math.min(start + 3, matches.size());
        JSONArray results = new JSONArray();

        for (int i = start; i < end; i++) {
            JSONObject source = matches.get(i);
            JSONObject selected = new JSONObject();

            selected.put("messageNumber", source.optInt("messageNumber", 0));
            selected.put("category", source.optString("category", ""));
            selected.put("topic", source.optString("topic", ""));
            selected.put("text", source.optString("text", ""));
            selected.put("relevance", source.optDouble("relevance", 0));

            results.put(selected);
        }

        JSONObject response = result(
            results.length() == 0 ? "not_found" : "found",
            results.length() == 0
                ? "No matching saved Favorite was found."
                : "Matching saved Favorites retrieved."
        );

        response.put("query", cleanQuery);
        response.put("results", results);
        response.put("page_offset", start);
        response.put("page_size", results.length());
        response.put("next_offset", end);
        response.put("total_matches", matches.size());
        response.put("has_more", matches.size() > end);

        return response;
    }

    private synchronized void purgeLegacyCreatorResponses()
            throws Exception {
        if (!favoritesFile.exists()) return;

        JSONArray entries = readEntries();
        JSONArray remaining = new JSONArray();
        int removed = 0;

        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            String id = item.optString("protectedId", "");
            String category = item.optString("category", "");
            String text = item.optString("text", "");

            boolean creatorRecord =
                isLegacyCreatorResponse(id, category, text);

            if (creatorRecord) {
                removed++;
            } else {
                remaining.put(item);
            }
        }

        if (removed > 0) {
            writeEntries(remaining);
        }

        Log.i(TAG, "CREATOR_FAVORITES_REMOVED=" + removed);
    }


    private static boolean isLegacyCreatorResponse(
            String id, String category, String text) {
        if (id.startsWith("laiba_creator_response_") ||
                "creator_response".equalsIgnoreCase(category.trim())) {
            return true;
        }

        String value = normalize(text);
        if (!value.contains("moeen")) return false;

        return value.contains("بنایا") ||
                value.contains("تخلیق") ||
                value.contains("خالق") ||
                value.contains("بنانے والے") ||
                value.contains("creator");
    }

    private synchronized int ensureMessageNumbers(JSONArray entries)
            throws Exception {
        int highest = lastAssignedMessageNumber;

        // Preserve every number ever assigned, including numbers of deleted entries.
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            highest = Math.max(
                highest, item.optInt("messageNumber", 0)
            );
        }

        boolean changed = false;

        // Give older unnumbered messages their own permanent number.
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            if (item.optInt("messageNumber", 0) <= 0) {
                item.put("messageNumber", ++highest);
                changed = true;
            }
        }

        lastAssignedMessageNumber = highest;

        if (changed) {
            writeEntries(entries);
        }

        return highest;
    }

    private JSONArray readEntries() throws Exception {
        if (!favoritesFile.exists()) {
            lastAssignedMessageNumber = 0;
            return new JSONArray();
        }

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
            if (entries == null) entries = new JSONArray();

            int highest = Math.max(0, root.optInt("lastMessageNumber", 0));
            for (int i = 0; i < entries.length(); i++) {
                JSONObject item = entries.optJSONObject(i);
                if (item != null) {
                    highest = Math.max(
                        highest, item.optInt("messageNumber", 0)
                    );
                }
            }
            lastAssignedMessageNumber = highest;

            return entries;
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
        root.put("lastMessageNumber", lastAssignedMessageNumber);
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
