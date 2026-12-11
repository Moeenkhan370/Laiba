package com.laiba.assistant;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/** Ranks compact adjacent conversation turns from locally read daily memory. */
public final class MemorySearchEngine {
    private final MemoryAnalyzer analyzer = new MemoryAnalyzer();

    private static final class Candidate {
        String timestamp;
        String context;
        String source;
        double score;
    }

    public JSONObject search(List<MemoryRecord> records, String query) {
        JSONObject output = new JSONObject();
        try {
            if (records == null || records.isEmpty()) {
                output.put("status", "not_found");
                output.put("message", "No daily memory records were available.");
                output.put("results", new JSONArray());
                return output;
            }

            MemoryAnalyzer.DateRange range = analyzer.dateRange(query);
            List<Candidate> candidates = new ArrayList<>();

            // Preserve nearby User/Laiba messages as a single conversational unit.
            for (int i = 0; i < records.size();) {
                MemoryRecord first = records.get(i);
                MemoryRecord second = i + 1 < records.size() ? records.get(i + 1) : null;

                StringBuilder context = new StringBuilder();
                context.append(first.getRole()).append(": ").append(first.getText());

                if (second != null &&
                        !first.getRole().equals(second.getRole())) {
                    context.append("\n")
                        .append(second.getRole()).append(": ")
                        .append(second.getText());
                } else {
                    second = null;
                }

                boolean inRange = range == null ||
                    range.includes(first.getTimestamp()) ||
                    (second != null && range.includes(second.getTimestamp()));

                if (inRange) {
                    double score = analyzer.score(query, context.toString());
                    if (score > 0) {
                        Candidate c = new Candidate();
                        c.timestamp = first.getTimestamp();
                        c.context = context.toString();
                        c.source = first.getSourceFile();
                        c.score = score;
                        candidates.add(c);
                    }
                }

                i += second == null ? 1 : 2;
            }

            Collections.sort(candidates, new Comparator<Candidate>() {
                @Override public int compare(Candidate a, Candidate b) {
                    int byScore = Double.compare(b.score, a.score);
                    return byScore != 0 ? byScore : b.timestamp.compareTo(a.timestamp);
                }
            });

            JSONArray results = new JSONArray();
            int limit = Math.min(3, candidates.size());
            for (int i = 0; i < limit; i++) {
                Candidate c = candidates.get(i);
                JSONObject item = new JSONObject();
                item.put("date", MemoryAnalyzer.readableDate(c.timestamp));
                item.put("context", c.context);
                item.put("source", c.source);
                item.put("relevance", Math.round(c.score * 10.0) / 10.0);
                results.put(item);
            }

            String status = "not_found";
            if (limit == 1) status = "found";
            else if (limit > 1) {
                Candidate a = candidates.get(0);
                Candidate b = candidates.get(1);
                status = b.score >= a.score * 0.80 ? "ambiguous" : "found";
            }

            output.put("status", status);
            output.put("results", results);
            output.put("message", limit == 0
                ? "No matching memory was found. Do not invent an answer."
                : status.equals("ambiguous")
                    ? "Several memories may match. Present the choices and ask which one the user means."
                    : "Use only this retrieved context. If it does not fully answer the question, say so.");
        } catch (Exception error) {
            try {
                output.put("status", "error");
                output.put("message", "Local memory search failed.");
            } catch (Exception ignored) { }
        }
        return output;
    }
}
