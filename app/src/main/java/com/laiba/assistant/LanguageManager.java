package com.laiba.assistant;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Stores Laiba's spoken language and exposes an extensible Asian-language catalog. */
public final class LanguageManager {
    private static final String PREFS = "laiba_language_settings";
    private static final String KEY_LANGUAGE = "response_language";
    private static final String DEFAULT_LANGUAGE = "ur-PK";
    private static final Map<String, String> ASIAN_LANGUAGES = createAsianLanguages();

    private final SharedPreferences preferences;

    public LanguageManager(Context context) {
        if (context == null) throw new IllegalArgumentException("Context is required");
        preferences = context.getApplicationContext()
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized String getLanguageTag() {
        return preferences.getString(KEY_LANGUAGE, DEFAULT_LANGUAGE);
    }

    public synchronized String getLanguageName() {
        return displayName(getLanguageTag());
    }

    /** Accepts any valid BCP-47 tag, so future languages need no code changes. */
    public synchronized String setLanguage(String languageTag) {
        if (languageTag == null) throw new IllegalArgumentException("Language is required");
        String value = languageTag.trim().replace('_', '-');
        if (!value.matches("(?i)[a-z]{2,3}(-[a-z0-9]{2,8})*")) {
            throw new IllegalArgumentException("Invalid BCP-47 language tag");
        }

        Locale locale = Locale.forLanguageTag(value);
        String canonicalTag = locale.toLanguageTag();
        if (locale.getLanguage().isEmpty() || "und".equalsIgnoreCase(canonicalTag)) {
            throw new IllegalArgumentException("Unsupported language tag");
        }

        preferences.edit().putString(KEY_LANGUAGE, canonicalTag).apply();
        return canonicalTag;
    }

    public static Map<String, String> getSupportedAsianLanguages() {
        return ASIAN_LANGUAGES;
    }

    private static String displayName(String tag) {
        String name = Locale.forLanguageTag(tag).getDisplayLanguage(Locale.ENGLISH);
        return name == null || name.trim().isEmpty() ? tag : name;
    }

    private static Map<String, String> createAsianLanguages() {
        String[] tags = {
            "ar", "hy", "az", "bn", "my", "zh", "zh-Hans", "zh-Hant",
            "yue", "nan", "wuu", "dz", "tl", "ka", "gu", "hi", "id",
            "ja", "jv", "kn", "kk", "km", "ko", "ky", "lo", "ms",
            "ml", "mr", "mn", "ne", "or", "ps", "prs", "fa", "pa",
            "pa-Arab", "pa-Guru", "ru", "sa", "sd", "si", "ta", "te",
            "th", "bo", "tr", "tk", "ug", "ur", "uz", "vi", "as",
            "bho", "doi", "ks", "kok", "mai", "mni", "sat", "brx",
            "tcy", "lus", "mzn", "ckb", "ku", "tg", "tt", "ba", "ce",
            "av", "lez", "os", "sah", "tyv", "ab", "xmf", "he", "yi",
            "bal", "brh", "gon", "ctd", "mwr", "raj", "new", "dty",
            "syl", "hmn", "ii", "za", "arc", "syr"
        };
        Map<String, String> languages = new LinkedHashMap<>();
        for (String tag : tags) languages.put(tag, displayName(tag));
        return Collections.unmodifiableMap(languages);
    }
}
