package com.laiba.assistant;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.select.Elements;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import okhttp3.Call;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

public final class WebSearchManager {

    private static final String TAG = "LAIBA_WEB_SEARCH";
    private static final String LITE_ENDPOINT =
        "https://lite.duckduckgo.com/lite/";
    private static final String HTML_ENDPOINT =
        "https://html.duckduckgo.com/html/";

    private static final int MIN_PRIMARY_RESULTS = 6;
    private static final int MAX_RESULTS = 10;

    private static final OkHttpClient CLIENT =
        new OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .build();

    private static final Handler MAIN =
        new Handler(Looper.getMainLooper());

    private WebSearchManager() {}

    public static final class Result {
        public final int position;
        public final String title;
        public final String snippet;
        public final String url;
        public final String domain;

        Result(int position, String title, String snippet, String url) {
            this.position = position;
            this.title = title;
            this.snippet = snippet;
            this.url = url;
            this.domain = getDomain(url);
        }
    }

    public static final class SearchResponse {
        public final String query;
        public final String provider;
        public final int rawResultCount;
        public final int uniqueResultCount;
        public final int duplicatesRemoved;
        public final List<Result> results;

        SearchResponse(
                String query,
                String provider,
                int rawResultCount,
                int uniqueResultCount,
                int duplicatesRemoved,
                List<Result> results) {
            this.query = query;
            this.provider = provider;
            this.rawResultCount = rawResultCount;
            this.uniqueResultCount = uniqueResultCount;
            this.duplicatesRemoved = duplicatesRemoved;
            this.results = results;
        }
    }

    public interface Callback {
        void onSuccess(SearchResponse response);
        void onError(String message);
    }

    private interface EndpointCallback {
        void onComplete(List<ParsedResult> results, String error);
    }

    private static final class ParsedResult {
        final String title;
        final String snippet;
        final String url;

        ParsedResult(String title, String snippet, String url) {
            this.title = title;
            this.snippet = snippet;
            this.url = url;
        }
    }

    public static void search(String query, Callback callback) {
        if (callback == null) return;

        final String cleanQuery = normalizeWhitespace(query);
        if (cleanQuery.isEmpty()) {
            deliverError(callback, "Search query is empty.");
            return;
        }

        fetchEndpoint(LITE_ENDPOINT, cleanQuery,
            new EndpointCallback() {
                @Override
                public void onComplete(
                        List<ParsedResult> primary,
                        String primaryError) {

                    if (countUniqueResults(primary) >= MIN_PRIMARY_RESULTS) {
                        deliverSuccess(
                            cleanQuery,
                            "DuckDuckGo Lite",
                            primary,
                            false,
                            callback
                        );
                        return;
                    }

                    Log.i(TAG,
                        "PRIMARY_RESULTS_LOW count=" + primary.size()
                        + " fallback=HTML");

                    fetchEndpoint(HTML_ENDPOINT, cleanQuery,
                        new EndpointCallback() {
                            @Override
                            public void onComplete(
                                    List<ParsedResult> fallback,
                                    String fallbackError) {

                                List<ParsedResult> combined =
                                    new ArrayList<>(primary);
                                combined.addAll(fallback);

                                if (combined.isEmpty()) {
                                    String message =
                                        fallbackError != null
                                            ? fallbackError
                                            : primaryError != null
                                                ? primaryError
                                                : "The search provider returned no readable results.";
                                    deliverError(callback, message);
                                    return;
                                }

                                deliverSuccess(
                                    cleanQuery,
                                    "DuckDuckGo Lite + HTML fallback",
                                    combined,
                                    true,
                                    callback
                                );
                            }
                        }
                    );
                }
            }
        );
    }

