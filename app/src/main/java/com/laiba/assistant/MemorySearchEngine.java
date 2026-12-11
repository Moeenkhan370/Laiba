package com.laiba.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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
    }

    public JSONObject search(
            List<MemoryRecord> records, String query) {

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

            // Broad recall prompts should not be ranked using incidental
            // query words; retrieve all records matching the date window.
            boolean broadRecall = isBroadRecallQuery(safeQuery);
            boolean useKeywordScore = hasTerms && !broadRecall;

            List<Candidate> candidates = new ArrayList<>();

            // Group consecutive messages by speaker.
            // Attach the following assistant turn to the user turn.
            for (int i = 0; i < records.size();) {
                MemoryRecord first = records.get(i);
                String role = first.getRole();
                StringBuilder context = new StringBuilder();
                boolean inRange = false;
                int userMessageCount = 0;
                int assistantMessageCount = 0;

                context.append(role).append(": ");

                while (i < records.size() &&
                        role.equals(records.get(i).getRole())) {
                    MemoryRecord record = records.get(i++);

                    if ("user".equalsIgnoreCase(role)) {
                        userMessageCount++;
                    } else if ("assistant".equalsIgnoreCase(role)) {
                        assistantMessageCount++;
                    }

                    if (context.length() > role.length() + 2) {
                        context.append("\\n");
                    }
                    context.append(record.getText());

                    if (range == null ||
                            range.includes(record.getTimestamp())) {
                        inRange = true;
                    }
                }

                if ("user".equalsIgnoreCase(role) &&
                        i < records.size() &&
                        "assistant".equalsIgnoreCase(
                            records.get(i).getRole())) {

                    context.append("\\nassistant: ");

                    while (i < records.size() &&
                            "assistant".equalsIgnoreCase(
                                records.get(i).getRole())) {
                        MemoryRecord reply = records.get(i++);
                        assistantMessageCount++;

                        if (!context.toString().endsWith("assistant: ")) {
                            context.append("\\n");
                        }
                        context.append(reply.getText());

                        if (range == null ||
                                range.includes(reply.getTimestamp())) {
                            inRange = true;
                        }
                    }
                }

                if (inRange) {
                    double score = useKeywordScore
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
                        candidate.timestamp = first.getTimestamp();
                        candidate.context = context.toString();
                        candidate.source = first.getSourceFile();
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

                        return b.timestamp.compareTo(a.timestamp);
                    }
                }
            );

            JSONArray results = new JSONArray();
            JSONArray choices = new JSONArray();

            // Avoid returning duplicate conversation contexts.
            Set<String> seen = new HashSet<>();

            for (Candidate candidate : candidates) {
                if (results.length() >= 12) break;

                String key = candidate.source + "|" +
                    candidate.context;

                if (!seen.add(key)) continue;

                JSONObject item = new JSONObject();

                item.put(
                    "date",
                    MemoryAnalyzer.readableDate(candidate.timestamp)
                );

                item.put("context", candidate.context);
                item.put("source", candidate.source);
                item.put("topic", candidate.topic);
                item.put("user_message_count",
                    candidate.userMessageCount);
                item.put("assistant_message_count",
                    candidate.assistantMessageCount);

                item.put(
                    "relevance",
                    Math.round(candidate.score * 10.0) / 10.0
                );

                results.put(item);
            }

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
                        candidate.timestamp.compareTo(firstTimestamp) < 0) {
                    firstTimestamp = candidate.timestamp;
                }

                if (lastTimestamp == null ||
                        candidate.timestamp.compareTo(lastTimestamp) > 0) {
                    lastTimestamp = candidate.timestamp;
                }
            }

            output.put("matched_conversations", candidates.size());
            output.put("user_message_count", totalUserMessages);
            output.put("assistant_message_count", totalAssistantMessages);
            output.put("total_message_count",
                totalUserMessages + totalAssistantMessages);
            output.put("has_more", candidates.size() > 12);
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

    private boolean isBroadRecallQuery(String query) {
        String q = MemoryAnalyzer.normalize(query);

        String[] markers = {
            "what were we talking about",
            "what did we talk about",
            "what have we discussed",
            "what was our conversation",
            "i don't remember",
            "i do not remember",
            "remind me what",
            "ہم کیا بات کر رہے تھے",
            "ہم کس بارے میں بات",
            "پچھلی گفتگو یاد",
            "مجھے یاد نہیں",
            "یاد نہیں آ رہا",
            "یاد نہیں آرہا",
            "کس بارے میں بات",
            "ہم نے کیا بات",
            "हम क्या बात कर रहे थे",
            "हम किस बारे में बात",
            "मुझे याद नहीं",
            "याद नहीं आ रहा",
            "पिछली बातचीत"
        };

        for (String marker : markers) {
            if (q.contains(marker)) return true;
        }

        return false;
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

        String q = MemoryAnalyzer.normalize(query);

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

        // For broad recall questions, derive the choice label from
        // the actual user-side text instead of returning a generic label.
        String userText = context;
        int assistantStart = userText.indexOf("\\nassistant: ");
        if (assistantStart >= 0) {
            userText = userText.substring(0, assistantStart);
        }

        userText = userText.replaceFirst("(?is)^user:\\s*", "").trim();
        userText = userText.replaceAll("\\s+", " ");

        if (!userText.isEmpty()) {
            String[] sentences = userText.split("(?<=[.!?؟])\\s+");
            String label = sentences[0].trim();
            if (label.length() > 72) {
                label = label.substring(0, 69).trim() + "...";
            }
            return label.isEmpty() ? "conversation topic" : label;
        }

        return "conversation topic";
    }

    private String summarize(String context) {
        String clean = context.replace('\n', ' ').trim();

        if (clean.length() > 180) {
            return clean.substring(0, 177) + "...";
        }

        return clean;
    }
}
