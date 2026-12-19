package com.laiba.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** Builds cached Daily Memory pages without truncating matching conversation text. */
public final class MemoryContextBuilder {
    public static final int MAX_PAGE_CHARS = 1000;

    private static final class PageDraft {
        final StringBuilder context = new StringBuilder();
        final JSONArray results = new JSONArray();
    }

    /** Backward-compatible first-page builder. */
    public JSONObject build(JSONObject searchResult) {
        List<JSONObject> pages = buildPages(searchResult);
        return pages.isEmpty() ? errorPage() : pages.get(0);
    }

    /** Creates all pages locally; only one page is later returned to Gemini. */
    public List<JSONObject> buildPages(JSONObject searchResult) {
        List<JSONObject> output = new ArrayList<>();
        try {
            if (searchResult == null) {
                output.add(errorPage());
                return output;
            }

            String status = searchResult.optString("status", "not_found");
            String message = searchResult.optString("message", "");

            if ("ambiguous".equals(status)) {
                output.add(buildAmbiguousPage(searchResult, message));
                return output;
            }

            JSONArray source = searchResult.optJSONArray("results");
            List<PageDraft> drafts = new ArrayList<>();
            PageDraft current = new PageDraft();

            if (source != null) {
                for (int itemIndex = 0; itemIndex < source.length(); itemIndex++) {
                    JSONObject item = source.optJSONObject(itemIndex);
                    if (item == null) continue;

                    String date = item.optString("date", "");
                    String topic = item.optString("topic", "");
                    String text = item.optString("context", "");
                    if (text.isEmpty()) continue;

                    int cursor = 0;
                    int chunkIndex = 0;

                    while (cursor < text.length()) {
                        String header = "[" + date + "] Topic: " + topic
                            + (chunkIndex > 0 ? " (continued)" : "") + "\n";
                        if (header.length() > 140) {
                            header = "[" + date + "]"
                                + (chunkIndex > 0 ? " (continued)" : "") + "\n";
                        }

                        int separatorLength = current.context.length() == 0 ? 0 : 2;
                        int available = MAX_PAGE_CHARS
                            - current.context.length()
                            - separatorLength
                            - header.length();

                        if (available < 1) {
                            if (current.context.length() > 0) {
                                drafts.add(current);
                                current = new PageDraft();
                                continue;
                            }
                            header = "[" + date + "]\n";
                            available = MAX_PAGE_CHARS - header.length();
                        }

                        int end = chooseBoundary(text, cursor, available);
                        if (end <= cursor) {
                            end = Math.min(text.length(), cursor + available);
                        }
                        String fragment = text.substring(cursor, end);

                        if (current.context.length() > 0) {
                            current.context.append("\n\n");
                        }
                        current.context.append(header).append(fragment);

                        JSONObject selected = copyMetadata(item);
                        selected.put("chunk_id", itemIndex + ":" + cursor);
                        selected.put("chunk_index", chunkIndex);
                        selected.put("chunk_offset", cursor);
                        selected.put("chunk_length", fragment.length());
                        current.results.put(selected);

                        cursor = end;
                        chunkIndex++;

                        // A continued record starts on a fresh page so its
                        // chunks are delivered in strict order without overlap.
                        if (cursor < text.length()) {
                            drafts.add(current);
                            current = new PageDraft();
                        }
                    }
                }
            }

            if (current.context.length() > 0 || drafts.isEmpty()) {
                drafts.add(current);
            }

            for (int i = 0; i < drafts.size(); i++) {
                PageDraft draft = drafts.get(i);
                JSONObject page = new JSONObject();
                page.put("status", status);
                page.put("message", message);
                page.put("results", draft.results);
                page.put("choices", new JSONArray());
                page.put("memory_context", draft.context.toString());
                copyStatistics(searchResult, page);
                page.put("page_number", i + 1);
                page.put("total_pages", drafts.size());
                page.put("page_char_limit", MAX_PAGE_CHARS);
                page.put("page_char_count", draft.context.length());
                page.put("has_previous", i > 0);
                page.put("has_more", i + 1 < drafts.size());
                page.put("pagination_policy",
                    "This is one cached page only. Each page contains at most 1000 memory-context characters. " +
                    "Long records are split at paragraph, sentence or word boundaries without truncation. " +
                    "Use navigation=next or navigation=previous to move through this same cached search; never search again for pagination. " +
                    "Do not repeat earlier chunks during forward navigation. Each chunk_id is unique.");
                page.put("context_policy",
                    "Use memory_context as the only source of conversation text. The results array contains metadata and chunk identifiers only; do not expect message text there. Preserve the supplied order. " +
                    "Do not invent missing content. If has_more is true, more cached pages exist; if false, this is the final page.");
                output.add(page);
            }
        } catch (Exception error) {
            output.clear();
            output.add(errorPage());
        }
        return output;
    }

