package com.laiba.assistant;

import android.content.SharedPreferences;

/** Persistent, user-selectable interval and independent ON/OFF state for the proactive trigger. */
public final class LiveAwarenessSettings {
    private static final String KEY_INTERVAL_SECONDS = "proactive_interval_seconds";
    private static final String KEY_ENABLED = "proactive_trigger_enabled";
    private static final int DEFAULT_SECONDS = 15;
    private static final int MIN_SECONDS = 1;
    private static final int MAX_SECONDS = 86400;
    private final SharedPreferences preferences;

    public LiveAwarenessSettings(SharedPreferences preferences) {
        if (preferences == null) throw new IllegalArgumentException("Preferences are required");
        this.preferences = preferences;
    }

    public boolean isEnabled() {
        return preferences.getBoolean(KEY_ENABLED, false);
    }

    public boolean setEnabled(boolean enabled) {
        return preferences.edit().putBoolean(KEY_ENABLED, enabled).commit();
    }

    public int getIntervalSeconds() {
        int stored = preferences.getInt(KEY_INTERVAL_SECONDS, DEFAULT_SECONDS);
        return isAllowed(stored) ? stored : DEFAULT_SECONDS;
    }

    public boolean setIntervalSeconds(int seconds) {
        if (!isAllowed(seconds)) return false;
        return preferences.edit().putInt(KEY_INTERVAL_SECONDS, seconds).commit();
    }

    private static boolean isAllowed(int seconds) {
        return seconds >= MIN_SECONDS && seconds <= MAX_SECONDS;
    }
}
