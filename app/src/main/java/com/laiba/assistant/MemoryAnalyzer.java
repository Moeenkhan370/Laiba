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
            "the a an and or but is are was were am pm be been being " +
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
            "एक दो तीन चार पांच पाँच छह छः सात आठ नौ दस " +
            "aik ik ek aur ya yeh woh mein main mera meri mere mujhe " +
            "tum aap apna apni apnay kya kia kyun kahan kab ka ki ke ko se " +
            "guzishta pichla pichlay pichli haftay mahinay pehlay pehle pehlan " +
            "hun hunay ton tak wich vich " +
            "زه ته دا د دې په کې له سره لپاره څه کله څنګه نن پرون سبا " +
            "یو دوه درې څلور پنځه شپږ اووه اته نهه لس یوولس دولس " +
            "تېره تېرو اونۍ میاشت ورځ ورځې ساعت ساعتونه دقیقې ثانیې " +
            "اڄ ڪاله سڀاڻي ڏينهن هفتو مهينو ڪلاڪ منٽ سيڪنڊ";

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

        // Cross-language concept matching: English, Urdu, Roman Urdu,
        // Pashto (Pathani) and Saraiki vocabulary.
        addConcept("project", "app", "software", "program",
            "ایپ", "سافٹ ویئر", "پروگرام", "اپلیکیشن", "پروژه", "پروګرام");
        addConcept("code", "kod", "coding", "git hub", "repo",
            "کوڈنگ", "سورس", "گٹ", "کمٹ", "شاخ",
            "کوډ", "ګیټ", "څانګه", "سرچینه");
        addConcept("memory", "yaad", "yaadein", "yaadain", "yaadash",
            "yaad-dasht", "purani baat", "pichli baat",
            "یاد رکھنا", "یاد کرو", "پچھلی گفتگو", "پچھلی بات",
            "پخوانی", "یادونه", "پخوانۍ خبرې", "یاد ساتل", "پرانیاں گالھاں");
        addConcept("patch", "tabdeeli", "tabdeel", "durust", "theek",
            "islah", "بدلاو", "سدھار", "درستگی", "سمون", "بدلون");
        addConcept("audio", "awaz", "aawaz", "bolna", "sunna",
            "آوازاں", "بولی", "ٻول", "غږ", "غږول", "غږیز");
        addConcept("location", "jagah", "maqam", "shehar", "pata",
            "kithay", "kithe", "تھاں", "ځای", "پته", "ښار");
        addConcept("search", "talash", "dhoond", "dhundo", "labho",
            "labhna", "khoj", "pata karo", "maloom karo",
            "لټون", "موندل", "پلټنه", "کھوجنا");
        addConcept("conversation", "guftagu", "baat", "baatein", "gal",
            "gallan", "gallbaat", "paigham", "jawab",
            "خبرې", "خبره", "خبرې اترې", "ڳالھ", "ڳالھون");
        addConcept("safety", "hifazat", "mehfooz", "qanoon",
            "خوندیتوب", "ساتنه", "محفوظت");
        addConcept("medical", "dawai", "dawa", "sehat", "sar dard",
            "درمل", "ډاکټر", "روغتیا", "طبیب");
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
            .replace('\u06c0', '\u06c1')
            .replace('\u0640', ' ')
            .replace('\u200c', ' ')
            .replace('\u200d', ' ')
            .replace("\u093c", "")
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

        String keywordQuery = normalize(query).replaceAll(
            "(?i)\\b(?:date|start|end|timezone)\\s*=\\s*[^;\\s]+",
            " "
        );

        Matcher matcher = Pattern.compile("[\\p{L}\\p{N}]+")
            .matcher(keywordQuery);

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

        DateRange normalizedRange =
            normalizedDateTimeRange(q, now);

        if (normalizedRange != null) {
            return normalizedRange;
        }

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

                long first = day.getTimeInMillis();
                day.add(Calendar.DAY_OF_YEAR, 1);

                return new DateRange(
                    first, day.getTimeInMillis() - 1);
            } catch (Exception ignored) {
            }
        }

        Matcher lastDays = Pattern.compile(
            "(?:last|past|previous|pichlay|guzishta)\\s+(\\d{1,2})\\s+(?:days?|din|wradz?)"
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
                q.contains("आने वाला कल") ||
                q.contains("aanay wala kal") ||
                q.contains("agla din") ||
                q.contains("aglay din") ||
                q.contains("saba") ||
                q.contains("سبا") ||
                q.contains("سڀاڻي")) {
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
                q.contains("कल रात") ||
                q.contains("guzishta raat") ||
                q.contains("pichli raat") ||
                q.contains("kal raat") ||
                q.contains("teera shpa") ||
                q.contains("تېره شپه") ||
                q.contains("پرون شپه")) {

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
                q.contains("कल") ||
                q.contains("guzishta roz") ||
                q.contains("pichla roz") ||
                q.contains("pichlay roz") ||
                q.contains("pichlay din") ||
                q.contains("parun") ||
                q.contains("پرون") ||
                q.contains("ڪالهه")) {
            start.add(Calendar.DAY_OF_YEAR, -1);
            end.add(Calendar.DAY_OF_YEAR, -1);
            return fullDayRange(start, end);
        }

        if (q.contains("today") ||
                q.contains("آج") ||
                q.contains("आज") ||
                q.contains("aaj") ||
                q.contains("ajj") ||
                q.contains("nan") ||
                q.contains("نن") ||
                q.contains("اڄ")) {
            return fullDayRange(start, end);
        }

        if (q.contains("last week") ||
                q.contains("previous week") ||
                q.contains("گزشتہ ہفتہ") ||
                q.contains("پچھلے ہفتے") ||
                q.contains("पिछले सप्ताह") ||
                q.contains("पिछले हफ्ते") ||
                q.contains("pichlay haftay") ||
                q.contains("guzishta hafta") ||
                q.contains("teera onai") ||
                q.contains("تېره اونۍ")) {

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
                q.contains("इस सप्ताह") ||
                q.contains("is haftay") ||
                q.contains("is haftay mein") ||
                q.contains("da onai") ||
                q.contains("دا اونۍ")) {

            start.set(Calendar.DAY_OF_WEEK,
                start.getFirstDayOfWeek());

            return fullDayRange(start, end);
        }

        if (q.contains("last month") ||
                q.contains("previous month") ||
                q.contains("گزشتہ مہینہ") ||
                q.contains("پچھلے مہینے") ||
                q.contains("पिछले महीने") ||
                q.contains("pichlay mahinay") ||
                q.contains("guzishta mahina") ||
                q.contains("teera meyasht") ||
                q.contains("تېره میاشت")) {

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
                q.contains("पिछले 30 दिन") ||
                q.contains("pichlay 30 din") ||
                q.contains("guzishtay 30 din") ||
                q.contains("د تېرو ۳۰ ورځو") ||
                q.contains("پچھلے تیس دن")) {

            start.add(Calendar.DAY_OF_YEAR, -29);
            return fullDayRange(start, end);
        }

        DateRange recent = relativeTimeRange(q, now.getTimeInMillis());
        if (recent != null) {
            return recent;
        }

        if (isRecentIntent(q)) {
            Calendar recentStart = (Calendar) now.clone();
            recentStart.add(Calendar.MINUTE, -10);
            return new DateRange(
                recentStart.getTimeInMillis(),
                now.getTimeInMillis()
            );
        }

        return null;
    }

    private DateRange normalizedDateTimeRange(
            String query, Calendar now) {

        Matcher matcher = Pattern.compile(
            "\\bdate\\s*=\\s*(\\d{4}-\\d{2}-\\d{2})\\s*;\\s*" +
            "start\\s*=\\s*(\\d{2}:\\d{2})\\s*;\\s*" +
            "end\\s*=\\s*(\\d{2}:\\d{2})\\s*;\\s*" +
            "timezone\\s*=\\s*([^;\\s]+)",
            Pattern.CASE_INSENSITIVE
        ).matcher(query);

        if (!matcher.find()) {
            return null;
        }

        try {
            String timezoneValue = matcher.group(4).trim();
            java.util.TimeZone deviceZone = now.getTimeZone();

            String shortName = deviceZone.getDisplayName(
                deviceZone.inDaylightTime(now.getTime()),
                java.util.TimeZone.SHORT,
                Locale.ROOT
            );

            String longName = deviceZone.getDisplayName(
                deviceZone.inDaylightTime(now.getTime()),
                java.util.TimeZone.LONG,
                Locale.ROOT
            );

            boolean localTimezone =
                timezoneValue.equalsIgnoreCase(deviceZone.getID()) ||
                timezoneValue.equalsIgnoreCase(shortName) ||
                timezoneValue.equalsIgnoreCase(longName) ||
                timezoneValue.equalsIgnoreCase("DEVICE_LOCAL");

            if (!localTimezone) {
                return new DateRange(1L, 0L);
            }

            String[] startParts = matcher.group(2).split(":");
            String[] endParts = matcher.group(3).split(":");

            int startHour = Integer.parseInt(startParts[0]);
            int startMinute = Integer.parseInt(startParts[1]);
            int endHour = Integer.parseInt(endParts[0]);
            int endMinute = Integer.parseInt(endParts[1]);

            if (startHour > 23 || startMinute > 59 ||
                    endHour > 23 || endMinute > 59) {
                return new DateRange(1L, 0L);
            }

            Calendar rangeStart = (Calendar) now.clone();

            if (!setCalendarDate(rangeStart, matcher.group(1))) {
                return new DateRange(1L, 0L);
            }

            rangeStart.set(Calendar.HOUR_OF_DAY, startHour);
            rangeStart.set(Calendar.MINUTE, startMinute);
            rangeStart.set(Calendar.SECOND, 0);
            rangeStart.set(Calendar.MILLISECOND, 0);

            Calendar rangeEnd = (Calendar) rangeStart.clone();

            if (endHour * 60 + endMinute <
                    startHour * 60 + startMinute) {
                rangeEnd.add(Calendar.DAY_OF_YEAR, 1);
            }

            rangeEnd.set(Calendar.HOUR_OF_DAY, endHour);
            rangeEnd.set(Calendar.MINUTE, endMinute);
            rangeEnd.set(Calendar.SECOND, 59);
            rangeEnd.set(Calendar.MILLISECOND, 999);

            return new DateRange(
                rangeStart.getTimeInMillis(),
                rangeEnd.getTimeInMillis()
            );

        } catch (Exception error) {
            return new DateRange(1L, 0L);
        }
    }

    private DateRange clockTimeRange(String q, Calendar now) {
        String cleanQuery = q.replaceAll(
            "\\b20\\d{2}-\\d{2}-\\d{2}\\b", " ");

        String marker =
            "(?:a\\.?m\\.?|p\\.?m\\.?|morning|afternoon|evening|" +
            "night|noon|midnight|صبح|دوپہر|شام|رات|" +
            "सुबह|दोपहर|शाम|रात|subah|saver|savere|" +
            "dupehar|dopahar|shaam|raat|sahar|maasham|shpa|" +
            "سهار|غرمه|ماښام|شپه)";

        String clockNumber =
            "(?:\\d{1,2}|zero|one|two|three|four|five|six|seven|" +
            "eight|nine|ten|eleven|twelve|" +
            "صفر|ایک|دو|تین|چار|پانچ|چھ|چھہ|سات|آٹھ|نو|دس|گیارہ|بارہ|" +
            "शून्य|एक|दो|तीन|चार|पांच|पाँच|छह|छः|सात|आठ|नौ|दस|ग्यारह|बारह|" +
            "aik|ik|do|teen|char|chaar|paanch|panch|chay|chhe|" +
            "saat|aath|nau|das|gyarah|barah|" +
            "یو|يو|دوه|درې|څلور|پنځه|شپږ|اووه|اته|نهه|لس|يوولس|دولس)";

        String clock =
            "(?<![\\p{L}\\p{N}])(?:(" + marker + ")\\s*)?(" +
            clockNumber + ")(?::(\\d{2}))?" +
            "\\s*(?:بجے|بجې|بجه|बजे|vajay|wajay|bajay|baje)?\\s*(?:in\\s+the\\s+)?(" +
            marker + ")?\\s*(?:بجے|बजे)?";

        Matcher matcher = Pattern.compile(
            clock +
            "\\s*(?:to|until|till|through|and|[-–—]|" +
            "سے(?:\\s+لے\\s+کر)?|تک|से|तक|se|say|ton|to|tak)\\s*" +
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
                q.contains("आने वाला कल") ||
                q.contains("aanay wala kal") ||
                q.contains("agla din") ||
                q.contains("aglay din") ||
                q.contains("saba") ||
                q.contains("سبا") ||
                q.contains("سڀاڻي")) {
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
            rangeStart.getTimeInMillis(),
            rangeEnd.getTimeInMillis()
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
                value.equals("midnight") ||
                value.equals("sahar") ||
                value.equals("سهار") ||
                value.equals("savere")) {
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
                value.equals("रात") ||
                value.equals("dupehar") ||
                value.equals("dopahar") ||
                value.equals("shaam") ||
                value.equals("raat") ||
                value.equals("maasham") ||
                value.equals("غرمه") ||
                value.equals("ماښام") ||
                value.equals("شپه")) {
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
            case "one": case "ایک": case "एक": case "aik": case "ik":
            case "یو": case "يو": return 1;
            case "two": case "دو": case "दो": return 2;
            case "three": case "تین": case "तीन": case "teen":
            case "درې": return 3;
            case "four": case "چار": case "चार": case "char":
            case "chaar": case "څلور": return 4;
            case "five": case "پانچ": case "पांच": case "पाँच":
            case "paanch": case "panch": case "پنځه": return 5;
            case "six": case "چھ": case "چھہ": case "छह": case "छः":
            case "chay": case "chhe": case "شپږ": return 6;
            case "seven": case "سات": case "सात": return 7;
            case "eight": case "آٹھ": case "आठ": case "aath":
            case "اته": return 8;
            case "nine": case "نو": case "नौ": case "nau":
            case "نهه": return 9;
            case "ten": case "دس": case "दस": return 10;
            case "eleven": case "گیارہ": case "ग्यारह": case "gyarah":
            case "يوولس": return 11;
            case "twelve": case "بارہ": case "बारह": case "barah":
            case "دولس": return 12;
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
            "एक|दो|तीन|चार|पांच|पाँच|छह|छः|सात|आठ|नौ|दस|" +
            "aik|ik|do|teen|char|chaar|paanch|panch|chay|chhe|" +
            "saat|aath|nau|das|gyarah|barah|" +
            "یو|يو|دوه|درې|څلور|پنځه|شپږ|اووه|اته|نهه|لس)";

        String unit =
            "(seconds?|secs?|sec|minutes?|mins?|min|hours?|hrs?|hr|" +
            "سیکنڈ|منٹ(?:وں)?|گھنٹ(?:ہ|ے|وں)|" +
            "सेकंड|मिनट(?:ों)?|घंट(?:ा|े|ों)|" +
            "ثانیې|ثانیه|دقیقې|دقیقه|ساعتونه|ساعت|" +
            "ghanta|ghantay|mint|mints)";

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
                unitText.contains("گھن") || unitText.contains("घंट") ||
                unitText.contains("ghant") || unitText.contains("ساعت")) {
            multiplier = 60L * 60L * 1000L;
            amount = Math.min(amount, 720);
        } else if (unitText.contains("minute") ||
                unitText.contains("min") ||
                unitText.contains("منٹ") ||
                unitText.contains("मिनट") || unitText.contains("mint") ||
                unitText.contains("دقیق")) {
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
            q.contains("पहले") ||
            q.contains("pehlay") ||
            q.contains("pehle") ||
            q.contains("pehlan") ||
            q.contains("مخکې") ||
            q.contains("مخکی");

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
            {"a", "one", "ایک", "एक", "aik", "ik", "یو", "يو"},
            {"two", "couple", "دو", "do", "دوه"},
            {"three", "few", "تین", "तीन", "teen", "درې"},
            {"four", "چار", "चार", "char", "chaar", "څلور"},
            {"five", "پانچ", "पांच", "पाँच", "paanch", "panch", "پنځه"},
            {"six", "چھ", "छह", "छः", "chay", "chhe", "شپږ"},
            {"seven", "سات", "सात", "saat", "اووه"},
            {"eight", "آٹھ", "आठ", "aath", "اته"},
            {"nine", "نو", "नौ", "nau", "نهه"},
            {"ten", "دس", "दस", "das", "لس"}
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
            "abhi", "abhi abhi",
            "hun", "hunay", "hune", "is vele", "is waqt",
            "thori dair pehlay", "kuj chir pehlan",
            "همدا اوس", "اوس", "اوس اوس", "ہن", "ہݨ", "ایں ویلے"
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

        // Only distances within the accepted threshold can produce a match.
        // Keep two rows and evaluate the narrow diagonal band to avoid a
        // full matrix allocation for every fuzzy token comparison.
        final int infinity = limit + 1;
        int[] previous = new int[b.length() + 1];
        int[] current = new int[b.length() + 1];

        for (int j = 0; j <= b.length(); j++) {
            previous[j] = j;
        }

        for (int i = 1; i <= a.length(); i++) {
            for (int j = 0; j <= b.length(); j++) {
                current[j] = infinity;
            }

            if (i <= limit) {
                current[0] = i;
            }

            int rowMinimum = current[0];
            int firstColumn = Math.max(1, i - limit);
            int lastColumn = Math.min(b.length(), i + limit);

            for (int j = firstColumn; j <= lastColumn; j++) {
                int cost = a.charAt(i - 1) == b.charAt(j - 1) ? 0 : 1;
                int deletion = previous[j] + 1;
                int insertion = current[j - 1] + 1;
                int substitution = previous[j - 1] + cost;

                current[j] = Math.min(
                    Math.min(deletion, insertion), substitution
                );
                rowMinimum = Math.min(rowMinimum, current[j]);
            }

            if (rowMinimum > limit) {
                return false;
            }

            int[] swap = previous;
            previous = current;
            current = swap;
        }

        return previous[b.length()] <= limit;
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
            "(?:\\.(\\d{1,3}))?(Z|([+-])(\\d{2}):?(\\d{2}))?$",
            Pattern.CASE_INSENSITIVE
        ).matcher(value.trim());

        if (!matcher.matches()) return -1;

        try {
            int year = Integer.parseInt(matcher.group(1));
            int month = Integer.parseInt(matcher.group(2));
            int day = Integer.parseInt(matcher.group(3));
            int hour = Integer.parseInt(matcher.group(4));
            int minute = Integer.parseInt(matcher.group(5));
            int second = Integer.parseInt(matcher.group(6));
            String fraction = matcher.group(7);
            int millis = fraction == null
                ? 0
                : Integer.parseInt((fraction + "000").substring(0, 3));

            long utcWallClock = wallClockValue(
                year, month, day, hour, minute, second, millis);
            if (utcWallClock < 0) return -1;

            String offset = matcher.group(8);
            if (offset == null) {
                Calendar local = Calendar.getInstance();
                local.setLenient(false);
                local.clear();
                local.set(year, month - 1, day, hour, minute, second);
                local.set(Calendar.MILLISECOND, millis);
                return local.getTimeInMillis();
            }

            if ("Z".equalsIgnoreCase(offset)) return utcWallClock;

            int offsetHours = Integer.parseInt(matcher.group(10));
            int offsetMinutes = Integer.parseInt(matcher.group(11));
            if (offsetHours > 23 || offsetMinutes > 59) return -1;

            int sign = "-".equals(matcher.group(9)) ? -1 : 1;
            long totalOffset = sign *
                (offsetHours * 60L + offsetMinutes) * 60L * 1000L;
            return utcWallClock - totalOffset;
        } catch (Exception ignored) {
            return -1;
        }
    }

    public static int compareTimestamps(String left, String right) {
        long a = parseTimestamp(left);
        long b = parseTimestamp(right);
        return a < b ? -1 : (a > b ? 1 : 0);
    }

    public static String readableDate(String timestamp) {
        long instant = parseTimestamp(timestamp);
        if (instant < 0) {
            return timestamp == null ? "" : timestamp;
        }

        Calendar local = Calendar.getInstance();
        local.setTimeInMillis(instant);
        return String.format(
            Locale.ROOT,
            "%04d-%02d-%02d %02d:%02d",
            local.get(Calendar.YEAR),
            local.get(Calendar.MONTH) + 1,
            local.get(Calendar.DAY_OF_MONTH),
            local.get(Calendar.HOUR_OF_DAY),
            local.get(Calendar.MINUTE)
        );
    }
}
