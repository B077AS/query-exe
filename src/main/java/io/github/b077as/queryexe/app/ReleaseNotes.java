package io.github.b077as.queryexe.app;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

/**
 * The release notes people read in Settings → Updates: the published GitHub releases of this project (version, date and the Markdown
 * text the author wrote). Fetched when the page is opened and kept for the rest of the run; "Try again" fetches anew.
 */
public final class ReleaseNotes {

    private static final URI RELEASES = URI.create("https://api.github.com/repos/B077AS/query-exe/releases?per_page=30");
    private static final Duration TIMEOUT = Duration.ofSeconds(15);

    private final HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).followRedirects(HttpClient.Redirect.NORMAL).build();
    private volatile List<Map<String, String>> cached;

    /** One entry per published release (drafts and pre-releases left out), newest first: version, date (ISO), body (Markdown), url. */
    public List<Map<String, String>> releases(boolean refresh) {
        List<Map<String, String>> have = cached;
        if (have != null && !refresh) {
            return have;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(RELEASES).timeout(TIMEOUT)
                    .header("Accept", "application/vnd.github+json").header("User-Agent", "QueryExe").GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("Could not load the release notes: GitHub answered " + response.statusCode() + ".");
            }
            cached = parse(response.body());
            return cached;
        } catch (IOException e) {
            throw new IllegalStateException("Could not load the release notes: GitHub could not be reached.", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Could not load the release notes.", e);
        }
    }

    static List<Map<String, String>> parse(String json) {
        List<Map<String, String>> out = new ArrayList<>();
        JsonArray array = JsonParser.parseString(json).getAsJsonArray();
        for (JsonElement element : array) {
            JsonObject release = element.getAsJsonObject();
            if (flag(release, "draft") || flag(release, "prerelease")) {
                continue;
            }
            String tag = text(release, "tag_name");
            if (tag.isEmpty()) {
                continue;
            }
            out.add(Map.of("version", tag.startsWith("v") ? tag.substring(1) : tag, "date", text(release, "published_at"),
                    "body", text(release, "body"), "url", text(release, "html_url")));
        }
        return out;
    }

    private static boolean flag(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() && o.get(key).getAsBoolean();
    }

    private static String text(JsonObject o, String key) {
        return o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
    }
}
