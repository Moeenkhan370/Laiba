package com.laiba.assistant;

import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;
import java.util.ArrayList;
import java.util.List;
import static org.junit.Assert.*;

public class MemoryContextBuilderTest {
    private final MemoryContextBuilder builder = new MemoryContextBuilder();

    private JSONObject resultWithText(String text) throws Exception {
        JSONObject item = new JSONObject();
        item.put("date", "2026-12-22");
        item.put("topic", "test topic");
        item.put("context", text);
        JSONObject result = new JSONObject();
        result.put("status", "found");
        result.put("message", "ok");
        result.put("results", new JSONArray().put(item));
        return result;
    }

    @Test public void nullInputReturnsStructuredErrorPage() {
        JSONObject page = builder.build(null);
        assertEquals("error", page.optString("status"));
        assertTrue(page.has("memory_context"));
    }

    @Test public void emptyResultsReturnAnEmptyPageNotAnException() throws Exception {
        JSONObject input = new JSONObject();
        input.put("status", "not_found");
        input.put("message", "none");
        input.put("results", new JSONArray());
        JSONObject page = builder.build(input);
        assertEquals("not_found", page.optString("status"));
        assertEquals("", page.optString("memory_context"));
    }

    @Test public void shortRecordStaysCompleteOnOnePage() throws Exception {
        String source = "A complete memory entry with punctuation.";
        JSONObject page = builder.build(resultWithText(source));
        assertEquals(1, page.optInt("total_pages"));
        assertTrue(page.optString("memory_context").contains(source));
        assertTrue(page.optInt("page_char_count") <= MemoryContextBuilder.MAX_PAGE_CHARS);
    }

    @Test public void longRecordSplitsIntoBoundedPagesWithoutLosingCharacters() throws Exception {
        StringBuilder source = new StringBuilder();
        for (int i = 0; i < 2600; i++) source.append((char) ('a' + (i % 26)));
        List<JSONObject> pages = builder.buildPages(resultWithText(source.toString()));
        assertTrue("Long record should produce multiple pages", pages.size() > 1);

        List<JSONObject> chunks = new ArrayList<>();
        for (JSONObject page : pages) {
            assertTrue(page.optInt("page_char_count") <= MemoryContextBuilder.MAX_PAGE_CHARS);
            JSONArray results = page.optJSONArray("results");
            for (int i = 0; results != null && i < results.length(); i++) {
                chunks.add(results.getJSONObject(i));
            }
        }
        int cursor = 0;
        StringBuilder rebuilt = new StringBuilder();
        for (JSONObject chunk : chunks) {
            assertEquals(cursor, chunk.getInt("chunk_offset"));
            int length = chunk.getInt("chunk_length");
            rebuilt.append(source.substring(cursor, cursor + length));
            cursor += length;
        }
        assertEquals(source.length(), cursor);
        assertEquals(source.toString(), rebuilt.toString());
    }

    @Test public void ambiguousStatusIsPreserved() throws Exception {
        JSONObject input = new JSONObject();
        input.put("status", "ambiguous");
        input.put("message", "choose");
        input.put("results", new JSONArray());
        input.put("choices", new JSONArray().put("one").put("two"));
        JSONObject page = builder.build(input);
        assertEquals("ambiguous", page.optString("status"));
        assertTrue(page.has("choices"));
    }

    @Test public void everyPageReportsConsistentNavigationMetadata() throws Exception {
        StringBuilder source = new StringBuilder();
        for (int i = 0; i < 2300; i++) source.append('x');
        List<JSONObject> pages = builder.buildPages(resultWithText(source.toString()));
        for (int i = 0; i < pages.size(); i++) {
            JSONObject page = pages.get(i);
            assertEquals(i + 1, page.optInt("page_number"));
            assertEquals(pages.size(), page.optInt("total_pages"));
            assertEquals(i > 0, page.optBoolean("has_previous"));
            assertEquals(i + 1 < pages.size(), page.optBoolean("has_more"));
        }
    }
}
