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


    // The latest completed user utterance is used to independently authorize
    // Gemini's mode-switch tool call. Mentions and compliments are not commands.
    private String latestUserUtterance = "";

    public synchronized void recordUserUtterance(String text) {
        latestUserUtterance = text == null ? "" : text.trim();
    }

    /**
     * Consumes the latest user utterance and permits a switch only when it
     * contains both the requested mode and an explicit change command.
     * This deliberately fails closed when the transcript is unavailable.
     */
    public synchronized void clearLatestUserUtterance() {
        latestUserUtterance = "";
    }

    public synchronized boolean consumeExplicitModeSwitchRequest(Mode target) {
        return consumeExplicitModeSwitchRequest(target, "");
    }

    public synchronized boolean consumeExplicitModeSwitchRequest(
            Mode target, String fallbackUtterance) {
        String utterance = latestUserUtterance;
        latestUserUtterance = "";
        if (utterance.isEmpty() && fallbackUtterance != null) {
            utterance = fallbackUtterance.trim();
        }

        if (target == null || utterance.isEmpty()) {
            return false;
        }

        String value = utterance.toLowerCase(java.util.Locale.ROOT)
            .replaceAll("[\\p{Punct}]+", " ")
            .replaceAll("\\s+", " ")
            .trim();

        if (!mentionsMode(value, target)) {
            return false;
        }

        // Explicitly negative instructions must never authorize a switch.
        if (value.matches("(?s).*\\b(?:do not|don't|never|dont)\\b.{0,45}\\b(?:switch|change|set|activate|select)\\b.*")
                || value.matches("(?s).*(?:مت|نہ|نہیں).{0,25}(?:بدل|تبدیل|سوئچ|چلا).*(?:موڈ|mode).*")
                || value.matches("(?s).*\\b(?:mat|nahin|nahi)\\b.{0,35}\\b(?:mode|mood|badal|tabdeel|switch|change)\\b.*")) {
            return false;
        }

        // English and common spoken command forms.
        if (value.matches("(?s).*\\b(?:switch|change|set|activate|select)\\b.{0,65}\\b(?:mode|to|into)\\b.*")
                || value.matches("(?s).*\\b(?:switch|change|set|activate|select)\\s+(?:me\\s+)?(?:to|into)\\b.*")
                || value.matches("(?s).*\\b(?:mode|mood)\\b.{0,45}\\b(?:switch|change|set|activate|select)\\b.*")) {
            return true;
        }

        // Urdu, Hindi and Roman Urdu explicit imperatives.
        if (value.matches("(?s).*(?:موڈ|mode).{0,45}(?:بدل دو|بدل دیں|تبدیل کر دو|تبدیل کریں|کر دو|کر دیں|لگا دو|رکھ دو|میں لے جاؤ|میں لے آؤ).*")
                || value.matches("(?s).*(?:بدل دو|بدل دیں|تبدیل کر دو|تبدیل کریں|لگا دو|رکھ دو).{0,45}(?:موڈ|mode).*")
                || value.matches("(?s).*\\b(?:mode|mood)\\b.{0,45}\\b(?:badal do|badal dein|tabdeel kar do|tabdeel karo|change kar do|laga do|rakh do|mein le jao)\\b.*")
                || value.matches("(?s).*(?:मोड|मूड).{0,35}(?:बदल दो|बदल दीजिए|कर दो|कर दीजिए|चेंज कर दो).*")
                || value.matches("(?s).*(?:बदल दो|बदल दीजिए|चेंज कर दो).{0,35}(?:मोड|मूड).*")) {
            return true;
        }

        // Common Urdu, Hindi and Roman Urdu commands such as
        // "اکڑو موڈ میں سوئچ کریں" and "mode mein switch kar do".
        if (value.matches("(?s).*(?:موڈ|mode).{0,65}(?:سوئچ|تبدیل|بدل|چینج|switch|change|tabdeel|badal|change kar|switch kar).*")
                || value.matches("(?s).*(?:سوئچ|تبدیل|بدل|چینج|switch|change|tabdeel|badal).{0,65}(?:موڈ|mode).*")
                || value.matches("(?s).*(?:मोड|मूड).{0,45}(?:स्विच|चेंज|बदल|परिवर्तन).*")
                || value.matches("(?s).*(?:स्विच|चेंज|बदल|परिवर्तन).{0,45}(?:मोड|मूड).*")
                || value.matches("(?s).*\\b(?:mode|mood)\\b.{0,65}\\b(?:switch(?:\\s+kar)?(?:\\s+(?:do|dein|karo))?|change|tabdeel(?:\\s+kar)?(?:\\s+(?:do|dein|karo))?|badal(?:\\s+(?:do|dein))?).*")
                || value.matches("(?s).*\\b(?:switch|change|tabdeel|badal)\\b.{0,65}\\b(?:mode|mood)\\b.*")) {
            return true;
        }

        // Additional common-language imperative forms.
        return value.matches("(?s).*\\b(?:cambia|cambiar|change|changer|wechsel|wechsle|değiştir|degistir)\\b.{0,65}\\b(?:modo|mode|modus|modu)\\b.*")
            || value.matches("(?s).*(?:غيّر|غير|بدّل|بدل).{0,35}(?:الوضع|النمط|وضع).*")
            || value.matches("(?s).*(?:切换|更改|改变).{0,20}(?:模式).*")
            || value.matches("(?s).*(?:মোড).{0,25}(?:বদলাও|পরিবর্তন করো).*");
    }

    private boolean mentionsMode(String text, Mode mode) {
        switch (mode) {
            case SERIOUS:
                return text.matches("(?s).*\\bserious(?: mode)?\\b.*")
                    || text.contains("سنجیدہ موڈ") || text.contains("سنجیدہ");
            case AKADDU:
                return text.matches("(?s).*\\b(?:akaddu|akkaddu|akadu)(?: mode)?\\b.*")
                    || text.contains("اکڑو") || text.contains("अकड़ू");
            case COMEDY:
                return text.matches("(?s).*\\b(?:comedy|comed(y)? mode|funny mode)\\b.*")
                    || text.contains("کامیڈی") || text.contains("مزاحیہ");
            case GEN_Z_GIRLFRIEND:
                return text.matches("(?s).*\\b(?:gen ?z girlfriend|girlfriend mode|gen ?z mode)\\b.*")
                    || text.contains("جین زی") || text.contains("گرل فرینڈ موڈ");
            case FRIENDS:
                return text.matches("(?s).*\\b(?:friends mode|friend mode|friends)\\b.*")
                    || text.contains("دوستوں والا موڈ") || text.contains("فرینڈز موڈ");
            case NOSTALGIA:
                return text.matches("(?s).*\\b(?:nostalgia|nostalgic mode)\\b.*")
                    || text.contains("یادوں والا موڈ") || text.contains("ناسٹیلجیا");
            default:
                return false;
        }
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