    private static void fetchEndpoint(
            String endpoint,
            String query,
            EndpointCallback callback) {
        try {
            String encoded = URLEncoder.encode(
                query,
                StandardCharsets.UTF_8.name()
            );

            Request request = new Request.Builder()
                .url(endpoint + "?q=" + encoded)
                .header("User-Agent", "Mozilla/5.0 (Android) LaibaAssistant/1.0")
                .header("Accept", "text/html,application/xhtml+xml")
                .header("Accept-Language", "en-US,en;q=0.9")
                .get()
                .build();

            CLIENT.newCall(request).enqueue(new okhttp3.Callback() {
                @Override
                public void onFailure(Call call, java.io.IOException error) {
                    Log.w(TAG,
                        "ENDPOINT_FAILED host=" + safeHost(endpoint)
                        + " reason=" + error.getClass().getSimpleName());
                    callback.onComplete(
                        Collections.<ParsedResult>emptyList(),
                        "Search connection failed."
                    );
                }

                @Override
                public void onResponse(Call call, Response response) {
                    try (Response res = response) {
                        if (!res.isSuccessful() || res.body() == null) {
                            callback.onComplete(
                                Collections.<ParsedResult>emptyList(),
                                "Search provider HTTP error: " + res.code()
                            );
                            return;
                        }

                        String html = res.body().string();
                        List<ParsedResult> parsed = parse(html, endpoint);

                        Log.i(TAG,
                            "ENDPOINT_PARSED host=" + safeHost(endpoint)
                            + " http=" + res.code()
                            + " results=" + parsed.size());

                        callback.onComplete(parsed, null);

                    } catch (Exception error) {
                        Log.e(TAG, "Endpoint response parsing failed", error);
                        callback.onComplete(
                            Collections.<ParsedResult>emptyList(),
                            "Unable to read search results."
                        );
                    }
                }
            });

        } catch (Exception error) {
            Log.e(TAG, "Unable to prepare search request", error);
            callback.onComplete(
                Collections.<ParsedResult>emptyList(),
                "Unable to prepare search request."
            );
        }
    }

    private static List<ParsedResult> parse(
            String html,
            String baseUrl) {
        List<ParsedResult> results = new ArrayList<>();
        if (html == null || html.trim().isEmpty()) return results;

        Document document = Jsoup.parse(html, baseUrl);
        Elements anchors = document.select(
            "a.result-link, a.result__a"
        );

        for (Element anchor : anchors) {
            String title = normalizeWhitespace(anchor.text());
            String url = resolveResultUrl(anchor.attr("href"), baseUrl);

            if (title.isEmpty() || url.isEmpty()) continue;

            String snippet = extractSnippet(anchor);
            results.add(new ParsedResult(title, snippet, url));
        }

        return results;
    }

    private static String extractSnippet(Element anchor) {
        Element resultContainer = anchor.closest("div.result");
        if (resultContainer != null) {
            Element snippet = resultContainer.selectFirst(
                ".result__snippet, .result-snippet"
            );
            if (snippet != null) {
                String text = normalizeWhitespace(snippet.text());
                if (!text.isEmpty()) return text;
            }
        }

        Element row = anchor.closest("tr");
        if (row != null) {
            Element sameRowSnippet = row.selectFirst(".result-snippet");
            if (sameRowSnippet != null) {
                String text = normalizeWhitespace(sameRowSnippet.text());
                if (!text.isEmpty()) return text;
            }

            Element sibling = row.nextElementSibling();
            int inspected = 0;
            while (sibling != null && inspected < 4) {
                if (sibling.selectFirst(
                        "a.result-link, a.result__a") != null) {
                    break;
                }

                Element snippet = sibling.selectFirst(
                    ".result-snippet, .result__snippet"
                );
                if (snippet != null) {
                    String text = normalizeWhitespace(snippet.text());
                    if (!text.isEmpty()) return text;
                }

                sibling = sibling.nextElementSibling();
                inspected++;
            }
        }

        Element parent = anchor.parent();
        int depth = 0;
        while (parent != null && depth < 4) {
            Element snippet = parent.selectFirst(
                ".result__snippet, .result-snippet"
            );
            if (snippet != null && snippet != anchor) {
                String text = normalizeWhitespace(snippet.text());
                if (!text.isEmpty()) return text;
            }
            parent = parent.parent();
            depth++;
        }

        return "";
    }

