/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Urls;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;

/**
 * Posts a breadcrumb comment back onto the original Jira issue once it has been migrated, so anyone still browsing or
 * searching the old Jira project during the transition finds a pointer to the new GitHub issue.
 */
public class JiraCommentClient {

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    private final String jiraBaseUrl;
    private final String authHeader;

    public JiraCommentClient(String jiraBaseUrl, String email, String token) {
        this.jiraBaseUrl = Urls.stripTrailingSlash(jiraBaseUrl);
        String basic = Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
        this.authHeader = "Basic " + basic;
    }

    /** Posts {@code body} (Jira wiki markup) as a comment on {@code key}. */
    public void postComment(String key, String body) throws IOException, InterruptedException {
        String payload = Json.MAPPER.writeValueAsString(Map.of("body", body));
        HttpRequest req = HttpRequest.newBuilder(URI.create(jiraBaseUrl + "/rest/api/2/issue/" + key + "/comment"))
                .header("Authorization", authHeader)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() >= 300) {
            throw new IOException("Jira " + resp.statusCode() + " posting comment on " + key + ": " + resp.body());
        }
    }
}
