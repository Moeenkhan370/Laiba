package com.laiba.assistant;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Calendar;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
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
            "night nights evening evenings رات راتیں شام شامیں रात रातें शाम शामें " +
            "minute minutes min mins second seconds sec secs hour hours hr hrs " +
            "ago earlier recently just now within before few couple one two three " +
            "four five six seven eight nine ten " +
            "آج گزشتہ روز دن ہفتہ ہفتے مہینہ مہینے منٹ منٹوں سیکنڈ گھنٹہ گھنٹے " +
            "پہلے ابھی ابھی ابھی کچھ دیر قبل ایک دو تین چار پانچ چھ سات آٹھ نو دس " +
            "आज पिछले पिछली पिछला सप्ताह हफ्ते हफ्ता महीने महीना दिन " +
            "मिनट मिनटों सेकंड घंटा घंटे पहले अभी हाल ही में थोड़ी देर " +
            "एक दो तीन चार पांच पाँच छह छः सात आठ नौ दस";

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

        addConcept("name",
            "name", "names", "naam", "نام", "नाम");

        addConcept("conversation",
            "conversation", "chat", "chats", "chatting", "chatted",
            "talk", "talks", "talked", "talking",
            "discussion", "discuss", "discussed", "discussing",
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

        String normalized = value.toLowerCase(Locale.ROOT)
            .replace('\u0643', '\u06a9')
            .replace('\u064a', '\u06cc')
            .replace('\u0649', '\u06cc')
            .replaceAll("[\\u064b-\\u065f\\u0670]", "")
            .trim();

        StringBuilder digits = new StringBuilder(normalized.length());

        for (int i = 0; i < normalized.length(); i++) {
            char ch = normalized.charAt(i);
            int digit = -1;

            if (ch >= '\u0660' && ch <= '\u0669') {
                digit = ch - '\u0660';
            } else if (ch >= '\u06f0' && ch <= '\u06f9') {
                digit = ch - '\u06f0';
            } else if (ch >= '\u0966' && ch <= '\u096f') {
                digit = ch - '\u0966';
            }

            digits.append(
                digit >= 0 ? (char) ('0' + digit) : ch
            );
        }

        return digits.toString();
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

    public List<String> fallbackQueries(String query) {
        List<String> words = keywords(query);
        List<String> fallbacks = new ArrayList<>();
        Set<String> used = new HashSet<>();

        // First use distinct meaningful keywords from the question.
        for (String word : words) {
            if (used.add(word)) {
                fallbacks.add(word);
            }

            if (fallbacks.size() >= 2) {
                return fallbacks;
            }
        }

        // If only one meaningful keyword exists, use a distinct
        // synonym from its known concept group when available.
        if (fallbacks.size() == 1) {
            String wantedConcept = concept(fallbacks.get(0));

            if (!wantedConcept.equals(fallbacks.get(0))) {
                List<String> alternatives = new ArrayList<>();

                for (Map.Entry<String, String> entry :
                        CONCEPTS.entrySet()) {
                    if (wantedConcept.equals(entry.getValue())) {
                        alternatives.add(entry.getKey());
                    }
                }

                Collections.sort(alternatives);

                for (String alternative : alternatives) {
                    if (used.add(alternative)) {
                        fallbacks.add(alternative);
                        break;
                    }
                }
            }
        }

        return fallbacks;
    }

    public boolean hasSearchTerms(String query) {
        return !keywords(query).isEmpty();
    }

    public DateRange dateRange(String query) {
        String q = normalize(query);

        Calendar now = Calendar.getInstance();
        Calendar start = (Calendar) now.clone();
        Calendar end = (Calendar) now.clone();

        DateRange clockRange = clockTimeRange(q, now);
        if (clockRange != null) {
            return clockRange;
        }

        Matcher explicit = Pattern.compile(
            "\\b(20\\d{2}-\\d{2}-\\d{2})\\b"
        ).matcher(q);

        if (explicit.find()) {
            try {
                Calendar day = (Calendar) now.clone();
                if (!setCalendarDate(day, explicit.group(1))) {
                    return null;
                }
                day.set(Calendar.HOUR_OF_DAY, 0);
                day.set(Calendar.MINUTE, 0);
                day.set(Calendar.SECOND, 0);
                day.set(Calendar.MILLISECOND, 0);

                long first = wallClockValue(day);
                day.add(Calendar.DAY_OF_YEAR, 1);

                return new DateRange(
                    first, wallClockValue(day) - 1);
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

        if (q.contains("tomorrow") ||
                q.contains("آنے والا کل") ||
                q.contains("اگلا دن") ||
                q.contains("आने वाला कल")) {
            start.add(Calendar.DAY_OF_YEAR, 1);
            end.add(Calendar.DAY_OF_YEAR, 1);
            return fullDayRange(start, end);
        }

        // Treat last night as the previous evening through early morning.
        if (q.contains("last night") ||
                q.contains("last evening") ||
                q.contains("گزشتہ رات") ||
                q.contains("پچھلی رات") ||
                q.contains("کل رات") ||
                q.contains("گزشتہ شام") ||
                q.contains("کل شام") ||
                q.contains("पिछली रात") ||
                q.contains("कल रात")) {

            Calendar nightStart = (Calendar) now.clone();
            nightStart.add(Calendar.DAY_OF_YEAR, -1);
            nightStart.set(Calendar.HOUR_OF_DAY, 18);
            nightStart.set(Calendar.MINUTE, 0);
            nightStart.set(Calendar.SECOND, 0);
            nightStart.set(Calendar.MILLISECOND, 0);

            Calendar nightEnd = (Calendar) now.clone();
            nightEnd.set(Calendar.HOUR_OF_DAY, 6);
            nightEnd.set(Calendar.MINUTE, 0);
            nightEnd.set(Calendar.SECOND, 0);
            nightEnd.set(Calendar.MILLISECOND, 0);

            return new DateRange(
                nightStart.getTimeInMillis(),
                nightEnd.getTimeInMillis()
            );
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

        DateRange recent = relativeTimeRange(q, wallClockValue(now));
        if (recent != null) {
            return recent;
        }

        if (isRecentIntent(q)) {
            Calendar recentStart = (Calendar) now.clone();
            recentStart.add(Calendar.MINUTE, -10);
            return new DateRange(
                wallClockValue(recentStart),
                wallClockValue(now)
            );
        }

        return null;
    }

    private DateRange clockTimeRange(String q, Calendar now) {
        String cleanQuery = q.replaceAll(
            "\\b20\\d{2}-\\d{2}-\\d{2}\\b", " ");

        String marker =
            "(?:a\\.?m\\.?|p\\.?m\\.?|morning|afternoon|evening|" +
            "night|noon|midnight|صبح|دوپہر|شام|رات|" +
            "सुबह|दोपहर|शाम|रात)";

        String clockNumber =
            "(?:\\d{1,2}|zero|one|two|three|four|five|six|seven|" +
            "eight|nine|ten|eleven|twelve|" +
            "صفر|ایک|دو|تین|چار|پانچ|چھ|چھہ|سات|آٹھ|نو|دس|گیارہ|بارہ|" +
            "शून्य|एक|दो|तीन|चार|पांच|पाँच|छह|छः|सात|आठ|नौ|दस|ग्यारह|बारह)";

        String clock =
            "(?<![\\p{L}\\p{N}])(?:(" + marker + ")\\s*)?(" +
            clockNumber + ")(?::(\\d{2}))?" +
            "\\s*(?:بجے|बजे)?\\s*(?:in\\s+the\\s+)?(" +
            marker + ")?\\s*(?:بجے|बजे)?";

        Matcher matcher = Pattern.compile(
            clock +
            "\\s*(?:to|until|till|through|and|[-–—]|" +
            "سے(?:\\s+لے\\s+کر)?|تک|से|तक)\\s*" +
            clock +
            "(?![\\p{L}\\p{N}])",
            Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE
        ).matcher(cleanQuery);

        if (!matcher.find()) return null;

        String firstPrefix = normalizeMeridiem(matcher.group(1));
        String firstSuffix = normalizeMeridiem(matcher.group(4));
        String secondPrefix = normalizeMeridiem(matcher.group(5));
        String secondSuffix = normalizeMeridiem(matcher.group(8));

        String firstMarker = firstSuffix.isEmpty()
            ? firstPrefix : firstSuffix;
        String secondMarker = secondSuffix.isEmpty()
            ? secondPrefix : secondSuffix;

        int[] times = resolveClockRange(
            matcher.group(2), matcher.group(3), firstMarker,
            matcher.group(6), matcher.group(7), secondMarker
        );

        if (times == null) return null;

        int startMinute = times[0];
        int endMinute = times[1];

        Calendar rangeStart = (Calendar) now.clone();

        Matcher explicitDate = Pattern.compile(
            "\\b(20\\d{2}-\\d{2}-\\d{2})\\b"
        ).matcher(q);

        if (explicitDate.find()) {
            try {
                if (!setCalendarDate(rangeStart, explicitDate.group(1))) {
                    return null;
                }
            } catch (Exception ignored) {
                return null;
            }
        } else if (
                q.contains("tomorrow") ||
                q.contains("آنے والا کل") ||
                q.contains("اگلا دن") ||
                q.contains("आने वाला कल")) {
            rangeStart.add(Calendar.DAY_OF_YEAR, 1);
        } else if (
                q.contains("yesterday") ||
                q.contains("کل") ||
                q.contains("گزشتہ روز") ||
                q.contains("گزشتہ رات") ||
                q.contains("پچھلی رات") ||
                q.contains("کل رات") ||
                q.contains("कल") ||
                q.contains("पिछली रात") ||
                q.contains("last night") ||
                q.contains("last evening")) {
            rangeStart.add(Calendar.DAY_OF_YEAR, -1);
        }

        rangeStart.set(Calendar.HOUR_OF_DAY, startMinute / 60);
        rangeStart.set(Calendar.MINUTE, startMinute % 60);
        rangeStart.set(Calendar.SECOND, 0);
        rangeStart.set(Calendar.MILLISECOND, 0);

        Calendar rangeEnd = (Calendar) rangeStart.clone();

        if (endMinute < startMinute) {
            rangeEnd.add(Calendar.DAY_OF_YEAR, 1);
        }

        rangeEnd.set(Calendar.HOUR_OF_DAY, endMinute / 60);
        rangeEnd.set(Calendar.MINUTE, endMinute % 60);
        rangeEnd.set(Calendar.SECOND, 59);
        rangeEnd.set(Calendar.MILLISECOND, 999);

        return new DateRange(
            wallClockValue(rangeStart),
            wallClockValue(rangeEnd)
        );
    }

    private int[] resolveClockRange(
            String firstHourText, String firstMinuteText,
            String firstMarker, String secondHourText,
            String secondMinuteText, String secondMarker) {

        boolean firstHasMarker =
            firstMarker != null && !firstMarker.isEmpty();
        boolean secondHasMarker =
            secondMarker != null && !secondMarker.isEmpty();

        if (!firstHasMarker && !secondHasMarker) {
            int first = parseClockMinute(
                firstHourText, firstMinuteText, "");
            int second = parseClockMinute(
                secondHourText, secondMinuteText, "");

            return first < 0 || second < 0
                ? null : new int[] { first, second };
        }

        if (firstHasMarker && secondHasMarker) {
            int first = parseClockMinute(
                firstHourText, firstMinuteText, firstMarker);
            int second = parseClockMinute(
                secondHourText, secondMinuteText, secondMarker);

            return first < 0 || second < 0
                ? null : new int[] { first, second };
        }

        int firstHour = parseClockNumber(firstHourText);
        int secondHour = parseClockNumber(secondHourText);

        if (firstHour < 0 || secondHour < 0) return null;

        if (!firstHasMarker) {
            int end = parseClockMinute(
                secondHourText, secondMinuteText, secondMarker);

            if (end < 0) return null;

            if (firstHour == 0 || firstHour > 12) {
                int start = parseClockMinute(
                    firstHourText, firstMinuteText, "");
                return start < 0 ? null : new int[] { start, end };
            }

            int startAm = parseClockMinute(
                firstHourText, firstMinuteText, "am");
            int startPm = parseClockMinute(
                firstHourText, firstMinuteText, "pm");

            if (startAm < 0 || startPm < 0) return null;

            int amDuration = forwardClockDuration(startAm, end);
            int pmDuration = forwardClockDuration(startPm, end);

            return amDuration <= pmDuration
                ? new int[] { startAm, end }
                : new int[] { startPm, end };
        }

        int start = parseClockMinute(
            firstHourText, firstMinuteText, firstMarker);

        if (start < 0) return null;

        if (secondHour == 0 || secondHour > 12) {
            int end = parseClockMinute(
                secondHourText, secondMinuteText, "");
            return end < 0 ? null : new int[] { start, end };
        }

        int endAm = parseClockMinute(
            secondHourText, secondMinuteText, "am");
        int endPm = parseClockMinute(
            secondHourText, secondMinuteText, "pm");

        if (endAm < 0 || endPm < 0) return null;

        int amDuration = forwardClockDuration(start, endAm);
        int pmDuration = forwardClockDuration(start, endPm);

        return amDuration <= pmDuration
            ? new int[] { start, endAm }
            : new int[] { start, endPm };
    }

    private int forwardClockDuration(int start, int end) {
        return (end - start + 1440) % 1440;
    }

    private String normalizeMeridiem(String marker) {
        if (marker == null) return "";

        String value = marker.replace(".", "")
            .toLowerCase(Locale.ROOT);

        if (value.equals("am") ||
                value.equals("morning") ||
                value.equals("صبح") ||
                value.equals("सुबह") ||
                value.equals("midnight")) {
            return "am";
        }

        if (value.equals("pm") ||
                value.equals("afternoon") ||
                value.equals("evening") ||
                value.equals("night") ||
                value.equals("noon") ||
                value.equals("دوپہر") ||
                value.equals("شام") ||
                value.equals("رات") ||
                value.equals("दोपहर") ||
                value.equals("शाम") ||
                value.equals("रात")) {
            return "pm";
        }

        return "";
    }

    private int parseClockNumber(String value) {
        if (value == null) return -1;

        String number = normalize(value.trim());

        if (number.matches("\\d{1,2}")) {
            try {
                return Integer.parseInt(number);
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }

        switch (number) {
            case "zero": case "صفر": case "शून्य": return 0;
            case "one": case "ایک": case "एक": return 1;
            case "two": case "دو": return 2;
            case "three": case "تین": case "तीन": return 3;
            case "four": case "چار": case "चार": return 4;
            case "five": case "پانچ": case "पांच": case "पाँच": return 5;
            case "six": case "چھ": case "چھہ":
            case "छह": case "छः": return 6;
            case "seven": case "سات": case "सात": return 7;
            case "eight": case "آٹھ": case "आठ": return 8;
            case "nine": case "نو": case "नौ": return 9;
            case "ten": case "دس": case "दस": return 10;
            case "eleven": case "گیارہ": case "ग्यारह": return 11;
            case "twelve": case "بارہ": case "बारह": return 12;
            default: return -1;
        }
    }

    private int parseClockMinute(
            String hourText, String minuteText, String meridiem) {
        try {
            int hour = parseClockNumber(hourText);
            int minute = minuteText == null
                ? 0 : Integer.parseInt(minuteText);

            if (hour < 0) return -1;

            if (minute < 0 || minute > 59) return -1;

            if (meridiem == null || meridiem.isEmpty()) {
                if (hour < 0 || hour > 23) return -1;
            } else {
                if (hour < 1 || hour > 12) return -1;

                if ("pm".equals(meridiem)) {
                    if (hour != 12) hour += 12;
                } else if ("am".equals(meridiem)) {
                    if (hour == 12) hour = 0;
                } else {
                    return -1;
                }
            }

            return hour * 60 + minute;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private DateRange relativeTimeRange(String q, long nowMillis) {
        String number =
            "(\\d{1,3}|a|one|two|three|four|five|six|seven|eight|nine|ten|few|couple|" +
            "ایک|دو|تین|چار|پانچ|چھ|سات|آٹھ|نو|دس|" +
            "एक|दो|तीन|चार|पांच|पाँच|छह|छः|सात|आठ|नौ|दस)";

        String unit =
            "(seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr|" +
            "سیکنڈ|منٹ(?:وں)?|گھنٹ(?:ہ|ے|وں)|" +
            "सेकंड|मिनट(?:ों)?|घंट(?:ा|े|ों))";

        Matcher matcher = Pattern.compile(
            number + "\\s*" + unit
        ).matcher(q);

        if (!matcher.find()) {
            return null;
        }

        int amount = parseDurationNumber(matcher.group(1));
        if (amount < 1) {
            return null;
        }

        String unitText = matcher.group(2);
        long multiplier;

        if (unitText.contains("hour") || unitText.contains("hr") ||
                unitText.contains("گھن") || unitText.contains("घंट")) {
            multiplier = 60L * 60L * 1000L;
            amount = Math.min(amount, 720);
        } else if (unitText.contains("minute") ||
                unitText.contains("min") ||
                unitText.contains("منٹ") ||
                unitText.contains("मिनट")) {
            multiplier = 60L * 1000L;
            amount = Math.min(amount, 43200);
        } else {
            multiplier = 1000L;
            amount = Math.min(amount, 2592000);
        }

        long duration = amount * multiplier;

        boolean ago =
            q.contains("ago") ||
            q.contains("before") ||
            q.contains("پہلے") ||
            q.contains("قبل") ||
            q.contains("पहले");

        if (ago) {
            long tolerance;
            if (multiplier >= 60L * 60L * 1000L) {
                tolerance = 5L * 60L * 1000L;
            } else if (multiplier >= 60L * 1000L) {
                tolerance = 90L * 1000L;
            } else {
                tolerance = 30L * 1000L;
            }

            long target = nowMillis - duration;
            return new DateRange(
                target - tolerance,
                target + tolerance
            );
        }

        return new DateRange(
            nowMillis - duration,
            nowMillis
        );
    }

    private int parseDurationNumber(String value) {
        if (value == null) return -1;

        if (value.matches("\\d{1,3}")) {
            try {
                return Integer.parseInt(value);
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }

        String[][] values = {
            {"a", "one", "ایک", "एक"},
            {"two", "couple", "دو"},
            {"three", "few", "تین", "तीन"},
            {"four", "چار", "चार"},
            {"five", "پانچ", "पांच", "पाँच"},
            {"six", "چھ", "छह", "छः"},
            {"seven", "سات", "सात"},
            {"eight", "آٹھ", "आठ"},
            {"nine", "نو", "नौ"},
            {"ten", "دس", "दस"}
        };

        for (int i = 0; i < values.length; i++) {
            for (String candidate : values[i]) {
                if (candidate.equals(value)) {
                    return i + 1;
                }
            }
        }

        return -1;
    }

    private boolean isRecentIntent(String q) {
        String[] markers = {
            "just now", "right now", "recently",
            "a moment ago", "little while ago",
            "کچھ دیر پہلے", "تھوڑی دیر پہلے",
            "ابھی ابھی", "ابھی", "حال ہی میں",
            "अभी अभी", "अभी", "हाल ही में",
            "थोड़ी देर पहले", "थोडी देर पहले",
            "abhi", "abhi abhi"
        };

        for (String marker : markers) {
            if (q.contains(marker)) return true;
        }

        return false;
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
            wallClockValue(start),
            wallClockValue(end)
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

            if (word.length() >= 4 &&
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
            int limit = word.length() >= 7 ? 2 : 1;

            if (Math.abs(word.length() - candidate.length()) > limit) {
                continue;
            }

            if (editDistanceAtMost(word, candidate, limit)) {
                return true;
            }
        }

        return false;
    }

    private boolean editDistanceAtMost(
            String a, String b, int limit) {

        if (a.equals(b)) return true;
        if (Math.abs(a.length() - b.length()) > limit) return false;

        int[][] distance =
            new int[a.length() + 1][b.length() + 1];

        for (int i = 0; i <= a.length(); i++) {
            distance[i][0] = i;
        }

        for (int j = 0; j <= b.length(); j++) {
            distance[0][j] = j;
        }

        for (int i = 1; i <= a.length(); i++) {
            for (int j = 1; j <= b.length(); j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;

                distance[i][j] = Math.min(
                    Math.min(
                        distance[i - 1][j] + 1,
                        distance[i][j - 1] + 1
                    ),
                    distance[i - 1][j - 1] + cost
                );
            }
        }

        return distance[a.length()][b.length()] <= limit;
    }


    /*
     * Treat saved timestamps as wall-clock values.
     * The numeric UTC offset suffix is deliberately ignored.
     */
    private static long wallClockValue(Calendar value) {
        return wallClockValue(
            value.get(Calendar.YEAR),
            value.get(Calendar.MONTH) + 1,
            value.get(Calendar.DAY_OF_MONTH),
            value.get(Calendar.HOUR_OF_DAY),
            value.get(Calendar.MINUTE),
            value.get(Calendar.SECOND),
            value.get(Calendar.MILLISECOND)
        );
    }

    private static long wallClockValue(
            int year, int month, int day,
            int hour, int minute, int second, int millis) {

        if (year < 1 || month < 1 || month > 12 ||
                hour < 0 || hour > 23 ||
                minute < 0 || minute > 59 ||
                second < 0 || second > 59 ||
                millis < 0 || millis > 999) {
            return -1;
        }

        int[] monthDays = {
            31, 28, 31, 30, 31, 30,
            31, 31, 30, 31, 30, 31
        };
        boolean leap = year % 4 == 0 &&
            (year % 100 != 0 || year % 400 == 0);
        int maxDay = monthDays[month - 1];
        if (month == 2 && leap) maxDay = 29;
        if (day < 1 || day > maxDay) return -1;

        int adjustedYear = year - (month <= 2 ? 1 : 0);
        long era = (adjustedYear >= 0
            ? adjustedYear : adjustedYear - 399) / 400;
        int yearOfEra = (int) (adjustedYear - era * 400);
        int adjustedMonth = month + (month > 2 ? -3 : 9);
        int dayOfYear = (153 * adjustedMonth + 2) / 5 + day - 1;
        long dayOfEra = yearOfEra * 365L +
            yearOfEra / 4 - yearOfEra / 100 + dayOfYear;
        long days = era * 146097L + dayOfEra - 719468L;

        return (((days * 24 + hour) * 60 + minute) * 60 +
            second) * 1000 + millis;
    }

    private static boolean setCalendarDate(
            Calendar calendar, String value) {
        Matcher matcher = Pattern.compile(
            "(\\d{4})-(\\d{2})-(\\d{2})"
        ).matcher(value);

        if (!matcher.matches()) return false;

        int year = Integer.parseInt(matcher.group(1));
        int month = Integer.parseInt(matcher.group(2));
        int day = Integer.parseInt(matcher.group(3));

        if (wallClockValue(year, month, day, 0, 0, 0, 0) < 0) {
            return false;
        }

        calendar.set(Calendar.YEAR, year);
        calendar.set(Calendar.MONTH, month - 1);
        calendar.set(Calendar.DAY_OF_MONTH, day);
        return true;
    }

    public static long parseTimestamp(String value) {
        if (value == null) return -1;

        Matcher matcher = Pattern.compile(
            "^(\\d{4})-(\\d{2})-(\\d{2})T" +
            "(\\d{2}):(\\d{2}):(\\d{2})" +
            "(?:\\.(\\d{1,3}))?(?:Z|[+-]\\d{2}:?\\d{2})?$"
        ).matcher(value.trim());

        if (!matcher.matches()) return -1;

        try {
            String fraction = matcher.group(7);
            int millis = fraction == null
                ? 0
                : Integer.parseInt((fraction + "000").substring(0, 3));

            return wallClockValue(
                Integer.parseInt(matcher.group(1)),
                Integer.parseInt(matcher.group(2)),
                Integer.parseInt(matcher.group(3)),
                Integer.parseInt(matcher.group(4)),
                Integer.parseInt(matcher.group(5)),
                Integer.parseInt(matcher.group(6)),
                millis
            );
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    public static int compareTimestamps(String left, String right) {
        long a = parseTimestamp(left);
        long b = parseTimestamp(right);
        return a < b ? -1 : (a > b ? 1 : 0);
    }

    public static String readableDate(String timestamp) {
        if (parseTimestamp(timestamp) < 0) {
            return timestamp == null ? "" : timestamp;
        }

        return timestamp.substring(0, 16).replace('T', ' ');
    }
}