    private static String resolveResultUrl(
            String href,
            String baseUrl) {
        if (href == null || href.trim().isEmpty()) return "";

        String candidate = href.trim();
        try {
            if (candidate.startsWith("//")) {
                candidate = "https:" + candidate;
            }

            URI parsed = new URI(candidate);
            if (!parsed.isAbsolute()) {
                parsed = new URI(baseUrl).resolve(parsed);
            }

            for (int depth = 0; depth < 2; depth++) {
                String host = parsed.getHost();
                String path = parsed.getPath();
                if (host == null ||
                        !host.toLowerCase(Locale.ROOT).endsWith("duckduckgo.com") ||
                        path == null || !path.startsWith("/l/")) {
                    break;
                }

                String destination = getQueryParameter(
                    parsed.getRawQuery(), "uddg"
                );
                if (destination.isEmpty()) break;

                candidate = URLDecoder.decode(
                    destination,
                    StandardCharsets.UTF_8.name()
                );
                parsed = new URI(candidate);
            }

            return cleanDestinationUrl(parsed);

        } catch (Exception error) {
            return "";
        }
    }

    private static String cleanDestinationUrl(URI uri) {
        if (uri == null) return "";

        String scheme = uri.getScheme();
        String host = uri.getHost();

        if (scheme == null || host == null ||
                (!"http".equalsIgnoreCase(scheme)
                && !"https".equalsIgnoreCase(scheme))
                || uri.getUserInfo() != null) {
            return "";
        }

        scheme = scheme.toLowerCase(Locale.ROOT);
        host = host.toLowerCase(Locale.ROOT);

        int port = uri.getPort();
        if (("http".equals(scheme) && port == 80)
                || ("https".equals(scheme) && port == 443)) {
            port = -1;
        }

        String path = uri.getRawPath();
        if (path == null || path.isEmpty()) path = "/";

        String query = removeTrackingParameters(uri.getRawQuery());

        StringBuilder clean = new StringBuilder();
        clean.append(scheme).append("://").append(host);
        if (port != -1) clean.append(':').append(port);
        clean.append(path);
        if (!query.isEmpty()) clean.append('?').append(query);

        return clean.toString();
    }

    private static String removeTrackingParameters(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) return "";

        StringBuilder clean = new StringBuilder();
        String[] parts = rawQuery.split("&");
        for (String part : parts) {
            if (part.isEmpty()) continue;

            int equals = part.indexOf('=');
            String rawName = equals >= 0
                ? part.substring(0, equals) : part;

            String name;
            try {
                name = URLDecoder.decode(
                    rawName,
                    StandardCharsets.UTF_8.name()
                ).toLowerCase(Locale.ROOT);
            } catch (Exception error) {
                name = rawName.toLowerCase(Locale.ROOT);
            }

            if (isTrackingParameter(name)) continue;

            if (clean.length() > 0) clean.append('&');
            clean.append(part);
        }

