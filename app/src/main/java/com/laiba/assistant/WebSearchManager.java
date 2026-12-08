package com.laiba.assistant;

import android.os.Handler;
import android.os.Looper;
import android.text.Html;
import android.util.Log;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import okhttp3.Call;
import okhttp3.Callback;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;

import java.io.IOException;
import java.util.concurrent.TimeUnit;

public final class WebSearchManager {

    private static final String TAG = "LAIBA_WEB_SEARCH";
    private static final String ENDPOINT =
        "https://lite.duckduckgo.com/lite/";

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
        public final String title;
        public final String snippet;
        public final String url;

        public Result(String title, String snippet, String url) {
            this.title = title;
            this.snippet = snippet;
            this.url = url;
        }
    }

    public interface Callback {
        void onSuccess(List<Result> results);
        void onError(String message);
    }

    public static void search(String query, Callback callback) {
        if (callback == null) return;

        if (query == null || query.trim().isEmpty()) {
            MAIN.post(() -> callback.onError(
                "Search query is empty."
            ));
            return;
        }

        try {
            String encoded = URLEncoder.encode(
                query.trim(),
                StandardCharsets.UTF_8.name()
            );

            Request request = new Request.Builder()
                .url(ENDPOINT + "?q=" + encoded)
                .header("User-Agent", "Mozilla/5.0")
                .header("Accept", "text/html")
                .get()
                .build();

            CLIENT.newCall(request).enqueue(new okhttp3.Callback() {
                @Override
                public void onFailure(Call call, IOException error) {
                    Log.e(TAG, "Search request failed", error);
                    MAIN.post(() -> callback.onError(
                        "DuckDuckGo connection failed."
                    ));
                }

                @Override
                public void onResponse(
                        Call call, Response response) {

                    try (Response res = response) {
                        if (!res.isSuccessful() ||
                                res.body() == null) {
                            MAIN.post(() -> callback.onError(
                                "DuckDuckGo HTTP error: "
                                + res.code()
                            ));
                            return;
                        }

                        String html = res.body().string();
                        List<Result> results = parse(html);

                        if (results.isEmpty()) {
                            MAIN.post(() -> callback.onError(
                                "No search results were parsed."
                            ));
                            return;
                        }

                        MAIN.post(() ->
                            callback.onSuccess(results)
                        );

                    } catch (Exception error) {
                        Log.e(TAG, "Search parsing failed", error);
                        MAIN.post(() -> callback.onError(
                            "Unable to read search results."
                        ));
                    }
                }
            });

        } catch (Exception error) {
            MAIN.post(() -> callback.onError(
                "Unable to prepare search request."
            ));
        }
    }

    private static List<Result> parse(String html) {
        List<Result> results = new ArrayList<>();

        Pattern anchorPattern = Pattern.compile(
            "<a\\b([^>]*)>(.*?)</a>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
        );

        Pattern classPattern = Pattern.compile(
            "class=[\\\"']([^\\\"']*)[\\\"']",
            Pattern.CASE_INSENSITIVE
        );

        Pattern hrefPattern = Pattern.compile(
            "href=[\\\"']([^\\\"']+)[\\\"']",
            Pattern.CASE_INSENSITIVE
        );

        Pattern snippetPattern = Pattern.compile(
            "<td[^>]*class=[\\\"'][^\\\"']*result-snippet"
            + "[^\\\"']*[\\\"'][^>]*>(.*?)</td>",
            Pattern.CASE_INSENSITIVE | Pattern.DOTALL
        );

        List<String> titles = new ArrayList<>();
        List<String> urls = new ArrayList<>();

        Matcher anchors = anchorPattern.matcher(html);

        while (anchors.find()) {
            String attributes = anchors.group(1);
            String inner = anchors.group(2);

            Matcher classMatch = classPattern.matcher(attributes);
            if (!classMatch.find()) continue;

            if (!classMatch.group(1).contains("result-link")) {
                continue;
            }

            Matcher hrefMatch = hrefPattern.matcher(attributes);
            if (!hrefMatch.find()) continue;

            String url = clean(hrefMatch.group(1));
            String title = clean(inner);

            if (url.isEmpty() || title.isEmpty()) continue;

            urls.add(url);
            titles.add(title);
        }

        List<String> snippets = new ArrayList<>();
        Matcher snippetMatcher = snippetPattern.matcher(html);

        while (snippetMatcher.find()) {
            snippets.add(clean(snippetMatcher.group(1)));
        }

        for (int i = 0; i < urls.size(); i++) {
            String snippet = i < snippets.size()
                ? snippets.get(i) : "";

            results.add(new Result(
                titles.get(i),
                snippet,
                urls.get(i)
            ));
        }

        return results;
    }

    private static String clean(String html) {
        if (html == null) return "";

        String decoded = Html.fromHtml(
            html,
            Html.FROM_HTML_MODE_LEGACY
        ).toString();

        return decoded
            .replaceAll("\\s+", " ")
            .trim();
    }
}
