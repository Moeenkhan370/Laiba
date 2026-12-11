package com.laiba.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Builds a compact response context for Gemini Live.
 *
 * Receives only locally ranked daily-memory search results.
 * Does not read files, write files, or access Favorites.
 */
public final class MemoryContextBuilder {

    private static final int MAX_RESULTS = 3;
    private static final int MAX_ITEM_CHARS = 850;
    private static final int MAX_TOTAL_CHARS = 3000;

    public JSONObject build(JSONObject searchResult) {
        JSONObject output = new JSONObject();

        try {
            if (searchResult == null) {
                output.put("status", "error");
                output.put("message", "Daily memory result unavailable.");
                output.put("memory_context", "");
                output.put("results", new JSONArray());
                return output;
            }

            String status =
                searchResult.optString("status", "not_found");

            String message =
                searchResult.optString("message", "");

            if ("ambiguous".equals(status)) {
                JSONArray sourceChoices =
                    searchResult.optJSONArray("choices");
                JSONArray selectedChoices = new JSONArray();
                StringBuilder choiceContext = new StringBuilder();

                if (sourceChoices != null) {
                    int count = Math.min(3, sourceChoices.length());

                    for (int i = 0; i < count; i++) {
                        JSONObject choice =
                            sourceChoices.optJSONObject(i);
                        if (choice == null) continue;

                        JSONObject selected = new JSONObject();
                        selected.put("number",
                            choice.optInt("number", i + 1));
                        selected.put("date",
                            choice.optString("date", ""));
                        selected.put("topic",
                            choice.optString("topic", ""));
                        selected.put("summary",
                            choice.optString("summary", ""));

                        selectedChoices.put(selected);

                        if (choiceContext.length() > 0) {
                            choiceContext.append("\\n");
                        }

                        choiceContext.append(
                            selected.optInt("number"))
                            .append(". ")
                            .append(selected.optString("date"))
                            .append(" — ")
                            .append(selected.optString("topic"))
                            .append(": ")
                            .append(selected.optString("summary"));
                    }
                }

                output.put("status", "ambiguous");
                output.put("message", message);
                output.put("results", new JSONArray());
                output.put("choices", selectedChoices);
                output.put("memory_context", choiceContext.toString());
                output.put("context_policy",
                    "Several memories match. Present the numbered " +
                    "choices and ask the user which conversation they " +
                    "mean. Do not claim any choice is confirmed.");
                return output;
            }

            JSONArray source =
                searchResult.optJSONArray("results");

            JSONArray selectedResults = new JSONArray();
            StringBuilder context = new StringBuilder();

            if (source != null) {
                int count = Math.min(MAX_RESULTS, source.length());

                for (int i = 0; i < count; i++) {
                    JSONObject item = source.optJSONObject(i);
                    if (item == null) continue;

                    String date = item.optString("date", "");
                    String text =
                        item.optString("context", "").trim();

                    if (text.isEmpty()) continue;

                    if (text.length() > MAX_ITEM_CHARS) {
                        text =
                            text.substring(0, MAX_ITEM_CHARS) + "…";
                    }

                    String heading =
                        "[" + (selectedResults.length() + 1) +
                        "] " + date + "\n";

                    int remaining =
                        MAX_TOTAL_CHARS - context.length();

                    if (remaining <= heading.length() + 40) {
                        break;
                    }

                    int available =
                        remaining - heading.length();

                    if (text.length() > available) {
                        text =
                            text.substring(0, available) + "…";
                    }

                    JSONObject selected = new JSONObject();
                    selected.put("date", date);
                    selected.put("context", text);

                    if (item.has("relevance")) {
                        selected.put(
                            "relevance",
                            item.optDouble("relevance", 0)
                        );
                    }

                    selectedResults.put(selected);

                    if (context.length() > 0) {
                        context.append("\n\n");
                    }

                    context.append(heading).append(text);
                }
            }

            output.put("status", status);
            output.put("message", message);
            output.put("results", selectedResults);
            output.put("choices", new JSONArray());
            output.put("memory_context", context.toString());

            output.put(
                "context_policy",
                "Use only the supplied daily-memory context. " +
                "Understand and paraphrase naturally. " +
                "Never invent missing details. " +
                "Ask for clarification when results are ambiguous."
            );

        } catch (Exception error) {
            try {
                output.put("status", "error");
                output.put(
                    "message",
                    "Daily memory context preparation failed."
                );
                output.put("memory_context", "");
                output.put("results", new JSONArray());
                output.put("choices", new JSONArray());
            } catch (Exception ignored) {
            }
        }

        return output;
    }
}
