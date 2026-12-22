package com.laiba.assistant;

import org.json.JSONArray;

/** Immutable, ordered record read from a daily JSONL file. */
public final class MemoryRecord {
    private final String timestamp, role, topic, text, sourceFile;
    private final long lineNumber, sequenceNumber;
    private final String callId, topics;
    private final JSONArray utterances;
    private final int callNumber, userMessageCount, assistantMessageCount;

    public MemoryRecord(String timestamp, String role, String topic, String text,
            String sourceFile, long lineNumber, long sequenceNumber) {
        this(timestamp, role, topic, text, sourceFile, lineNumber, sequenceNumber,
            "", 0, topic, 0, 0, null);
    }

    public MemoryRecord(String timestamp, String role, String topic, String text,
            String sourceFile, long lineNumber, long sequenceNumber,
            String callId, int callNumber, String topics,
            int userMessageCount, int assistantMessageCount) {
        this(timestamp, role, topic, text, sourceFile, lineNumber, sequenceNumber,
            callId, callNumber, topics, userMessageCount, assistantMessageCount, null);
    }

    public MemoryRecord(String timestamp, String role, String topic, String text,
            String sourceFile, long lineNumber, long sequenceNumber,
            String callId, int callNumber, String topics,
            int userMessageCount, int assistantMessageCount, JSONArray utterances) {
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
        this.callId = callId == null ? "" : callId;
        this.callNumber = Math.max(0, callNumber);
        this.topics = topics == null ? this.topic : topics;
        this.userMessageCount = Math.max(0, userMessageCount);
        this.assistantMessageCount = Math.max(0, assistantMessageCount);
        this.utterances = utterances;
    }

    public String getTimestamp() { return timestamp; }
    public String getRole() { return role; }
    public String getTopic() { return topic; }
    public String getText() { return text; }
    public String getSourceFile() { return sourceFile; }
    public long getLineNumber() { return lineNumber; }
    public long getSequenceNumber() { return sequenceNumber; }
    public String getCallId() { return callId; }
    public int getCallNumber() { return callNumber; }
    public String getTopics() { return topics; }
    public int getUserMessageCount() { return userMessageCount; }
    public int getAssistantMessageCount() { return assistantMessageCount; }
    public JSONArray getUtterances() { return utterances; }
    public boolean isCallRecord() { return !callId.isEmpty(); }
}
