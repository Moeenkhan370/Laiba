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

            List<Candidate> candidates = new ArrayList<>();

            // Group consecutive messages by speaker.
            // Attach the following assistant turn to the user turn.
            for (int i = 0; i < records.size();) {
                MemoryRecord first = records.get(i);
                String role = first.getRole();
                StringBuilder context = new StringBuilder();
                boolean inRange = false;

                context.append(role).append(": ");

                while (i < records.size() &&
                        role.equals(records.get(i).getRole())) {
                    MemoryRecord record = records.get(i++);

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
                    double score = hasTerms
                        ? analyzer.score(safeQuery, context.toString())
                        : (range != null ? 1.0 : 0.0);

                    if (score > 0) {
                        Candidate candidate = new Candidate();
                        candidate.timestamp = first.getTimestamp();
                        candidate.context = context.toString();
                        candidate.source = first.getSourceFile();
                        candidate.score = score;
                        candidate.topic = identifyTopic(
                            safeQuery, candidate.context);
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
                if (results.length() >= 5) break;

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

            boolean ambiguous =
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
