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
            String text,
            String sourceFile,
            long lineNumber,
            long sequenceNumber) {
        this.timestamp = timestamp;
        this.role = role;
        this.topic = createTopic(text);
        this.text = text;
        this.sourceFile = sourceFile;
        this.lineNumber = lineNumber;
        this.sequenceNumber = sequenceNumber;
    }

    private static String createTopic(String text) {
        if (text == null || text.trim().isEmpty()) {
            return "";
        }

        String[] words = text.trim().split("(?U)\\s+");
        StringBuilder topic = new StringBuilder();

        for (int i = 0; i < Math.min(words.length, 4); i++) {
            if (i > 0) {
                topic.append(" ");
            }
            topic.append(words[i]);
        }

        return topic.toString();
    }

    public String getTimestamp() { return timestamp; }
    public String getRole() { return role; }
    public String getTopic() { return topic; }
    public String getText() { return text; }
    public String getSourceFile() { return sourceFile; }
    public long getLineNumber() { return lineNumber; }
    public long getSequenceNumber() { return sequenceNumber; }
}
