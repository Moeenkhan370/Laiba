package com.laiba.assistant;

import org.junit.Test;
import java.util.List;
import static org.junit.Assert.*;

public class MemoryAnalyzerTest {
    private final MemoryAnalyzer analyzer = new MemoryAnalyzer();

    @Test public void normalizeTrimsAndFoldsCase() {
        assertEquals("laiba assistant", MemoryAnalyzer.normalize("  LAIBA   Assistant "));
    }

    @Test public void keywordsKeepMeaningfulProjectTerms() {
        List<String> words = analyzer.keywords("When did we discuss Laiba project?");
        assertTrue(words.contains("laiba"));
        assertTrue(words.contains("project"));
    }

    @Test public void commonQuestionWordsAreNotSearchTerms() {
        assertFalse(analyzer.hasSearchTerms("when did I tell you"));
    }

    @Test public void meaningfulMultilingualQueryHasSearchTerms() {
        assertTrue(analyzer.hasSearchTerms("Laiba project"));
        assertTrue(analyzer.hasSearchTerms("لايبا پروجیکٹ"));
    }

    @Test public void fallbackQueriesAlwaysProduceSafeCandidates() {
        assertFalse(analyzer.fallbackQueries("Laiba memory").isEmpty());
    }

    @Test public void exactContentGetsPositiveRelevance() {
        assertTrue(analyzer.score("Laiba project", "We discussed the Laiba Assistant project") > 0);
    }

    @Test public void unrelatedContentGetsNoRelevance() {
        assertEquals(0.0, analyzer.score("Laiba project", "Weather is sunny"), 0.0001);
    }

    @Test public void conceptExpansionMatchesUrduAndEnglishTerms() {
        assertTrue(analyzer.score("yaad", "پچھلی یادداشت اور گفتگو") > 0);
    }

    @Test public void parsesUtcAndOffsetTimestampsToSameInstant() {
        long utc = MemoryAnalyzer.parseTimestamp("2024-02-29T07:30:45.123Z");
        long offset = MemoryAnalyzer.parseTimestamp("2024-02-29T12:30:45.123+05:00");
        assertTrue(utc >= 0);
        assertEquals(utc, offset);
    }

    @Test public void parsesTimestampWithoutFraction() {
        assertTrue(MemoryAnalyzer.parseTimestamp("2024-02-29T07:30:45Z") >= 0);
    }

    @Test public void rejectsInvalidCalendarAndClockValues() {
        assertEquals(-1L, MemoryAnalyzer.parseTimestamp("2023-02-29T07:30:45Z"));
        assertEquals(-1L, MemoryAnalyzer.parseTimestamp("2024-02-29T25:30:45Z"));
        assertEquals(-1L, MemoryAnalyzer.parseTimestamp("not-a-timestamp"));
        assertEquals(-1L, MemoryAnalyzer.parseTimestamp(null));
    }

    @Test public void timestampComparisonUsesInstantsNotTextOffsets() {
        assertEquals(0, MemoryAnalyzer.compareTimestamps(
            "2024-02-29T07:30:45Z", "2024-02-29T12:30:45+05:00"));
        assertTrue(MemoryAnalyzer.compareTimestamps(
            "2024-02-29T07:30:44Z", "2024-02-29T07:30:45Z") < 0);
    }

    @Test public void readableDateHandlesValidAndInvalidInput() {
        assertFalse(MemoryAnalyzer.readableDate("2024-02-29T07:30:45Z").isEmpty());
        assertEquals("bad-date", MemoryAnalyzer.readableDate("bad-date"));
    }

    @Test public void todayRangeContainsCurrentInstant() {
        MemoryAnalyzer.DateRange range = analyzer.dateRange("today");
        String now = new java.text.SimpleDateFormat(
            "yyyy-MM-dd'T'HH:mm:ss.SSSZ", java.util.Locale.US)
            .format(new java.util.Date());
        assertTrue(range.start <= range.end);
        assertTrue(range.includes(now));
    }
}
