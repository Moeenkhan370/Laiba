package com.laiba.assistant;

/** Immutable, ordered record read from a daily JSONL file. */
public final class MemoryRecord {
    private final String timestamp;
    private final String role;
    private final String text;
    private final String sourceFile;
    private final long lineNumber;
    private final long sequenceNumber;

    public MemoryRecord(
            String timestamp,
            String role,
            String text,
            String sourceFile,
            long lineNumber,
            long sequenceNumber) {
        this.timestamp = timestamp;
        this.role = role;
        this.text = text;
        this.sourceFile = sourceFile;
        this.lineNumber = lineNumber;
        this.sequenceNumber = sequenceNumber;
    }

    public String getTimestamp() { return timestamp; }
    public String getRole() { return role; }
    public String getText() { return text; }
    public String getSourceFile() { return sourceFile; }
    public long getLineNumber() { return lineNumber; }
    public long getSequenceNumber() { return sequenceNumber; }
}
