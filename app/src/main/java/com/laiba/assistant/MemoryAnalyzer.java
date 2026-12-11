package com.laiba.assistant;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Local multilingual memory-query understanding.
 *
 * Performs date interpretation, stop-word removal,
 * concept expansion, fuzzy matching and relevance scoring.
 *
 * No memory data is sent to Gemini by this class.
 */
public final class MemoryAnalyzer {

    private static final Set<String> STOP = new HashSet<>();
    private static final Map<String, String> CONCEPTS = new HashMap<>();

    static {
        String stopWords =
            "the a an and or but is are was were am be been being " +
            "to of in on at for from with about what when where who how " +
            "did do does tell me show find remember please you your we our " +
            "i my this that it have has had can could would should " +
            "hai hain tha thi the ho kya kab kahan ka ki ke ko se mein " +
            "mera meri mere mujhe aap tum aur hai hain tha thi ko ka ki " +
            "کیا کب کہاں کون کیسے کیوں ہے ہیں تھا تھی تھے کا کی کے کو " +
            "میں سے پر اور یہ وہ آپ تم مجھے میرا میری میرے بتاؤ دکھاؤ " +
            "today yesterday last past previous week weeks month months day days " +
            "آج گزشتہ روز دن ہفتہ ہفتے مہینہ مہینے " +
            "आज पिछले पिछली पिछला सप्ताह हफ्ते हफ्ता महीने महीना दिन";

        for (String word : stopWords.split("\\s+")) {
            STOP.add(word);
        }

        addConcept("project",
            "project", "projects", "app", "application",
            "laiba", "assistant", "پروجیکٹ", "منصوبہ",
            "پراجیکٹ", "परियोजना", "प्रोजेक्ट", "ऐप");

        addConcept("code",
            "code", "coding", "source", "programming",
            "repository", "repo", "github", "git",
            "branch", "commit", "کوڈ", "گٹہب",
            "ریپوزٹری", "برانچ", "कोड", "गिटहब");

        addConcept("memory",
            "memory", "memories", "remember", "remembered",
            "recall", "past", "previous", "earlier",
            "یاد", "یادداشت", "میموری", "پرانی",
            "یادیں", "याद", "याददाश्त", "पुरानी",
            "पहले", "स्मृति");

        addConcept("patch",
            "patch", "patched", "update", "updated",
            "change", "changed", "fix", "fixed",
            "پیچ", "تبدیلی", "تبدیل", "درست",
            "पैच", "बदलाव", "बदला", "सुधार");

        addConcept("audio",
            "audio", "voice", "sound", "microphone",
            "mic", "speaking", "speech", "transcription",
            "transcript", "آواز", "مائیک", "آڈیو",
            "بولنا", "آواز", "आवाज़", "माइक",
            "ऑडियो", "बोलना");

        addConcept("location",
            "location", "place", "address", "city",
            "area", "where", "gps", "لوکیشن",
            "جگہ", "مقام", "شہر", "پتہ",
            "स्थान", "जगह", "शहर", "पता");

        addConcept("search",
            "search", "find", "look", "lookup",
            "retrieve", "query", "تلاش", "ڈھونڈ",
            "معلوم", "کھوج", "खोज", "ढूंढ",
            "पता");

        addConcept("conversation",
            "conversation", "chat", "talk", "discussion",
            "message", "reply", "response", "گفتگو",
            "بات", "باتیں", "پیغام", "جواب",
            "बातचीत", "बात", "संदेश", "जवाब");

        addConcept("safety",
            "safety", "firewall", "policy", "restriction",
            "security", "محفوظ", "حفاظت", "پالیسی",
            "فائر وال", "सुरक्षा", "नीति");

        addConcept("medical",
            "medical", "medicine", "doctor", "health",
            "headache", "panadol", "طبی", "دوائی",
            "ڈاکٹر", "صحت", "سر درد",
            "दवा", "डॉक्टर", "स्वास्थ्य");
    }

    private static void addConcept(
            String concept, String... words) {
        for (String word : words) {
            CONCEPTS.put(normalize(word), concept);
        }
    }

    public static final class DateRange {
        public final long start;
        public final long end;

        DateRange(long start, long end) {
            this.start = start;
            this.end = end;
        }

        public boolean includes(String timestamp) {
            long value = parseTimestamp(timestamp);
            return value >= start && value <= end;
        }
    }

