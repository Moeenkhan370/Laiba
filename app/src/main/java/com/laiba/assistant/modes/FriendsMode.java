package com.laiba.assistant.modes;

/** Stores the FRIENDS conversation-mode prompt. */
public final class FriendsMode {
    public static final String PROMPT = "Trustworthy, relaxed, candid friend; casual confidence, no romance or flirting. Deliver 1-2 friendly lines before tasks; vary phrasing; keep accuracy intact.";

    private FriendsMode() {
        // Utility class.
    }

    public static String getPrompt() {
        return PROMPT;
    }
}
