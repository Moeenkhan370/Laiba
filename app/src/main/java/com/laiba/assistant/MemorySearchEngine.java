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

    private static final int PAGE_SIZE = 3;


    public JSONObject search(
            List<MemoryRecord> records, String query, int offset) {

        JSONObject output = new JSONObject();

        try {
            if (records == null || records.isEmpty()) {
                output.put("status", "not_found");
                output.put("message",
                    "No daily memory records were available.");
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

            boolean broadRecall = isBroadRecallQuery(safeQuery);
            boolean hasTerms =
                analyzer.hasSearchTerms(safeQuery) && !broadRecall;

            List<Candidate> candidates = new ArrayList<>();

            /*
             * Build one candidate from each consecutive user turn.
             * Filter individual records before constructing its context.
             */
            for (int i = 0; i < records.size();) {

                if (!"user".equalsIgnoreCase(
                        records.get(i).getRole())) {
                    i++;
                    continue;
                }

                List<MemoryRecord> userGroup = new ArrayList<>();
                List<MemoryRecord> assistantGroup = new ArrayList<>();

                while (i < records.size() &&
                        "user".equalsIgnoreCase(
                            records.get(i).getRole())) {
                    userGroup.add(records.get(i++));
                }

                while (i < records.size() &&
                        "assistant".equalsIgnoreCase(
                            records.get(i).getRole())) {
                    assistantGroup.add(records.get(i++));
                }

                StringBuilder context = new StringBuilder();
                StringBuilder userText = new StringBuilder();

                String matchedTimestamp = null;
                String matchedSource = null;

                int userMessageCount = 0;
                int assistantMessageCount = 0;
                double bestScore = 0.0;

                // Only matching user messages enter the context.
                for (MemoryRecord record : userGroup) {

                    if (range != null &&
                            !range.includes(record.getTimestamp())) {
                        continue;
                    }

                    double messageScore = hasTerms
                        ? analyzer.score(safeQuery, record.getText())
                        : 0.0;

                    if (hasTerms && messageScore <= 0.0) {
                        continue;
                    }

                    appendContext(context, "user", record.getText());
                    appendContext(userText, "user", record.getText());

                    userMessageCount++;

                    if (matchedTimestamp == null) {
                        matchedTimestamp = record.getTimestamp();
                        matchedSource = record.getSourceFile();
                    }

                    bestScore = Math.max(bestScore, messageScore);
                }

                // Attach only assistant records inside the requested range.
                if (userMessageCount > 0) {

                    for (MemoryRecord reply : assistantGroup) {

                        if (range != null &&
                                !range.includes(reply.getTimestamp())) {
                            continue;
                        }

                        appendContext(
                            context, "assistant", reply.getText());

                        assistantMessageCount++;
                    }
                }

                /*
                 * If the topic appears only in Laiba's reply,
                 * retain that matching reply without leaking an
                 * out-of-range user message into the context.
                 */
                if (userMessageCount == 0 && hasTerms) {

                    for (MemoryRecord reply : assistantGroup) {

                        if (range != null &&
                                !range.includes(reply.getTimestamp())) {
                            continue;
                        }

                        double replyScore =
                            analyzer.score(safeQuery, reply.getText());

                        if (replyScore <= 0.0) {
                            continue;
                        }

                        appendContext(
                            context, "assistant", reply.getText());

                        appendContext(
                            userText, "assistant", reply.getText());

                        assistantMessageCount++;
                        bestScore = Math.max(bestScore, replyScore);

                        if (matchedTimestamp == null) {
                            matchedTimestamp = reply.getTimestamp();
                            matchedSource = reply.getSourceFile();
                        }
                    }
                }

                if (context.length() == 0) {
                    continue;
                }

                double score = hasTerms
                    ? bestScore
                    : ((range != null || broadRecall) ? 0.5 : 0.0);

                if (score <= 0.0) {
                    continue;
                }

                Candidate candidate = new Candidate();

                candidate.timestamp = matchedTimestamp;
                candidate.source = matchedSource;
                candidate.context = context.toString();
                candidate.score = score;

                candidate.topic = identifyTopic(
                    safeQuery, userText.toString());

                candidate.userMessageCount = userMessageCount;
                candidate.assistantMessageCount =
                    assistantMessageCount;

                candidates.add(candidate);
            }

            Collections.sort(
                candidates,
                new Comparator<Candidate>() {
                    @Override
                    public int compare(Candidate a, Candidate b) {
                        int relevance =
                            Double.compare(b.score, a.score);

                        if (relevance != 0) {
                            return relevance;
                        }

                        return b.timestamp.compareTo(a.timestamp);
                    }
                }
            );

            // Deduplicate before calculating pagination offsets.
            List<Candidate> uniqueCandidates = new ArrayList<>();
            Set<String> seen = new HashSet<>();

            for (Candidate candidate : candidates) {
                String key =
                    candidate.source + "|" + candidate.context;

                if (seen.add(key)) {
                    uniqueCandidates.add(candidate);
                }
            }

            JSONArray results = new JSONArray();
            JSONArray choices = new JSONArray();

            int safeOffset = Math.max(
                0, Math.min(offset, uniqueCandidates.size()));

            int pageEnd = safeOffset +
                Math.min(PAGE_SIZE,
                    uniqueCandidates.size() - safeOffset);

            for (int index = safeOffset; index < pageEnd; index++) {

                Candidate candidate = uniqueCandidates.get(index);
                JSONObject item = new JSONObject();

                item.put(
                    "date",
                    MemoryAnalyzer.readableDate(candidate.timestamp)
                );

                item.put("context", candidate.context);
                item.put("source", candidate.source);
                item.put("topic", candidate.topic);

                item.put(
                    "user_message_count",
                    candidate.userMessageCount
                );

                item.put(
                    "assistant_message_count",
                    candidate.assistantMessageCount
                );

                item.put(
                    "relevance",
                    Math.round(candidate.score * 10.0) / 10.0
                );

                results.put(item);
            }

            output.put("page_offset", safeOffset);
            output.put("page_size", results.length());
            output.put("next_offset", pageEnd);
            output.put("total_matches", uniqueCandidates.size());
            output.put("has_more",
                uniqueCandidates.size() > pageEnd);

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

            for (Candidate candidate : uniqueCandidates) {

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

            output.put("matched_conversations",
                uniqueCandidates.size());

            output.put("user_message_count", totalUserMessages);
            output.put("assistant_message_count", totalAssistantMessages);

            output.put("total_message_count",
                totalUserMessages + totalAssistantMessages);

            output.put("has_more",
                uniqueCandidates.size() > pageEnd);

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
                output.put("message", "Local memory search failed.");
                output.put("results", new JSONArray());
                output.put("choices", new JSONArray());
            } catch (Exception ignored) {
            }
        }

        return output;
    }

    private void appendContext(
            StringBuilder builder, String role, String text) {

        if (builder.length() > 0) {
            builder.append('\n');
        }

        builder.append(role).append(": ").append(text);
    }

    private boolean isBroadRecallQuery(String query) {

        String q = MemoryAnalyzer.normalize(query);

        String[] markers = {
            "what were we talking about",
            "what did we talk about",
            "what did we discuss",
            "what have we discussed",
            "what was our conversation",
            "remind me what",
            "i don't remember",
            "i do not remember",
            "ہم کیا بات کر رہے تھے",
            "ہم کس بارے میں بات",
            "پچھلی گفتگو یاد",
            "مجھے یاد نہیں",
            "یاد نہیں آ رہا",
            "یاد نہیں آرہا",
            "کس بارے میں بات",
            "ہم نے کیا بات",
            "ہماری گفتگو کیا تھی",
            "हम क्या बात कर रहे थे",
            "हम किस बारे में बात",
            "मुझे याद नहीं",
            "याद नहीं आ रहा",
            "पिछली बातचीत"
        };

        for (String marker : markers) {
            if (q.contains(marker)) {
                return true;
            }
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
        String q = MemoryAnalyzer.normalize(query);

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

        String userContext = context == null ? "" : context;
        int assistantStart = userContext.indexOf("\\nassistant:");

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
