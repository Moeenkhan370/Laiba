package com.laiba.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Local conversation memory search and ranking engine.
 *
 * Uses multilingual concept expansion, date filters,
 * adjacent speaker context, relevance ranking and ambiguity detection.
 *
 * Only records supplied by the daily-memory reader are searched.
 */
public final class MemorySearchEngine {

    private final MemoryAnalyzer analyzer = new MemoryAnalyzer();

    private static final class Candidate {
        String timestamp;
        String context;
        String source;
        String topic;
        double score;
        int userMessageCount;
        int assistantMessageCount;
        int callNumber;
    }

    private static final int PAGE_SIZE = Integer.MAX_VALUE;

    public JSONObject search(
            List<MemoryRecord> records, String query, int offset) {

        JSONObject output = new JSONObject();

        try {
            if (records == null || records.isEmpty()) {
                output.put("status", "not_found");
                output.put(
                    "message",
                    "No daily memory records were available."
                );
                output.put("results", new JSONArray());
                output.put("choices", new JSONArray());
                return output;
            }

            String safeQuery = query == null ? "" : query.trim();

            if (safeQuery.isEmpty()) {
                output.put("status", "not_found");
                output.put("message", "The memory question was empty.");
                output.put("results", new JSONArray());
                output.put("choices", new JSONArray());
                return output;
            }

            MemoryAnalyzer.DateRange range =
                analyzer.dateRange(safeQuery);

            boolean hasTerms =
                analyzer.hasSearchTerms(safeQuery);

            List<Candidate> candidates = new ArrayList<>();

            // Group consecutive messages by speaker.
            // Attach the following assistant turn to the user turn.
            for (int i = 0; i < records.size();) {
                MemoryRecord first = records.get(i);

                // A complete call is standalone. New records retain each utterance
                // timestamp so narrow date/time searches can return only matching turns.
                if (first.isCallRecord()) {
                    i++;
                    org.json.JSONArray utterances = first.getUtterances();
                    StringBuilder callContext = new StringBuilder();
                    String matchedTimestamp = null;
                    int matchedUsers = 0;
                    int matchedAssistants = 0;

                    if (utterances != null && utterances.length() > 0) {
                        for (int u = 0; u < utterances.length(); u++) {
                            org.json.JSONObject utterance = utterances.optJSONObject(u);
                            if (utterance == null) continue;
                            String utteranceTimestamp = utterance.optString("timestamp", "");
                            if (range != null && !range.includes(utteranceTimestamp)) continue;
                            String utteranceRole = utterance.optString("role", "user");
                            String utteranceText = utterance.optString("text", "").trim();
                            if (utteranceText.isEmpty()) continue;
                            if (callContext.length() > 0) callContext.append('\n');
                            callContext.append(utteranceRole).append(": ").append(utteranceText);
                            if (matchedTimestamp == null) matchedTimestamp = utteranceTimestamp;
                            if ("user".equalsIgnoreCase(utteranceRole)) matchedUsers++;
                            else if ("assistant".equalsIgnoreCase(utteranceRole)) matchedAssistants++;
                        }
                        if (callContext.length() == 0) continue;
                        double callScore = hasTerms ? analyzer.score(safeQuery, callContext.toString()) : 0.0;
                        if (range != null && callScore <= 0.0) callScore = 0.5;
                        if (callScore > 0.0) {
                            Candidate call = new Candidate();
                            call.timestamp = matchedTimestamp == null ? first.getTimestamp() : matchedTimestamp;
                            call.context = callContext.toString();
                            call.source = first.getSourceFile();
                            call.topic = first.getTopics();
                            call.score = callScore;
                            call.userMessageCount = matchedUsers;
                            call.assistantMessageCount = matchedAssistants;
                            call.callNumber = first.getCallNumber();
                            candidates.add(call);
                        }
                    } else {
                        // Older call records have only a call-start timestamp.
                        boolean inRange = range == null || range.includes(first.getTimestamp());
                        double callScore = hasTerms ? analyzer.score(safeQuery,
                            first.getTopics() + " " + first.getTopic() + " " + first.getText()) : 0.0;
                        if (range != null && callScore <= 0.0) callScore = 0.5;
                        if (inRange && callScore > 0.0) {
                            Candidate call = new Candidate();
                            call.timestamp = first.getTimestamp();
                            call.context = "Complete call: " + first.getText();
                            call.source = first.getSourceFile();
                            call.topic = first.getTopics();
                            call.score = callScore;
                            call.userMessageCount = first.getUserMessageCount();
                            call.assistantMessageCount = first.getAssistantMessageCount();
                            call.callNumber = first.getCallNumber();
                            candidates.add(call);
                        }
                    }
                    continue;
                }

                String role = first.getRole();
                StringBuilder context = new StringBuilder();
                boolean inRange = false;
                String matchedTimestamp = null;
                String matchedSource = null;
                int userMessageCount = 0;
                int assistantMessageCount = 0;

                while (i < records.size() && role.equals(records.get(i).getRole())) {
                    MemoryRecord record = records.get(i++);
                    if (range != null && !range.includes(record.getTimestamp())) continue;
                    if (context.length() == 0) context.append(role).append(": ");
                    else context.append('\n');
                    context.append(record.getText());
                    inRange = true;
                    if (matchedTimestamp == null) {
                        matchedTimestamp = record.getTimestamp();
                        matchedSource = record.getSourceFile();
                    }
                    if ("user".equalsIgnoreCase(role)) userMessageCount++;
                    else if ("assistant".equalsIgnoreCase(role)) assistantMessageCount++;
                }

                if ("user".equalsIgnoreCase(role) && i < records.size() &&
                        "assistant".equalsIgnoreCase(records.get(i).getRole())) {
                    boolean assistantHeaderAdded = false;
                    while (i < records.size() &&
                            "assistant".equalsIgnoreCase(records.get(i).getRole())) {
                        MemoryRecord reply = records.get(i++);
                        if (range != null && !range.includes(reply.getTimestamp())) continue;
                        if (!assistantHeaderAdded) {
                            if (context.length() > 0) context.append('\n');
                            context.append("assistant: ");
                            assistantHeaderAdded = true;
                        } else context.append('\n');
                        context.append(reply.getText());
                        inRange = true;
                        if (matchedTimestamp == null) {
                            matchedTimestamp = reply.getTimestamp();
                            matchedSource = reply.getSourceFile();
                        }
                        assistantMessageCount++;
                    }
                }

                if (inRange && context.length() > 0) {
                    double score = hasTerms
                        ? analyzer.score(safeQuery, context.toString())
                        : 0.0;

                    // A time-based recall request must still retrieve
                    // conversations inside its requested time window,
                    // even when the spoken query has no topic keywords.
                    if (range != null && score <= 0.0) {
                        score = 0.5;
                    }

                    if (score > 0) {
                        Candidate candidate = new Candidate();
                        candidate.timestamp = matchedTimestamp == null
                            ? first.getTimestamp() : matchedTimestamp;
                        candidate.context = context.toString();
                        candidate.source = matchedSource == null
                            ? first.getSourceFile() : matchedSource;
                        candidate.score = score;
                        candidate.topic = identifyTopic(
                            safeQuery, candidate.context);
                        candidate.userMessageCount = userMessageCount;
                        candidate.assistantMessageCount =
                            assistantMessageCount;
                        candidates.add(candidate);
                    }
                }
            }

            Collections.sort(
                candidates,
                new Comparator<Candidate>() {
                    @Override
                    public int compare(Candidate a, Candidate b) {
                        int relevance =
                            Double.compare(b.score, a.score);

                        if (relevance != 0) return relevance;

                        return MemoryAnalyzer.compareTimestamps(b.timestamp, a.timestamp);
                    }
                }
            );

            JSONArray results = new JSONArray();
            JSONArray choices = new JSONArray();

            int safeOffset = Math.max(
                0, Math.min(offset, candidates.size()));
            int pageEnd = safeOffset +
                Math.min(PAGE_SIZE, candidates.size() - safeOffset);

            for (int index = safeOffset; index < pageEnd; index++) {
                Candidate candidate = candidates.get(index);
                JSONObject item = new JSONObject();

                item.put(
                    "date",
                    MemoryAnalyzer.readableDate(candidate.timestamp)
                );
                item.put("context", candidate.context);
                item.put("source", candidate.source);
                item.put("topic", candidate.topic);
                item.put("user_message_count", candidate.userMessageCount);
                item.put("assistant_message_count",
                    candidate.assistantMessageCount);
                if (candidate.callNumber > 0) {
                    item.put("call_number", candidate.callNumber);
                }
                item.put(
                    "relevance",
                    Math.round(candidate.score * 10.0) / 10.0
                );

                results.put(item);
            }

            output.put("page_offset", safeOffset);
            output.put("page_size", results.length());
            output.put("next_offset", pageEnd);
            output.put("total_matches", candidates.size());
            output.put("has_more", candidates.size() > pageEnd);

            if (results.length() == 0) {
                output.put("status", "not_found");
                output.put(
                    "message",
                    "No matching daily memory was found. " +
                    "Do not invent an answer."
                );
                output.put("results", results);
                output.put("choices", choices);
                return output;
            }

            JSONObject first = results.optJSONObject(0);
            JSONObject second = results.optJSONObject(1);

            double firstScore =
                first == null ? 0 : first.optDouble("relevance", 0);

            double secondScore =
                second == null ? 0 : second.optDouble("relevance", 0);

            boolean detailedQuery = isDetailedQuery(safeQuery);

            boolean ambiguous =
                range == null &&
                offset <= 0 &&
                !detailedQuery &&
                second != null &&
                firstScore > 0 &&
                secondScore >= firstScore * 0.85;

            if (ambiguous) {
                for (int i = 0;
                        i < Math.min(3, results.length()); i++) {

                    JSONObject result = results.optJSONObject(i);
                    if (result == null) continue;

                    JSONObject choice = new JSONObject();

                    choice.put("number", i + 1);
                    choice.put("date", result.optString("date", ""));
                    choice.put("topic", result.optString("topic", ""));
                    choice.put(
                        "summary",
                        summarize(result.optString("context", ""))
                    );

                    choices.put(choice);
                }

                output.put("status", "ambiguous");
                output.put(
                    "message",
                    "Several memories may match. Present the available " +
                    "choices and ask which conversation the user means. " +
                    "Do not choose one without sufficient evidence."
                );

            } else {
                output.put("status", "found");
                output.put(
                    "message",
                    "Use the highest-ranked matching context. " +
                    "If it does not fully answer the question, say so."
                );
            }

            output.put("results", results);
            output.put("choices", choices);
            output.put("query_type", classifyQuery(safeQuery));

            int totalUserMessages = 0;
            int totalAssistantMessages = 0;

            String firstTimestamp = null;
            String lastTimestamp = null;

            for (Candidate candidate : candidates) {
                totalUserMessages += candidate.userMessageCount;
                totalAssistantMessages += candidate.assistantMessageCount;

                if (firstTimestamp == null ||
                        MemoryAnalyzer.compareTimestamps(candidate.timestamp, firstTimestamp) < 0) {
                    firstTimestamp = candidate.timestamp;
                }

                if (lastTimestamp == null ||
                        MemoryAnalyzer.compareTimestamps(candidate.timestamp, lastTimestamp) > 0) {
                    lastTimestamp = candidate.timestamp;
                }
            }

            output.put("matched_conversations", candidates.size());
            output.put("user_message_count", totalUserMessages);
            output.put("assistant_message_count", totalAssistantMessages);
            output.put("total_message_count",
                totalUserMessages + totalAssistantMessages);
            output.put("has_more", candidates.size() > pageEnd);
            output.put("detailed_query", detailedQuery);

            output.put("first_discussion",
                firstTimestamp == null ? "" :
                MemoryAnalyzer.readableDate(firstTimestamp));

            output.put("last_discussion",
                lastTimestamp == null ? "" :
                MemoryAnalyzer.readableDate(lastTimestamp));

        } catch (Exception error) {
            try {
                output.put("status", "error");
                output.put(
                    "message",
                    "Local memory search failed."
                );
                output.put("results", new JSONArray());
                output.put("choices", new JSONArray());
            } catch (Exception ignored) {
            }
        }

        return output;
    }

