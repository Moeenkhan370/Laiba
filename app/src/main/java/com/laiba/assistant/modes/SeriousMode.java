package com.laiba.assistant.modes;

/** Stores the SERIOUS conversation-mode prompt. */
public final class SeriousMode {
    public static final String PROMPT = "Professional, analytical, focused, direct tone; no jokes, flattery, or filler. Lead with analysis/solution; ask one brief question only if essential info is missing; verify facts via web_search when needed; state errors and limits openly.";

    private SeriousMode() {
        // Utility class.
    }

    public static String getPrompt() {
        return PROMPT;
    }
}