        return clean.toString();
    }

    private static boolean isTrackingParameter(String name) {
        return name.startsWith("utm_")
            || "fbclid".equals(name)
            || "gclid".equals(name)
            || "dclid".equals(name)
            || "msclkid".equals(name)
            || "srsltid".equals(name)
            || "igshid".equals(name)
            || "yclid".equals(name)
            || "mc_cid".equals(name)
            || "mc_eid".equals(name)
            || "mkt_tok".equals(name)
            || "ref_src".equals(name)
            || "tracking_id".equals(name)
            || "vero_id".equals(name)
            || "vero_conv".equals(name);
    }

    private static String canonicalUrlKey(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();

            if (("http".equals(scheme) && port == 80)
                    || ("https".equals(scheme) && port == 443)) {
                port = -1;
            }

            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) path = "/";

            List<String> queryParts = new ArrayList<>();
            String query = removeTrackingParameters(uri.getRawQuery());
            if (!query.isEmpty()) {
                Collections.addAll(queryParts, query.split("&"));
                Collections.sort(queryParts, String.CASE_INSENSITIVE_ORDER);
            }

            StringBuilder key = new StringBuilder();
            key.append(scheme).append("://").append(host);
            if (port != -1) key.append(':').append(port);
            key.append(path);

            if (!queryParts.isEmpty()) {
                key.append('?');
                for (int i = 0; i < queryParts.size(); i++) {
                    if (i > 0) key.append('&');
                    key.append(queryParts.get(i));
                }
            }
            return key.toString();

        } catch (Exception error) {
            return url;
        }
    }

    private static int countUniqueResults(List<ParsedResult> results) {
        Set<String> seenUrls = new HashSet<>();
        Set<String> seenContent = new HashSet<>();
        int count = 0;

        for (ParsedResult item : results) {
            String urlKey = canonicalUrlKey(item.url);
            if (urlKey.isEmpty() || !seenUrls.add(urlKey)) continue;

            if (!item.snippet.isEmpty()) {
                String contentKey = getDomain(item.url) + "|"
                    + normalizeFingerprint(item.title) + "|"
                    + normalizeFingerprint(item.snippet);
                if (!seenContent.add(contentKey)) continue;
            }

            count++;
        }
        return count;
    }

    private static void deliverSuccess(
            String query,
            String provider,
            List<ParsedResult> rawResults,
            boolean fallbackUsed,
            Callback callback) {
        List<Result> unique = new ArrayList<>();
        Set<String> seenUrls = new HashSet<>();
        Set<String> seenContent = new HashSet<>();
        int duplicatesRemoved = 0;

        for (ParsedResult item : rawResults) {
            String urlKey = canonicalUrlKey(item.url);
            if (urlKey.isEmpty() || !seenUrls.add(urlKey)) {
                duplicatesRemoved++;
                continue;
            }

            String contentKey = "";
            if (!item.snippet.isEmpty()) {
                contentKey = getDomain(item.url) + "|"
                    + normalizeFingerprint(item.title) + "|"
                    + normalizeFingerprint(item.snippet);
            }

            if (!contentKey.isEmpty() && !seenContent.add(contentKey)) {
                duplicatesRemoved++;
                continue;
            }

            if (unique.size() < MAX_RESULTS) {
                unique.add(new Result(
                    unique.size() + 1,
                    item.title,
                    item.snippet,
                    item.url
                ));
            }
        }

        if (unique.isEmpty()) {
            deliverError(callback, "No usable search results were found.");
            return;
        }

        SearchResponse response = new SearchResponse(
            query,
            provider,
            rawResults.size(),
            countUniqueResults(rawResults),
            duplicatesRemoved,
            unique
        );

        Log.i(TAG,
            "SEARCH_COMPLETE query_chars=" + query.length()
            + " raw=" + response.rawResultCount
            + " unique=" + response.results.size()
            + " duplicates_removed=" + response.duplicatesRemoved
            + " provider=" + response.provider);

        MAIN.post(() -> callback.onSuccess(response));
    }

    private static void deliverError(Callback callback, String message) {
        MAIN.post(() -> callback.onError(message));
    }

    private static String normalizeWhitespace(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").trim();
    }

    private static String normalizeFingerprint(String value) {
        return normalizeWhitespace(value)
            .toLowerCase(Locale.ROOT)
            .replaceAll("[^\\p{L}\\p{N}]+", " ")
            .trim();
    }

    private static String getDomain(String url) {
        try {
            URI uri = new URI(url);
            return uri.getHost() == null
                ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        } catch (Exception error) {
            return "";
        }
    }

    private static String getQueryParameter(
            String rawQuery,
            String wantedName) {
        if (rawQuery == null || rawQuery.isEmpty()) return "";

        for (String part : rawQuery.split("&")) {
            int equals = part.indexOf('=');
            if (equals < 0) continue;

            try {
                String name = URLDecoder.decode(
                    part.substring(0, equals),
                    StandardCharsets.UTF_8.name()
                );
                if (wantedName.equals(name)) {
                    return part.substring(equals + 1);
                }
            } catch (Exception ignored) {
                // Ignore malformed query parameters.
            }
        }
        return "";
    }

    private static String safeHost(String endpoint) {
        try {
            String host = new URI(endpoint).getHost();
            return host == null ? "unknown" : host;
        } catch (Exception error) {
            return "unknown";
        }
    }
}
