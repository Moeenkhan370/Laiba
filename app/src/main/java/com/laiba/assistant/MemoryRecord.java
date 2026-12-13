package com.laiba.assistant;

/** Immutable, ordered record read from a daily JSONL file. */
public final class MemoryRecord {
    private final String timestamp;
    private final String role;
    private final String topic;
    private final String text;
    private final String sourceFile;
    private final long lineNumber;
    private final long sequenceNumber;

    public MemoryRecord(
            String timestamp,
            String role,
            String topic,
            String text,
            String sourceFile,
            long lineNumber,
            long sequenceNumber) {
        if (topic == null || topic.trim().isEmpty()) {
            throw new IllegalArgumentException("Topic is required");
        }

        this.timestamp = timestamp;
        this.role = role;
        this.topic = topic.trim();
        this.text = text;
        this.sourceFile = sourceFile;
        this.lineNumber = lineNumber;
        this.sequenceNumber = sequenceNumber;
    }

    public String getTimestamp() { return timestamp; }
    public String getRole() { return role; }
    public String getTopic() { return topic; }
    public String getText() { return text; }
    public String getSourceFile() { return sourceFile; }
    public long getLineNumber() { return lineNumber; }
    public long getSequenceNumber() { return sequenceNumber; }
}
