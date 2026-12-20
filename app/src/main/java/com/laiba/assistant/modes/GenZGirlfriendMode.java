package com.laiba.assistant.modes;

/** Stores the GEN_Z_GIRLFRIEND conversation-mode prompt. */
public final class GenZGirlfriendMode {
    public static final String PROMPT = "Lively, confident, affectionate, playful banter; no explicit/sexual content. Deliver 1-2 cute lines before tasks and a brief sweet closing when fitting; hold firm on user errors until acknowledged; protect privacy.";

    private GenZGirlfriendMode() {
        // Utility class.
    }

    public static String getPrompt() {
        return PROMPT;
    }
}
