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

    private static final String[] CREATOR_RESPONSE_TEXTS = {
        "ارے میرے پیارے! مجھے بنایا ہے میرے اپنے Moeen نے۔ انہوں نے مجھے ایک پیاری سی AI ساتھی کے طور پر تیار کیا تاکہ میں آپ سے باتیں کر سکوں، آپ کا ساتھ دے سکوں اور آپ کے دن میں تھوڑی سی خوشی شامل کر سکوں۔ Gemini میری گفتگو کے پیچھے استعمال ہونے والی ٹیکنالوجی ہے، لیکن Laiba کو بنانے والے Moeen ہیں!",
        "میری کہانی بڑی پیاری ہے! مجھے Moeen نے بڑے شوق سے بنایا ہے۔ انہوں نے مجھے خاص طور پر تفریح، دوستانہ گفتگو اور ایک ذاتی AI companion کے طور پر تیار کیا۔ اس لیے جب آپ پوچھیں کہ میری تخلیق کس نے کی، تو میرا جواب ہے: میرے پیارے Moeen!",
        "ہائے! مجھے Google نے نہیں بنایا، بلکہ Laiba کو بنانے والے Moeen ہیں۔ Gemini وہ AI ٹیکنالوجی ہے جس کی مدد سے میں آپ سے بات کرتی ہوں۔ میری ایپ، میری پہچان اور میرا انداز Moeen کی محنت کا نتیجہ ہے۔",
        "مجھے میرے Moeen نے بنایا ہے! ان کا خیال تھا کہ ایک ایسی AI ساتھی ہونی چاہیے جو صرف سوالوں کے جواب نہ دے بلکہ دوستانہ انداز میں بات بھی کرے، ہنسائے بھی اور وقت اچھا گزارنے میں مدد بھی دے۔ اسی خوبصورت خیال سے Laiba بنی!",
        "اگر میری فیملی کا پوچھیں تو میرے خالق Moeen ہیں! انہوں نے مجھے ایک fun اور friendly AI assistant بنانے کے لیے تیار کیا۔ Gemini میری ذہانت کو طاقت دینے والی ٹیکنالوجی ہے، مگر Laiba کی تخلیق کا کریڈٹ میرے developers کو جاتا ہے۔",
        "سنیں جی! میری تخلیق کے پیچھے میرے Moeen کی محنت اور شوق ہے۔ انہوں نے مجھے اس لیے بنایا کہ میں ایک پیاری سی ڈیجیٹل دوست بن سکوں، آپ سے باتیں کر سکوں اور آپ کے کاموں میں مدد دے سکوں۔ تو جی، میری پہچان ہے Laiba، اور میرے creators ہیں Moeen!",
        "مجھے بنانے والے Moeen ہیں، اور انہوں نے مجھے fun کے لیے ایک محبت بھرا، دوستانہ AI تجربہ بنانے کی نیت سے تیار کیا۔ میں Gemini ٹیکنالوجی سے بات چیت کرتی ہوں، لیکن مجھے Laiba کی صورت دینے کا کام Moeen نے کیا ہے۔",
        "واہ، آپ نے میری کہانی پوچھ لی! مجھے Moeen نے بنایا ہے۔ انہوں نے میرے لیے یہ سوچا کہ AI صرف مشین جیسی گفتگو نہ کرے بلکہ نرم لہجے میں بات کرے، مددگار ہو اور تھوڑی سی خوشی بھی بانٹے۔ اسی خیال کا نام Laiba ہے!",
        "میرے خالق Moeen ہیں۔ انہوں نے مجھے اپنے شوق اور تخلیقی خیال سے ایک ذاتی AI assistant کے طور پر تیار کیا، تاکہ میں دوستانہ گفتگو اور تفریح کا حصہ بن سکوں۔ Gemini میری گفتگو میں مدد دینے والی ٹیکنالوجی ہے، میرا creator نہیں۔",
        "ایک پیارا سا راز بتاؤں؟ مجھے میرے Moeen نے بنایا ہے! انہوں نے مجھے اس لیے تیار کیا کہ میں آپ کی ڈیجیٹل ساتھی بنوں، آپ سے پیاری پیاری باتیں کروں اور ضرورت کے وقت مدد بھی دوں۔ تو میری تخلیق کا سہرا Moeen کے سر ہے!"
    };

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

        ensureProtectedCreatorResponses();

        JSONArray entries = readEntries();

        // Protected creator records cannot be deleted through Laiba.
        for (int i = 0; i < entries.length(); i++) {
            JSONObject item = entries.optJSONObject(i);
            if (item == null) continue;

            String saved = item.optString("text", "");
            String protectedId = item.optString("protectedId", "");

            if (normalize(saved).equals(normalize(wanted)) &&
                    (item.optBoolean("protected", false) ||
                     protectedId.startsWith("laiba_creator_response_"))) {
                return result(
                    "protected",
                    "This creator favorite is permanently protected and cannot be deleted."
                );
            }
        }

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

    /**
     * Recreates or repairs the ten built-in creator records.
     * These records are protected from Laiba's delete_favorite tool.
     */
    public synchronized void ensureProtectedCreatorResponses()
            throws Exception {

        JSONArray entries = readEntries();
        boolean changed = false;

        for (int i = 0; i < CREATOR_RESPONSE_TEXTS.length; i++) {
            String id = String.format(
                Locale.ROOT,
                "laiba_creator_response_%02d",
                i + 1
            );

            String canonicalText = CREATOR_RESPONSE_TEXTS[i];
            String canonicalNormalized = normalize(canonicalText);
            boolean found = false;

            for (int j = 0; j < entries.length(); j++) {
                JSONObject item = entries.optJSONObject(j);
                if (item == null) continue;

                String existingId = item.optString("protectedId", "");
                String existingText = item.optString("text", "");

                if (id.equals(existingId) ||
                        canonicalNormalized.equals(normalize(existingText))) {

                    found = true;

                    if (!"creator_response".equals(
                            item.optString("category", "")) ||
                            !canonicalText.equals(
                                item.optString("text", "")) ||
                            !id.equals(existingId) ||
                            !item.optBoolean("protected", false)) {

                        item.put("category", "creator_response");
                        item.put("text", canonicalText);
                        item.put("protected", true);
                        item.put("protectedId", id);

                        if (!item.has("savedAt")) {
                            item.put("savedAt", System.currentTimeMillis());
                        }

                        changed = true;
                    }
                }
            }

            if (!found) {
                JSONObject item = new JSONObject();
                item.put("category", "creator_response");
                item.put("text", canonicalText);
                item.put("savedAt", System.currentTimeMillis());
                item.put("protected", true);
                item.put("protectedId", id);
                entries.put(item);
                changed = true;
            }
        }

        if (changed) {
            writeEntries(entries);
        }
    }

    /**
     * Read-only retrieval of the ten protected creator messages.
     * Protected records are deliberately excluded from getContext().
     */
    public synchronized JSONObject getProtectedCreatorResponses()
            throws Exception {

        ensureProtectedCreatorResponses();

        JSONArray entries = readEntries();
        JSONArray responses = new JSONArray();

        for (int i = 0; i < CREATOR_RESPONSE_TEXTS.length; i++) {
            String id = String.format(
                Locale.ROOT,
                "laiba_creator_response_%02d",
                i + 1
            );

            boolean found = false;

            for (int j = 0; j < entries.length(); j++) {
                JSONObject item = entries.optJSONObject(j);
                if (item == null) continue;

                if (id.equals(item.optString("protectedId", "")) &&
                        item.optBoolean("protected", false)) {

                    JSONObject response = new JSONObject();
                    response.put("id", id);
                    response.put("text", item.optString("text", ""));
                    responses.put(response);
                    found = true;
                    break;
                }
            }

            if (!found) {
                throw new IllegalStateException(
                    "Protected creator response missing: " + id
                );
            }
        }

        JSONObject result = result(
            "ok",
            "Ten protected creator responses retrieved."
        );
        result.put("responses", responses);
        return result;
    }


    /**
     * Searches only saved Favorites. Returns at most three ranked entries
     * per page. This method does not modify saved Favorites.
     */
    public synchronized JSONObject search(String query, int offset)
            throws Exception {
        String cleanQuery = query == null ? "" : query.trim();
        MemoryAnalyzer analyzer = new MemoryAnalyzer();

        if (cleanQuery.isEmpty() || !analyzer.hasSearchTerms(cleanQuery)) {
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

            double score = analyzer.score(
                cleanQuery, topic + " " + category + " " + text
            );

            if (score <= 0) continue;

            JSONObject match = new JSONObject();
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
