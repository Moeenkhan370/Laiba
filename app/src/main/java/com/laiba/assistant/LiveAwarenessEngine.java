package com.laiba.assistant;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/** Keeps a small, in-memory transcript window for current-call awareness. */
public final class LiveAwarenessEngine {
    private static final int MAX_MESSAGES = 12;
    private static final int MAX_ENTRY_CHARS = 1500;
    private static final int MAX_CONTEXT_CHARS = 4500;
    private final Deque<String> recentMessages = new ArrayDeque<>();
    private int storedChars;
    private String personalFolderContext = "";

    /** Refreshes persistent Personal Folder data owned by Context Awareness. */
    public synchronized void setPersonalFolderContext(String context) {
        personalFolderContext = context == null ? "" : context.trim();
    }

    public synchronized boolean hasPersonalFolderContext() {
        return !personalFolderContext.isEmpty();
    }

    /**
     * Returns saved Personal Folder data only when Context Awareness is
     * explicitly queried. Proactive awareness continues using buildContext()
     * and therefore never preloads this persistent data.
     */
    public synchronized String buildContextWithPersonalFolder() {
        String conversationContext = buildContext();
        if (personalFolderContext.isEmpty()) return conversationContext;

        String header = "Saved Personal Folder context (persistent across calls; use only when relevant):\\n";
        if (recentMessages.isEmpty()) return header + personalFolderContext;
        return header + personalFolderContext + "\\n\\n" + conversationContext;
    }

    public synchronized void record(String speaker, String text) {
        if (speaker == null || text == null || text.trim().isEmpty()) return;
        String role = "USER".equalsIgnoreCase(speaker) ? "USER" : "LAIBA";
        String clean = text.trim();
        if (clean.length() > MAX_ENTRY_CHARS) clean = clean.substring(0, MAX_ENTRY_CHARS) + "…";
        String entry = role + ": " + clean;
        recentMessages.addLast(entry);
        storedChars += entry.length();
        while (recentMessages.size() > MAX_MESSAGES || storedChars > MAX_CONTEXT_CHARS) {
            String removed = recentMessages.pollFirst();
            if (removed == null) break;
            storedChars -= removed.length();
        }
    }

    public synchronized boolean hasMessages() {
        return !recentMessages.isEmpty();
    }

    public synchronized String buildContext() {
        if (recentMessages.isEmpty()) return "No completed utterances are available in this Live call yet.";
        String header = "Recent completed utterances from this current Live call (oldest to newest):\n";
        List<String> snapshot = new ArrayList<>(recentMessages);
        List<String> selectedNewestFirst = new ArrayList<>();
        int usedChars = header.length();
        for (int i = snapshot.size() - 1; i >= 0; i--) {
            String entry = snapshot.get(i);
            int required = entry.length() + 1;
            if (usedChars + required > MAX_CONTEXT_CHARS) break;
            selectedNewestFirst.add(entry);
            usedChars += required;
        }
        StringBuilder context = new StringBuilder(header);
        for (int i = selectedNewestFirst.size() - 1; i >= 0; i--) {
            context.append(selectedNewestFirst.get(i)).append('\n');
        }
        return context.toString().trim();
    }
}
