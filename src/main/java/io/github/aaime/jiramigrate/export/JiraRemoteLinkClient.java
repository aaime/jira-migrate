/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import io.github.aaime.jiramigrate.HttpRetry;
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Urls;
import io.github.aaime.jiramigrate.model.Ticket.WebLink;

/**
 * Fetches an issue's Jira "Web Links" (remote issue links) via {@code GET /rest/api/2/issue/{key}/remotelink}. Not
 * exposed by the bulk XML view at all, so this is the only way to migrate them, and requires the same email/API token
 * as direct-fetch export.
 *
 * <p>One call per issue, so a full export makes thousands of them back to back; that flood trips Jira Cloud's
 * cost-based rate limit, which this instance enforces by stalling the connection rather than returning {@code 429}. A
 * minimum interval between calls ({@link #minIntervalMillis}) keeps the request rate polite enough to stay under the
 * limit. Not thread-safe: the exporter fetches web links serially on one thread.
 */
public class JiraRemoteLinkClient {

    // Polite minimum spacing between calls (~5 req/s); package-private so tests can shrink it.
    long minIntervalMillis = 200;

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    private final HttpRetry retry = new HttpRetry(http);
    private final String jiraBaseUrl;
    private final String authHeader;
    private long lastCallNanos;

    public JiraRemoteLinkClient(String jiraBaseUrl, String email, String token) {
        this.jiraBaseUrl = Urls.stripTrailingSlash(jiraBaseUrl);
        String basic = Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
        this.authHeader = "Basic " + basic;
    }

    /** Returns the web links on {@code key}, or an empty list if the issue has none. */
    public List<WebLink> fetch(String key) throws IOException, InterruptedException {
        pace();
        HttpRequest req = HttpRequest.newBuilder(URI.create(jiraBaseUrl + "/rest/api/2/issue/" + key + "/remotelink"))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", authHeader)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = retry.send(req, BodyHandlers.ofString());
        int code = resp.statusCode();
        // A 4xx other than 429 is permanent for this ticket (403 restricted, 404 gone, 401 auth), so retrying it
        // forever would wedge the whole export: log it and move on with no web links. A 429 or 5xx that survived the
        // per-request retries is a throttle still in effect - throw so the caller waits out a cooldown and retries.
        if (code != 200) {
            if (code >= 400 && code < 500 && code != 429) {
                System.err.println("no web links for " + key + " (Jira " + code + "), skipping");
                return List.of();
            }
            throw new IOException("Jira " + code + " fetching remote links for " + key);
        }
        List<WebLink> links = new ArrayList<>();
        for (JsonNode node : Json.MAPPER.readTree(resp.body())) {
            JsonNode object = node.get("object");
            if (object == null || object.get("url") == null) continue;
            WebLink link = new WebLink();
            link.url = object.get("url").asText();
            link.title = object.hasNonNull("title") ? object.get("title").asText() : link.url;
            links.add(link);
        }
        return links;
    }

    // Sleep just long enough that consecutive calls are at least minIntervalMillis apart.
    private void pace() throws InterruptedException {
        if (minIntervalMillis <= 0) return;
        if (lastCallNanos != 0) {
            long elapsedMillis = (System.nanoTime() - lastCallNanos) / 1_000_000L;
            long wait = minIntervalMillis - elapsedMillis;
            if (wait > 0) Thread.sleep(wait);
        }
        lastCallNanos = System.nanoTime();
    }
}