    private JSONObject buildAmbiguousPage(JSONObject source, String message)
            throws Exception {
        JSONArray choices = source.optJSONArray("choices");
        JSONArray selectedChoices = new JSONArray();
        StringBuilder context = new StringBuilder();

        if (choices != null) {
            for (int i = 0; i < choices.length(); i++) {
                JSONObject choice = choices.optJSONObject(i);
                if (choice == null) continue;
                JSONObject selected = new JSONObject();
                selected.put("number", choice.optInt("number", i + 1));
                selected.put("date", choice.optString("date", ""));
                selected.put("topic", choice.optString("topic", ""));
                String summary = choice.optString("summary", "");
                String line = selected.optInt("number") + ". "
                    + selected.optString("date") + " — "
                    + selected.optString("topic") + ": "
                    + summary;
                int extra = line.length() + (context.length() == 0 ? 0 : 1);
                if (context.length() + extra > MAX_PAGE_CHARS) break;
                if (context.length() > 0) context.append("\n");
                context.append(line);
                selectedChoices.put(selected);
            }
        }

        JSONObject page = new JSONObject();
        page.put("status", "ambiguous");
        page.put("message", message);
        page.put("results", new JSONArray());
        page.put("choices", selectedChoices);
        page.put("memory_context", context.toString());
        copyStatistics(source, page);
        page.put("page_number", 1);
        page.put("total_pages", 1);
        page.put("page_char_limit", MAX_PAGE_CHARS);
        page.put("page_char_count", context.length());
        page.put("has_previous", false);
        page.put("has_more", false);
        page.put("pagination_policy",
            "Clarification choices are from the current cached search. Their summary text appears only once in memory_context; the choices array contains identifiers and metadata only. Do not run another search unless the user supplies a clarified new query.");
        page.put("context_policy",
            "Use the numbered choices in memory_context. The choices array is metadata only and intentionally contains no duplicated summary text. Ask which conversation the user means; do not choose one without sufficient evidence.");
        return page;
    }

    private static int chooseBoundary(String text, int start, int maxChars) {
        int hardEnd = Math.min(text.length(), start + Math.max(1, maxChars));
        if (hardEnd >= text.length()) return text.length();

        int paragraph = -1;
        int sentence = -1;
        int whitespace = -1;
        for (int i = start; i < hardEnd; i++) {
            char c = text.charAt(i);
            if (c == '\n' || c == '\r') paragraph = i + 1;
            if (c == '.' || c == '!' || c == '?' || c == '۔' || c == '؟') {
                sentence = i + 1;
            }
            if (Character.isWhitespace(c)) whitespace = i + 1;
        }

        int preferredMinimum = start + Math.max(1, maxChars / 2);
        if (paragraph >= preferredMinimum) return paragraph;
        if (sentence >= preferredMinimum) return sentence;
        if (whitespace > start) return whitespace;
        return hardEnd;
    }

    private static JSONObject copyMetadata(JSONObject item) throws Exception {
        JSONObject selected = new JSONObject();
        String[] keys = {
            "date", "topic", "source", "user_message_count",
            "assistant_message_count", "call_number", "relevance"
        };
        for (String key : keys) {
            if (item.has(key)) selected.put(key, item.get(key));
        }
        return selected;
    }

    private static void copyStatistics(JSONObject source, JSONObject target)
            throws Exception {
        String[] keys = {
            "query_type", "matched_conversations", "user_message_count",
            "assistant_message_count", "total_message_count",
            "first_discussion", "last_discussion", "detailed_query",
            "total_matches"
        };
        for (String key : keys) {
            if (source.has(key)) target.put(key, source.get(key));
        }
    }

    private static JSONObject errorPage() {
        JSONObject page = new JSONObject();
        try {
            page.put("status", "error");
            page.put("message", "Daily memory context preparation failed.");
            page.put("results", new JSONArray());
            page.put("choices", new JSONArray());
            page.put("memory_context", "");
            page.put("page_number", 1);
            page.put("total_pages", 1);
            page.put("page_char_limit", MAX_PAGE_CHARS);
            page.put("page_char_count", 0);
            page.put("has_previous", false);
            page.put("has_more", false);
        } catch (Exception ignored) { }
        return page;
    }
}
