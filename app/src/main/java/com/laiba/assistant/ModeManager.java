package com.laiba.assistant;

import android.content.Context;
import android.content.SharedPreferences;

import com.laiba.assistant.modes.SeriousMode;
import com.laiba.assistant.modes.AkadduMode;
import com.laiba.assistant.modes.ComedyMode;
import com.laiba.assistant.modes.GenZGirlfriendMode;
import com.laiba.assistant.modes.FriendsMode;

/**
 * Manages Laiba conversation modes.
 *
 * Temporary selections remain active in the current app process.
 * Permanent selections survive app restarts.
 *
 * Gemini Live integration will be handled separately.
 */
public final class ModeManager {

    public enum Mode {
        NORMAL,
        SERIOUS,
        AKADDU,
        COMEDY,
        GEN_Z_GIRLFRIEND,
        FRIENDS
    }

    private static final String PREFS_NAME =
        "laiba_mode_preferences";

    private static final String KEY_MODE =
        "permanent_mode";

    private static final String KEY_PERMANENT =
        "is_permanent";

    private final SharedPreferences preferences;

    private Mode activeMode;
    private boolean permanent;

    public ModeManager(Context context) {
        if (context == null) {
            throw new IllegalArgumentException(
                "Context cannot be null"
            );
        }

        Context appContext = context.getApplicationContext();

        preferences = appContext.getSharedPreferences(
            PREFS_NAME,
            Context.MODE_PRIVATE
        );

        permanent = preferences.getBoolean(
            KEY_PERMANENT,
            false
        );

        activeMode = permanent
            ? readSavedMode()
            : Mode.NORMAL;

        if (permanent && activeMode == Mode.NORMAL) {
            permanent = false;

            preferences.edit()
                .remove(KEY_MODE)
                .putBoolean(KEY_PERMANENT, false)
                .apply();
        }
    }

    /**
     * Selects a temporary mode.
     * This selection is not restored after app restart.
     */
    public synchronized boolean selectMode(Mode mode) {
        if (mode == null) {
            return false;
        }

        activeMode = mode;
        permanent = false;

        preferences.edit()
            .remove(KEY_MODE)
            .putBoolean(KEY_PERMANENT, false)
            .apply();

        return true;
    }

    /**
     * Selects and permanently saves a mode.
     * The selection is restored after app restart.
     */
    public synchronized boolean selectPermanentMode(Mode mode) {
        if (mode == null) {
            return false;
        }

        activeMode = mode;
        permanent = true;

        preferences.edit()
            .putString(KEY_MODE, mode.name())
            .putBoolean(KEY_PERMANENT, true)
            .apply();

        return true;
    }

    /**
     * Clears permanent selection and returns to Normal Mode.
     */
    public synchronized void clearPermanentMode() {
        activeMode = Mode.NORMAL;
        permanent = false;

        preferences.edit()
            .remove(KEY_MODE)
            .putBoolean(KEY_PERMANENT, false)
            .apply();
    }

    public synchronized Mode getActiveMode() {
        return activeMode;
    }

    public synchronized boolean isPermanentMode() {
        return permanent;
    }

    /**
     * Returns the prompt belonging to the active mode.
     * Normal Mode returns an empty string.
     */
    public synchronized String getActivePrompt() {
        switch (activeMode) {

            case SERIOUS:
                return SeriousMode.getPrompt();

            case AKADDU:
                return AkadduMode.getPrompt();

            case COMEDY:
                return ComedyMode.getPrompt();

            case GEN_Z_GIRLFRIEND:
                return GenZGirlfriendMode.getPrompt();

            case FRIENDS:
                return FriendsMode.getPrompt();

            case NORMAL:
            default:
                return "";
        }
    }

    public synchronized String getActiveModeName() {
        return activeMode.name();
    }

    private Mode readSavedMode() {
        String savedMode = preferences.getString(
            KEY_MODE,
            Mode.NORMAL.name()
        );

        try {
            return Mode.valueOf(savedMode);
        } catch (IllegalArgumentException |
                 NullPointerException error) {
            return Mode.NORMAL;
        }
    }
}
