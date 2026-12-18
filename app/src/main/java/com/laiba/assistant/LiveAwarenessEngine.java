package com.laiba.assistant;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * Keeps a small, in-memory transcript window for current-call awareness.
 * It never reads or modifies persistent memory files.
 */
public final class LiveAwarenessEngine {
    private static final int MAX_MESSAGES = 12;
    private static final int MAX_ENTRY_CHARS = 1500;
    private static final int MAX_CONTEXT_CHARS = 4500;

    private final Deque<String> recentMessages = new ArrayDeque<>();
    private int storedChars;

    public synchronized void record(String speaker, String text) {
        if (speaker == null || text == null || text.trim().isEmpty()) {
            return;
        }

        String role = "USER".equalsIgnoreCase(speaker) ? "USER" : "LAIBA";
        String clean = text.trim();
        if (clean.length() > MAX_ENTRY_CHARS) {
            clean = clean.substring(0, MAX_ENTRY_CHARS) + "…";
        }

        String entry = role + ": " + clean;
        recentMessages.addLast(entry);
        storedChars += entry.length();

        while (recentMessages.size() > MAX_MESSAGES ||
                storedChars > MAX_CONTEXT_CHARS) {
            String removed = recentMessages.pollFirst();
            if (removed == null) break;
            storedChars -= removed.length();
        }
    }

    public synchronized String buildContext() {
        if (recentMessages.isEmpty()) {
            return "No completed utterances are available in this Live call yet.";
        }

        StringBuilder context = new StringBuilder(
            "Recent completed utterances from this current Live call (oldest to newest):\n"
        );
        List<String> snapshot = new ArrayList<>(recentMessages);
        for (String entry : snapshot) {
            if (context.length() + entry.length() + 1 > MAX_CONTEXT_CHARS) {
                break;
            }
            context.append(entry).append('\n');
        }
        return context.toString().trim();
    }
}