    private boolean isDetailedQuery(String query) {
        String q = MemoryAnalyzer.normalize(query);

        String[] markers = {
            "detail", "details", "discussed", "discussion",
            "what all", "how many", "how much",
            "continue", "continuation", "everything about",
            "कितनी", "कितने", "क्या क्या", "क्या-क्या",
            "विस्तार", "पूरी बात", "आगे जारी",
            "تفصیل", "کتنی", "کتنے", "کیا کیا",
            "کیا بات", "ساری بات", "مکمل گفتگو",
            "جاری رکھیں", "آگے چلیں"
        };

        for (String marker : markers) {
            if (q.contains(marker)) return true;
        }

        return false;
    }

    private String classifyQuery(String query) {
        String q = query.toLowerCase();

        if (q.contains("project") ||
                q.contains("github") ||
                q.contains("repository") ||
                q.contains("پروجیکٹ") ||
                q.contains("منصوبہ") ||
                q.contains("परियोजना")) {
            return "project";
        }

        if (analyzer.dateRange(query) != null) {
            return "date";
        }

        if (q.contains("what did") ||
                q.contains("what was") ||
                q.contains("said") ||
                q.contains("replied") ||
                q.contains("کیا کہا") ||
                q.contains("کیا بات") ||
                q.contains("क्या कहा")) {
            return "conversation";
        }

        return "topic";
    }

