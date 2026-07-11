/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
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
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Urls;
import io.github.aaime.jiramigrate.model.Ticket.WebLink;

/**
 * Fetches an issue's Jira "Web Links" (remote issue links) via {@code GET /rest/api/2/issue/{key}/remotelink}. Not
 * exposed by the bulk XML view at all, so this is the only way to migrate them, and requires the same email/API token
 * as direct-fetch export.
 */
public class JiraRemoteLinkClient {

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    private final String jiraBaseUrl;
    private final String authHeader;

    public JiraRemoteLinkClient(String jiraBaseUrl, String email, String token) {
        this.jiraBaseUrl = Urls.stripTrailingSlash(jiraBaseUrl);
        String basic = Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
        this.authHeader = "Basic " + basic;
    }

    /** Returns the web links on {@code key}, or an empty list if the issue has none. */
    public List<WebLink> fetch(String key) throws IOException, InterruptedException {
        HttpRequest req = HttpRequest.newBuilder(URI.create(jiraBaseUrl + "/rest/api/2/issue/" + key + "/remotelink"))
                .header("Authorization", authHeader)
                .header("Accept", "application/json")
                .GET()
                .build();
        HttpResponse<String> resp = http.send(req, BodyHandlers.ofString());
        if (resp.statusCode() >= 400) {
            throw new IOException("Jira " + resp.statusCode() + " fetching remote links for " + key);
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
}
