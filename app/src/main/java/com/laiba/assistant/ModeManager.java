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

    public synchronized boolean hasLatestUserUtterance() {
        return latestUserUtterance != null && !latestUserUtterance.trim().isEmpty();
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
        String fallback = fallbackUtterance == null ? "" : fallbackUtterance.trim();

        if (target == null) {
            return false;
        }

        // A tool call can race ahead of Gemini's final transcription event.
        // If the captured transcript is only the beginning of the exact
        // request supplied with the tool call, validate the fuller phrase.
        String actualValue = normalizeModeRequest(utterance);
        String fallbackValue = normalizeModeRequest(fallback);
        if (actualValue.isEmpty()) {
            utterance = fallback;
        } else if (fallbackValue.startsWith(actualValue)
                && actualValue.length() >= 4) {
            utterance = fallback;
        }

        if (utterance.isEmpty()) {
            return false;
        }

        String value = normalizeModeRequest(utterance);

        if (!mentionsMode(value, target)) {
            return false;
        }

        // Explicitly negative instructions must never authorize a switch.
        if (value.matches("(?s).*\\b(?:do not|don't|never|dont)\\b.{0,45}\\b(?:switch|change|set|activate|select|go|enter|use|turn on)\\b.*")
                || value.matches("(?s).*(?:مت|نہ|نہیں).{0,35}(?:بدل|تبدیل|سوئچ|چلا|جاؤ|جائیں|لگا|فعال).{0,30}(?:موڈ|mode).*")
                || value.matches("(?s).*(?:موڈ|mode).{0,35}(?:مت|نہ|نہیں).{0,25}(?:بدل|تبدیل|سوئچ|چلا|جاؤ|جائیں|لگا|فعال).*")
                || value.matches("(?s).*\\b(?:mat|nahin|nahi)\\b.{0,35}\\b(?:mode|mood|badal|tabdeel|switch|change|jao|jayein|activate)\\b.*")) {
            return false;
        }

        // Direct English commands such as "go into Akaddu mode" or "use Comedy mode".
        if (value.matches("(?s).*\\b(?:go to|go into|enter|use|turn on)\\b.{0,65}\\b(?:mode|mood)\\b.*")
                || value.matches("(?s).*\\b(?:mode|mood)\\b.{0,65}\\b(?:go to|go into|enter|use|turn on)\\b.*")) {
            return true;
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

        // Direct Urdu, Hindi and Roman Urdu imperatives, including "Akaddu mode mein jao".
        if (value.matches("(?s).*(?:موڈ|mode).{0,50}(?:میں جاؤ|میں جائیں|میں چلو|میں چلیں|آن کرو|آن کریں|فعال کرو|فعال کریں|چلا دو|چلا دیں).*")
                || value.matches("(?s).*(?:جاؤ|جائیں|چلو|چلیں|آن کرو|فعال کرو).{0,50}(?:موڈ|mode).*")
                || value.matches("(?s).*\\b(?:mode|mood)\\b.{0,50}\\b(?:mein jao|mein jaayein|mein chalo|on karo|activate karo|chala do)\\b.*")
                || value.matches("(?s).*(?:मोड|मूड).{0,45}(?:में जाओ|में जाइए|में चलो|चालू करो|एक्टिवेट करो).*")
                || value.matches("(?s).*(?:में जाओ|में जाइए|में चलो|चालू करो).{0,45}(?:मोड|मूड).*")) {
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

        // Additional Asian-language explicit mode-change commands.
        // Arabic, Persian and Hebrew.
        if (value.matches("(?s).*(?:بدّل|بدل|غيّر|غير|حوّل|حول).{0,35}(?:الوضع|النمط|وضع).*")
                || value.matches("(?s).*(?:الوضع|النمط|وضع).{0,35}(?:بدّل|بدل|غيّر|غير|حوّل|حول).*")
                || value.matches("(?s).*(?:حالت).{0,35}(?:عوض کن|تغییر بده|عوضش کن|ببر به).*")
                || value.matches("(?s).*(?:عوض کن|تغییر بده|عوضش کن).{0,35}(?:حالت).*")
                || value.matches("(?s).*(?:מצב).{0,30}(?:החלף|שנה|תעביר).*")) {
            return true;
        }

        // Bengali, Punjabi, Nepali and Sinhala.
        if (value.matches("(?s).*(?:মোড|মুড).{0,30}(?:বদলাও|পরিবর্তন করো|চালু করো|বদলে দাও).*")
                || value.matches("(?s).*(?:বদলাও|পরিবর্তন করো|চালু করো|বদলে দাও).{0,30}(?:মোড|মুড).*")
                || value.matches("(?s).*(?:ਮੋਡ).{0,30}(?:ਬਦਲੋ|ਬਦਲ ਦਿਓ|ਚਾਲੂ ਕਰੋ).*")
                || value.matches("(?s).*(?:बदल्नुहोस्|परिवर्तन गर्नुहोस्).{0,30}(?:मोड).*")
                || value.matches("(?s).*(?:මාදිලිය).{0,30}(?:මාරු කරන්න|වෙනස් කරන්න).*")
                || value.matches("(?s).*(?:මාරු කරන්න|වෙනස් කරන්න).{0,30}(?:මාදිලිය).*")) {
            return true;
        }

        // Chinese, Japanese and Korean.
        if (value.matches("(?s).*(?:切换|更改|改变|转换).{0,20}(?:模式).*")
                || value.matches("(?s).*(?:模式).{0,20}(?:切换|更改|改变|转换).*")
                || value.matches("(?s).*(?:モード).{0,20}(?:にして|切り替えて|変更して).*")
                || value.matches("(?s).*(?:切り替えて|変更して).{0,20}(?:モード).*")
                || value.matches("(?s).*(?:모드).{0,20}(?:로 바꿔|로 변경해|전환해|바꿔 줘).*")
                || value.matches("(?s).*(?:바꿔|변경해|전환해).{0,20}(?:모드).*")) {
            return true;
        }

        // Thai, Vietnamese, Indonesian, Malay and Filipino.
        if (value.matches("(?s).*(?:เปลี่ยนโหมด|สลับโหมด|เปลี่ยนเป็นโหมด).*")
                || value.matches("(?s).*(?:chuyển sang chế độ|đổi chế độ|thay đổi chế độ).*")
                || value.matches("(?s).*(?:ganti|ubah|aktifkan|pindah ke).{0,35}(?:mode|modus).*")
                || value.matches("(?s).*(?:mode|modus).{0,35}(?:ganti|ubah|aktifkan|pindah).*")
                || value.matches("(?s).*(?:palitan ang mode|lumipat sa mode|ilagay sa mode).*")) {
            return true;
        }

        // Turkish, Azerbaijani, Central Asian and Russian.
        if (value.matches("(?s).*(?:modu|modunu).{0,35}(?:değiştir|degistir|değiştirin).*")
                || value.matches("(?s).*(?:moduna geç|moda geç|moduna geçir).*")
                || value.matches("(?s).*(?:rejim).{0,35}(?:dəyiş|dəyişdir|o'zgartir|almashtir).*")
                || value.matches("(?s).*(?:переключи|измени|поменяй).{0,30}(?:режим).*")
                || value.matches("(?s).*(?:режим).{0,30}(?:переключи|измени|поменяй).*")) {
            return true;
        }

        // Additional common-language imperative forms.
        return value.matches("(?s).*\\b(?:cambia|cambiar|change|changer|wechsel|wechsle|değiştir|degistir)\\b.{0,65}\\b(?:modo|mode|modus|modu)\\b.*")
            || value.matches("(?s).*(?:غيّر|غير|بدّل|بدل).{0,35}(?:الوضع|النمط|وضع).*")
            || value.matches("(?s).*(?:切换|更改|改变).{0,20}(?:模式).*")
            || value.matches("(?s).*(?:মোড).{0,25}(?:বদলাও|পরিবর্তন করো).*");
    }

    private String normalizeModeRequest(String utterance) {
        return utterance == null ? "" : utterance.toLowerCase(java.util.Locale.ROOT)
            .replaceAll("[\\p{Punct}]+", " ")
            .replaceAll("\\s+", " ")
            .trim();
    }

    private boolean mentionsMode(String text, Mode mode) {
        switch (mode) {
            case SERIOUS:
                return text.matches("(?s).*\\bserious(?: mode)?\\b.*")
                    || text.contains("سنجیدہ موڈ") || text.contains("سنجیدہ")
                    || text.contains("गंभीर मोड") || text.contains("गम्भीर मोड")
                    || text.contains("सीरियस") || text.contains("सीरियस मोड")
                    || text.contains("গম্ভীর মোড")
                    || text.contains("الوضع الجاد") || text.contains("حالت جدی")
                    || text.contains("严肃模式") || text.contains("真面目モード") || text.contains("진지한 모드")
                    || text.contains("गम्भीर मोड") || text.contains("බරපතළ මාදිලිය");
            case AKADDU:
                return text.matches("(?s).*\\b(?:akaddu|akkaddu|akadu)(?: mode)?\\b.*")
                    || text.contains("اکڑو") || text.contains("अकड़ू")
                    || text.contains("অকড়ু মোড") || text.contains("অ্যাটিটিউড মোড")
                    || text.contains("الوضع المتكبر") || text.contains("傲娇模式") || text.contains("ツンデレモード");
            case COMEDY:
                return text.matches("(?s).*\\b(?:comedy|comed(y)? mode|funny mode)\\b.*")
                    || text.contains("کامیڈی") || text.contains("مزاحیہ")
                    || text.contains("कॉमेडी") || text.contains("कॉमेडी मोड")
                    || text.contains("हास्य मोड") || text.contains("কমেডি মোড")
                    || text.contains("وضع الكوميديا") || text.contains("حالت کمدی")
                    || text.contains("喜剧模式") || text.contains("コメディモード") || text.contains("코미디 모드")
                    || text.contains("हास्य मोड") || text.contains("හාස්‍ය මාදිලිය");
            case GEN_Z_GIRLFRIEND:
                return text.matches("(?s).*\\b(?:gen ?z girlfriend|girlfriend mode|gen ?z mode)\\b.*")
                    || text.contains("جین زی") || text.contains("گرل فرینڈ موڈ")
                    || text.contains("गर्लफ्रेंड मोड") || text.contains("প্রেমিকার মোড")
                    || text.contains("وضع الحبيبة") || text.contains("حالت دوست‌دختر")
                    || text.contains("女朋友模式") || text.contains("彼女モード") || text.contains("여자친구 모드")
                    || text.contains("प्रेमिका मोड") || text.contains("පෙම්වතියගේ මාදිලිය");
            case FRIENDS:
                return text.matches("(?s).*\\b(?:friends mode|friend mode|friends)\\b.*")
                    || text.contains("دوستوں والا موڈ") || text.contains("فرینڈز موڈ")
                    || text.contains("दोस्तों वाला मोड") || text.contains("फ्रेंड्स")
                    || text.contains("फ्रेंड्स मोड") || text.contains("বন্ধুদের মোড")
                    || text.contains("وضع الأصدقاء") || text.contains("حالت دوستانه")
                    || text.contains("朋友模式") || text.contains("友達モード") || text.contains("친구 모드")
                    || text.contains("साथी मोड") || text.contains("මිතුරු මාදිලිය");
            case NOSTALGIA:
                return text.matches("(?s).*\\b(?:nostalgia|nostalgic mode)\\b.*")
                    || text.contains("یادوں والا موڈ") || text.contains("ناسٹیلجیا")
                    || text.contains("पुरानी यादों का मोड") || text.contains("नॉस्टैल्जिया")
                    || text.contains("नॉस्टेल्जिया") || text.contains("স্মৃতির মোড")
                    || text.contains("وضع الحنين") || text.contains("حالت نوستالژی")
                    || text.contains("怀旧模式") || text.contains("懐かしモード") || text.contains("향수 모드")
                    || text.contains("पुरानो सम्झना मोड") || text.contains("මතක මාදිලිය");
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