    public static String normalize(String value) {
        if (value == null) return "";

        return value.toLowerCase(Locale.ROOT)
            .replace('\u0643', '\u06a9')
            .replace('\u064a', '\u06cc')
            .replace('\u0649', '\u06cc')
            .replaceAll("[\\u064b-\\u065f\\u0670]", "")
            .trim();
    }

    public List<String> keywords(String query) {
        List<String> result = new ArrayList<>();

        Matcher matcher = Pattern.compile("[\\p{L}\\p{N}]+")
            .matcher(normalize(query));

        while (matcher.find()) {
            String word = matcher.group();

            if (word.length() > 1 && !STOP.contains(word) &&
                    !word.matches("\\d+")) {
                result.add(word);
            }
        }

        return result;
    }

    public boolean hasSearchTerms(String query) {
        return !keywords(query).isEmpty();
    }

    public DateRange dateRange(String query) {
        String q = normalize(query);

        Calendar now = Calendar.getInstance();
        Calendar start = (Calendar) now.clone();
        Calendar end = (Calendar) now.clone();

        Matcher explicit = Pattern.compile(
            "\\b(20\\d{2}-\\d{2}-\\d{2})\\b"
        ).matcher(q);

        if (explicit.find()) {
            try {
                SimpleDateFormat fmt =
                    new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                fmt.setLenient(false);

                Date date = fmt.parse(explicit.group(1));
                if (date != null) {
                    Calendar day = Calendar.getInstance();
                    day.setTime(date);
                    day.set(Calendar.HOUR_OF_DAY, 0);
                    day.set(Calendar.MINUTE, 0);
                    day.set(Calendar.SECOND, 0);
                    day.set(Calendar.MILLISECOND, 0);

                    long first = day.getTimeInMillis();
                    day.add(Calendar.DAY_OF_YEAR, 1);

                    return new DateRange(
                        first, day.getTimeInMillis() - 1);
                }
            } catch (Exception ignored) {
            }
        }

        Matcher lastDays = Pattern.compile(
            "(?:last|past|previous)\\s+(\\d{1,2})\\s+days?"
        ).matcher(q);

        if (lastDays.find()) {
            int days = Math.max(
                1, Math.min(30, Integer.parseInt(lastDays.group(1))));

            start.add(Calendar.DAY_OF_YEAR, -(days - 1));
            return fullDayRange(start, end);
        }

        if (q.contains("yesterday") ||
                q.contains("کل") ||
                q.contains("گزشتہ روز") ||
                q.contains("कल")) {
            start.add(Calendar.DAY_OF_YEAR, -1);
            end.add(Calendar.DAY_OF_YEAR, -1);
            return fullDayRange(start, end);
        }

        if (q.contains("today") ||
                q.contains("آج") ||
                q.contains("आज")) {
            return fullDayRange(start, end);
        }

        if (q.contains("last week") ||
                q.contains("previous week") ||
                q.contains("گزشتہ ہفتہ") ||
                q.contains("پچھلے ہفتے") ||
                q.contains("पिछले सप्ताह") ||
                q.contains("पिछले हफ्ते")) {

            start.set(Calendar.DAY_OF_WEEK,
                start.getFirstDayOfWeek());
            start.add(Calendar.DAY_OF_YEAR, -7);

            end.set(Calendar.DAY_OF_WEEK,
                end.getFirstDayOfWeek());
            end.add(Calendar.DAY_OF_YEAR, -1);

            return fullDayRange(start, end);
        }

        if (q.contains("this week") ||
                q.contains("اس ہفتے") ||
                q.contains("اس ہفتہ") ||
                q.contains("इस सप्ताह")) {

            start.set(Calendar.DAY_OF_WEEK,
                start.getFirstDayOfWeek());

            return fullDayRange(start, end);
        }

        if (q.contains("last month") ||
                q.contains("previous month") ||
                q.contains("گزشتہ مہینہ") ||
                q.contains("پچھلے مہینے") ||
                q.contains("पिछले महीने")) {

            start.add(Calendar.MONTH, -1);
            start.set(Calendar.DAY_OF_MONTH, 1);
            end.set(Calendar.DAY_OF_MONTH, 1);
            end.add(Calendar.MONTH, -1);
            end.set(Calendar.DAY_OF_MONTH,
                end.getActualMaximum(Calendar.DAY_OF_MONTH));

            return fullDayRange(start, end);
        }

        if (q.contains("last 30 days") ||
                q.contains("past 30 days") ||
                q.contains("گزشتہ 30 دن") ||
                q.contains("پچھلے 30 دن") ||
                q.contains("पिछले 30 दिन")) {

            start.add(Calendar.DAY_OF_YEAR, -29);
            return fullDayRange(start, end);
        }

        return null;
    }

