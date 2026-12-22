package com.laiba.assistant;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/** In-memory page cache for one active Daily Memory search. */
public final class MemoryPaginationCache {
    private String activeQuery = "";
    private final List<JSONObject> pages = new ArrayList<>();
    private int currentPage = -1;

    public synchronized JSONObject start(String query, JSONObject searchResult) {
        pages.clear();
        activeQuery = query == null ? "" : query.trim();
        currentPage = -1;

        List<JSONObject> built = new MemoryContextBuilder().buildPages(searchResult);
        pages.addAll(built);
        if (pages.isEmpty()) return error("No memory pages were produced.");

        currentPage = 0;
        return current("search");
    }

    public synchronized JSONObject navigate(String query, String navigation) {
        if (pages.isEmpty() || currentPage < 0) {
            return error("There is no active cached memory search. Start a new search first.");
        }

        String requestedQuery = query == null ? "" : query.trim();
        if (!requestedQuery.isEmpty() && !activeQuery.equals(requestedQuery)) {
            return error("The query does not match the active cached search. Start a new search for a different question.");
        }

        String action = navigation == null ? "" : navigation.trim().toLowerCase();
        if ("next".equals(action)) {
            if (currentPage + 1 < pages.size()) currentPage++;
        } else if ("previous".equals(action)) {
            if (currentPage > 0) currentPage--;
        } else {
            return error("Invalid pagination action. Use search, next, or previous.");
        }
        return current(action);
    }

    private JSONObject current(String action) {
        try {
            JSONObject result = new JSONObject(pages.get(currentPage).toString());
            result.put("navigation", action);
            result.put("search_query", activeQuery);
            result.put("page_number", currentPage + 1);
            result.put("total_pages", pages.size());
            result.put("has_previous", currentPage > 0);
            result.put("has_more", currentPage + 1 < pages.size());
            result.put("navigation_status", "ok");
            return result;
        } catch (Exception error) {
            return error("Unable to read the cached memory page.");
        }
    }

    private JSONObject error(String message) {
        JSONObject result = new JSONObject();
        try {
            result.put("status", "error");
            result.put("message", message);
            result.put("results", new org.json.JSONArray());
            result.put("memory_context", "");
            result.put("has_previous", false);
            result.put("has_more", false);
            result.put("navigation_status", "error");
        } catch (Exception ignored) { }
        return result;
    }
}
