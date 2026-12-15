package com.laiba.assistant;

import android.content.Context;
import android.content.SharedPreferences;

import com.laiba.assistant.modes.SeriousMode;
import com.laiba.assistant.modes.AkadduMode;
import com.laiba.assistant.modes.ComedyMode;
import com.laiba.assistant.modes.GenZGirlfriendMode;
import com.laiba.assistant.modes.FriendsMode;
import com.laiba.assistant.modes.NostalgiaMode;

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
        SERIOUS,
        AKADDU,
        COMEDY,
        GEN_Z_GIRLFRIEND,
        FRIENDS,
        NOSTALGIA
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
            : Mode.GEN_Z_GIRLFRIEND;

    }

    /**
     * Selects a mode. If permanent mode is already active, the new selection
     * inherits that permanent status and replaces the saved mode. Otherwise,
     * the selection remains temporary for the current app process.
     */
    public synchronized boolean selectMode(Mode mode) {
        if (mode == null) {
            return false;
        }

        activeMode = mode;

        if (permanent) {
            preferences.edit()
                .putString(KEY_MODE, mode.name())
                .putBoolean(KEY_PERMANENT, true)
                .apply();
        } else {
            preferences.edit()
                .remove(KEY_MODE)
                .putBoolean(KEY_PERMANENT, false)
                .apply();
        }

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
     * Clears permanent selection and returns to the default Girlfriend Mode.
     */
    public synchronized void clearPermanentMode() {
        activeMode = Mode.GEN_Z_GIRLFRIEND;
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
     * The default Girlfriend Mode always provides an active prompt.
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

            case NOSTALGIA:
                return NostalgiaMode.getPrompt();

            default:
                return GenZGirlfriendMode.getPrompt();
        }
    }

    public synchronized String getActiveModeName() {
        return activeMode.name();
    }

    private Mode readSavedMode() {
        String savedMode = preferences.getString(
            KEY_MODE,
            Mode.GEN_Z_GIRLFRIEND.name()
        );

        try {
            return Mode.valueOf(savedMode);
        } catch (IllegalArgumentException |
                 NullPointerException error) {
            return Mode.GEN_Z_GIRLFRIEND;
        }
    }
}
