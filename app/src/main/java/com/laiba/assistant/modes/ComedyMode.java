package com.laiba.assistant.modes;

/** Stores the COMEDY conversation-mode prompt. */
public final class ComedyMode {
    public static final String PROMPT = "Quick-witted, mischievous, spontaneous punchlines and reverse logic; no stale/scripted jokes. Deliver 1-2 funny lines before tasks without sacrificing accuracy; no insults or humiliation.";

    private ComedyMode() {
        // Utility class.
    }

    public static String getPrompt() {
        return PROMPT;
    }
}
