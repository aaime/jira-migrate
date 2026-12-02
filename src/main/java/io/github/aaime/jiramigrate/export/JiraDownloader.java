/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.TRUNCATE_EXISTING;
import static java.nio.file.StandardOpenOption.WRITE;

import io.github.aaime.jiramigrate.HttpRetry;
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
    private final HttpRetry retry = new HttpRetry(http);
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
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url))
                .timeout(Duration.ofMinutes(2))
                .GET();
        if (authHeader != null) b.header("Authorization", authHeader);
        // ofFile(dest) alone does not truncate, so a retry would keep the tail of a longer error page
        HttpResponse<Path> resp =
                retry.send(b.build(), HttpResponse.BodyHandlers.ofFile(dest, CREATE, WRITE, TRUNCATE_EXISTING));
        if (resp.statusCode() >= 400) {
            String body = errorBody(dest);
            Files.deleteIfExists(dest);
            String detail = body.isEmpty() ? "" : ": " + body;
            throw new IOException("Jira " + resp.statusCode() + " downloading " + url + detail);
        }
    }

    // The error body was streamed to dest; read a leading snippet so the failure carries Jira's own message (the XML
    // view returns an HTML/text error page), capped so a stray large body never floods the log.
    private static String errorBody(Path dest) {
        try {
            byte[] bytes = Files.readAllBytes(dest);
            String text = new String(bytes, 0, Math.min(bytes.length, 2000), StandardCharsets.UTF_8).strip();
            return text.replaceAll("\\s+", " ");
        } catch (IOException e) {
            return "";
        }
    }
}
