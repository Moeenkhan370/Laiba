package com.laiba.assistant;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TimeZone;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Local query analysis. It never sends the memory corpus to Gemini. */
public final class MemoryAnalyzer {
    private static final Set<String> STOP = new HashSet<>();
    static {
        String words = "the a an and or but is are was were am be been being " +
            "to of in on at for from with about what when where who how did " +
            "do does tell me show find remember please you your we our i my " +
            "this that it have has had";
        for (String word : words.split(" ")) STOP.add(word);
    }

    public static final class DateRange {
        public final long start;
        public final long end;
        DateRange(long start, long end) { this.start = start; this.end = end; }
        public boolean includes(String timestamp) {
            long value = parseTimestamp(timestamp);
            return value >= start && value <= end;
        }
    }

    public List<String> keywords(String query) {
        List<String> result = new ArrayList<>();
        Matcher matcher = Pattern.compile("[\\p{L}\\p{N}]+")
            .matcher(query == null ? "" : query.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String word = matcher.group();
            if (word.length() > 2 && !STOP.contains(word)) result.add(word);
        }
        return result;
    }

    public DateRange dateRange(String query) {
        Calendar now = Calendar.getInstance();
        Calendar start = (Calendar) now.clone();
        Calendar end = (Calendar) now.clone();
        String q = query == null ? "" : query.toLowerCase(Locale.ROOT);

        Matcher explicit = Pattern.compile("\\b(20\\d{2}-\\d{2}-\\d{2})\\b").matcher(q);
        if (explicit.find()) {
            try {
                SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                fmt.setLenient(false);
                Date d = fmt.parse(explicit.group(1));
                Calendar day = Calendar.getInstance();
                day.setTime(d);
                day.set(Calendar.HOUR_OF_DAY, 0);
                day.set(Calendar.MINUTE, 0);
                day.set(Calendar.SECOND, 0);
                day.set(Calendar.MILLISECOND, 0);
                long s = day.getTimeInMillis();
                day.add(Calendar.DAY_OF_YEAR, 1);
                return new DateRange(s, day.getTimeInMillis() - 1);
            } catch (Exception ignored) { }
        }

        if (q.contains("yesterday")) {
            start.add(Calendar.DAY_OF_YEAR, -1);
            end.add(Calendar.DAY_OF_YEAR, -1);
        } else if (q.contains("last week") || q.contains("previous week")) {
            start.set(Calendar.DAY_OF_WEEK, start.getFirstDayOfWeek());
            start.add(Calendar.DAY_OF_YEAR, -7);
            end.set(Calendar.DAY_OF_WEEK, end.getFirstDayOfWeek());
            end.add(Calendar.DAY_OF_YEAR, -1);
        } else if (q.contains("this week") || q.contains("this week's")) {
            start.set(Calendar.DAY_OF_WEEK, start.getFirstDayOfWeek());
        } else if (q.contains("today")) {
            // Keep today's date.
        } else {
            return null;
        }

        start.set(Calendar.HOUR_OF_DAY, 0);
        start.set(Calendar.MINUTE, 0);
        start.set(Calendar.SECOND, 0);
        start.set(Calendar.MILLISECOND, 0);
        end.set(Calendar.HOUR_OF_DAY, 23);
        end.set(Calendar.MINUTE, 59);
        end.set(Calendar.SECOND, 59);
        end.set(Calendar.MILLISECOND, 999);
        return new DateRange(start.getTimeInMillis(), end.getTimeInMillis());
    }

    public double score(String query, String content) {
        if (content == null || content.isEmpty()) return 0;
        String lower = content.toLowerCase(Locale.ROOT);
        List<String> words = keywords(query);
        if (words.isEmpty()) return 0;

        double score = 0;
        for (String word : words) {
            int at = 0;
            int count = 0;
            while ((at = lower.indexOf(word, at)) >= 0) {
                count++;
                at += word.length();
            }
            if (count > 0) score += Math.min(count, 3) * 2.0;
        }

        String phrase = query == null ? "" : query.trim().toLowerCase(Locale.ROOT);
        if (phrase.length() >= 4 && lower.contains(phrase)) score += 5.0;
        return score;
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
                SimpleDateFormat fmt = new SimpleDateFormat(pattern, Locale.US);
                fmt.setLenient(false);
                if (pattern.endsWith("'Z'")) fmt.setTimeZone(TimeZone.getTimeZone("UTC"));
                Date date = fmt.parse(value);
                if (date != null) return date.getTime();
            } catch (Exception ignored) { }
        }
        return -1;
    }

    public static String readableDate(String timestamp) {
        long time = parseTimestamp(timestamp);
        if (time < 0) return timestamp == null ? "" : timestamp;
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
            .format(new Date(time));
    }
}