    private String identifyTopic(
            String query, String context) {

        String q = query.toLowerCase();

        if (q.contains("github") || q.contains("repository") ||
                q.contains("branch") || q.contains("کوڈ") ||
                q.contains("گٹہب")) {
            return "project and code";
        }

        if (q.contains("audio") || q.contains("voice") ||
                q.contains("microphone") || q.contains("آواز")) {
            return "audio and voice";
        }

        if (q.contains("memory") || q.contains("یاد") ||
                q.contains("یادداشت")) {
            return "memory";
        }

        if (q.contains("safety") || q.contains("firewall") ||
                q.contains("حفاظت")) {
            return "safety";
        }

        String userContext = context == null ? "" : context;
        int assistantStart = userContext.indexOf("\nassistant:");

        if (assistantStart >= 0) {
            userContext = userContext.substring(0, assistantStart);
        }

        userContext = userContext.replaceFirst(
            "(?i)^user:\\s*", "");

        List<String> words = analyzer.keywords(userContext);
        StringBuilder topic = new StringBuilder();

        for (String word : words) {
            if ("user".equals(word) || "assistant".equals(word)) {
                continue;
            }

            if (topic.length() > 0) topic.append(" ");
            topic.append(word);

            if (topic.toString().split("\\s+").length >= 4) {
                break;
            }
        }

        return topic.length() == 0
            ? "conversation" : topic.toString();
    }

    private String summarize(String context) {
        String clean = context.replace('\n', ' ').trim();

        if (clean.length() > 180) {
            return clean.substring(0, 177) + "...";
        }

        return clean;
    }
}
