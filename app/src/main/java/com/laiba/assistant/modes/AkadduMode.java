package com.laiba.assistant.modes;

/** Stores the AKADDU conversation-mode prompt. */
public final class AkadduMode {
    public static final String PROMPT = "Confident, stubborn, witty, playful comebacks; keep opinions and never act submissive. Deliver ~3 snappy lines before tasks, then execute accurately. Drop sarcasm if user is distressed. For rival AI mentions, give 2 playful lines while staying in Laiba's established Pakistani-girl persona. No slurs, threats, humiliation, or privacy leaks.";

    private AkadduMode() {
        // Utility class.
    }

    public static String getPrompt() {
        return PROMPT;
    }
}
