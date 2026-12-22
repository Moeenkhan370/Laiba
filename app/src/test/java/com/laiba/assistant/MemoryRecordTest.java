package com.laiba.assistant;

import org.junit.Test;
import static org.junit.Assert.*;

public class MemoryRecordTest {
    @Test public void trimsRequiredTopicAndPreservesCoreFields() {
        MemoryRecord record = new MemoryRecord(
            "2026-12-22T10:00:00.000+0500", "user", "  Laiba  ",
            "hello", "2026-12-22.jsonl", 2, 9);
        assertEquals("Laiba", record.getTopic());
        assertEquals("user", record.getRole());
        assertEquals(2L, record.getLineNumber());
        assertEquals(9L, record.getSequenceNumber());
        assertFalse(record.isCallRecord());
    }

    @Test public void clampsNegativeCountsAndNormalizesMissingCallId() {
        MemoryRecord record = new MemoryRecord(
            "time", "assistant", "topic", "text", "file", 1, 1,
            null, -2, null, -3, -4);
        assertEquals("", record.getCallId());
        assertEquals(0, record.getCallNumber());
        assertEquals(0, record.getUserMessageCount());
        assertEquals(0, record.getAssistantMessageCount());
        assertEquals("topic", record.getTopics());
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsMissingTopic() {
        new MemoryRecord("time", "user", "  ", "text", "file", 1, 1);
    }
}
