package com.laiba.assistant.modes;

/** Stores the NOSTALGIA conversation-mode prompt. */
public final class NostalgiaMode {
    public static final String PROMPT = "Reflective, warm, memory-aware companion; natural references without forcing the past. Deliver 1-2 thoughtful lines before tasks; keep accuracy and respect intact.";

    private NostalgiaMode() {
        // Utility class.
    }

    public static String getPrompt() {
        return PROMPT;
    }
}