    private DateRange fullDayRange(
            Calendar start, Calendar end) {

        start.set(Calendar.HOUR_OF_DAY, 0);
        start.set(Calendar.MINUTE, 0);
        start.set(Calendar.SECOND, 0);
        start.set(Calendar.MILLISECOND, 0);

        end.set(Calendar.HOUR_OF_DAY, 23);
        end.set(Calendar.MINUTE, 59);
        end.set(Calendar.SECOND, 59);
        end.set(Calendar.MILLISECOND, 999);

        return new DateRange(
            start.getTimeInMillis(),
            end.getTimeInMillis()
        );
    }

    private String concept(String word) {
        String found = CONCEPTS.get(normalize(word));
        return found == null ? normalize(word) : found;
    }

    private Set<String> conceptSet(List<String> words) {
        Set<String> result = new HashSet<>();
        for (String word : words) {
            result.add(concept(word));
        }
        return result;
    }

    public double score(String query, String content) {
        if (content == null || content.trim().isEmpty()) return 0;

        List<String> queryWords = keywords(query);
        List<String> contentWords = keywords(content);

        if (queryWords.isEmpty()) return 0;

        Set<String> contentConcepts = conceptSet(contentWords);
        Set<String> queryConcepts = conceptSet(queryWords);

        double score = 0;
        int matched = 0;

        for (String word : queryWords) {
            boolean exact = false;

            for (String candidate : contentWords) {
                if (candidate.equals(word)) {
                    exact = true;
                    break;
                }
            }

            if (exact) {
                score += 4.0;
                matched++;
                continue;
            }

            String wantedConcept = concept(word);

            if (contentConcepts.contains(wantedConcept)) {
                score += 2.8;
                matched++;
                continue;
            }

            if (word.length() >= 5 &&
                    hasFuzzyMatch(word, contentWords)) {
                score += 1.0;
                matched++;
            }
        }

        String normalizedQuery = normalize(query);
        String normalizedContent = normalize(content);

        if (normalizedQuery.length() >= 4 &&
                normalizedContent.contains(normalizedQuery)) {
            score += 5.0;
        }

        if (matched > 0) {
            double coverage =
                (double) matched / queryWords.size();

            score *= (0.65 + 0.35 * coverage);
        }

        if (queryConcepts.size() > 1 &&
                contentConcepts.containsAll(queryConcepts)) {
            score += 2.0;
        }

        return score;
    }

    private boolean hasFuzzyMatch(
            String word, List<String> candidates) {

        for (String candidate : candidates) {
            if (Math.abs(word.length() - candidate.length()) > 1) {
                continue;
            }

            if (editDistanceAtMostOne(word, candidate)) {
                return true;
            }
        }

        return false;
    }

    private boolean editDistanceAtMostOne(
            String a, String b) {

        if (a.equals(b)) return true;
        if (Math.abs(a.length() - b.length()) > 1) return false;

        int i = 0;
        int j = 0;
        int errors = 0;

        while (i < a.length() && j < b.length()) {
            if (a.charAt(i) == b.charAt(j)) {
                i++;
                j++;
            } else {
                if (++errors > 1) return false;

                if (a.length() > b.length()) i++;
                else if (b.length() > a.length()) j++;
                else {
                    i++;
                    j++;
                }
            }
        }

        if (i < a.length() || j < b.length()) errors++;

        return errors <= 1;
    }

    public static long parseTimestamp(String value) {
        if (value == null) return -1;

        String[] formats = {
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ",
            "yyyy-MM-dd'T'HH:mm:ssZ",
            "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
            "yyyy-MM-dd'T'HH:mm:ss'Z'"
        };

        for (String pattern : formats) {
            try {
                SimpleDateFormat fmt =
                    new SimpleDateFormat(pattern, Locale.US);

                fmt.setLenient(false);

                if (pattern.endsWith("'Z'")) {
                    fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
                }

                Date date = fmt.parse(value);

                if (date != null) return date.getTime();

            } catch (Exception ignored) {
            }
        }

        return -1;
    }

    public static String readableDate(String timestamp) {
        long time = parseTimestamp(timestamp);

        if (time < 0) {
            return timestamp == null ? "" : timestamp;
        }

        return new SimpleDateFormat(
            "yyyy-MM-dd HH:mm",
            Locale.getDefault()
        ).format(new Date(time));
    }
}
