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

    // Only locally matched conversations are sent to Gemini.
    // These are hard limits, not a full-memory export.
    private static final int MAX_RESULTS = 10;
    private static final int MAX_ITEM_CHARS = 5000;
    private static final int MAX_TOTAL_CHARS = 20000;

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

                // Preserve pagination state even when a non-date query
                // legitimately requires clarification.
                String[] paginationKeys = {
                    "page_offset", "page_size", "next_offset",
                    "total_matches", "has_more"
                };

                for (String key : paginationKeys) {
                    if (searchResult.has(key)) {
                        output.put(key, searchResult.get(key));
                    }
                }

                output.put(
                "pagination_policy",
                "Each page contains at most three unique matching conversations. " +
                "When the user asks to continue or tell more, repeat the same " +
                "search query and pass the exact next_offset from this result. " +
                "Do not restart at offset zero. Continue only when asked, and " +
                "stop when has_more is false."
            );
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
                    selected.put("topic", item.optString("topic", ""));
                    selected.put("source", item.optString("source", ""));
                    selected.put("user_message_count",
                        item.optInt("user_message_count", 0));
                    selected.put("assistant_message_count",
                        item.optInt("assistant_message_count", 0));
                    if (item.has("call_number")) {
                        selected.put("call_number", item.optInt("call_number", 0));
                    }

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

                    context.append(heading)
                        .append("Topic: ")
                        .append(item.optString("topic", ""))
                        .append("\\nUser messages: ")
                        .append(item.optInt("user_message_count", 0))
                        .append(", Laiba messages: ")
                        .append(item.optInt("assistant_message_count", 0))
                        .append("\\n")
                        .append(text);
                }
            }

            output.put("status", status);
            output.put("message", message);
            output.put("results", selectedResults);
            output.put("choices", new JSONArray());
            output.put("memory_context", context.toString());
            output.put(
                "pagination_policy",
                "Each page contains at most three unique matching conversations. " +
                "When the user asks to continue or tell more, repeat the same " +
                "search query and pass the exact next_offset from this result. " +
                "Do not restart at offset zero. Continue only when asked, and " +
                "stop when has_more is false."
            );

            // Aggregate statistics describe only matching records.
            String[] statisticKeys = {
                "query_type",
                "matched_conversations",
                "user_message_count",
                "assistant_message_count",
                "total_message_count",
                "first_discussion",
                "last_discussion",
                "has_more",
                "detailed_query",
                "page_offset",
                "page_size",
                "next_offset",
                "total_matches"
            };

            for (String key : statisticKeys) {
                if (searchResult.has(key)) {
                    output.put(key, searchResult.get(key));
                }
            }

            output.put(
                "context_policy",
                "Use only the supplied matching daily-memory context. " +
                "This is a selected subset, never the complete memory folder. " +
                "Explain the discussion in chronological order when dates " +
                "are available. Use the supplied conversation and message " +
                "counts accurately. If has_more is true, explain that more " +
                "matching conversations exist and ask whether the user " +
                "wants another part. Never invent missing details. " +
                "For a continuation request, identify the last recorded " +
                "point and continue only from the available context."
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
