/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.export;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Base64;

/** Downloads Jira attachment blobs, using API-token basic auth when configured. */
public class JiraDownloader {

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(30))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
    private final String authHeader; // null for anonymous (public attachments)

    public JiraDownloader(String email, String token) {
        if (email != null && token != null) {
            String basic = Base64.getEncoder().encodeToString((email + ":" + token).getBytes(StandardCharsets.UTF_8));
            this.authHeader = "Basic " + basic;
        } else {
            this.authHeader = null;
        }
    }

    /** Streams the URL to {@code dest} (parent created), overwriting any partial file. */
    public void download(String url, Path dest) throws IOException, InterruptedException {
        Files.createDirectories(dest.getParent());
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).GET();
        if (authHeader != null) b.header("Authorization", authHeader);
        HttpResponse<Path> resp = http.send(b.build(), HttpResponse.BodyHandlers.ofFile(dest));
        if (resp.statusCode() >= 400) {
            Files.deleteIfExists(dest);
            throw new IOException("Jira " + resp.statusCode() + " downloading " + url);
        }
    }
}
