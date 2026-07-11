/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.github;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import io.github.aaime.jiramigrate.Json;

/**
 * Thin GitHub REST v3 client over the JDK {@link HttpClient}, holding only the token and target repo. Honors secondary
 * rate limits by sleeping on the {@code Retry-After} header and retrying.
 */
public class GitHubClient {

    private static final int MAX_RETRIES = 5;

    // Import polling backoff; package-private so tests can shrink the waits. A slow but healthy import is bounded
    // by wall-clock budget, not a fixed attempt count.
    long pollInitialWaitMillis = 1000;
    long pollMaxWaitMillis = 30_000;
    long pollBudgetMillis = Duration.ofMinutes(10).toMillis();

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    private final String token;
    private final String owner;
    private final String repo;
    private final String apiBase;
    private final String uploadBase;

    public GitHubClient(String token, String owner, String repo) {
        this(token, owner, repo, "https://api.github.com", "https://uploads.github.com");
    }

    GitHubClient(String token, String owner, String repo, String apiBase, String uploadBase) {
        this.token = token;
        this.owner = owner;
        this.repo = repo;
        this.apiBase = apiBase;
        this.uploadBase = uploadBase;
    }

    private String repoPath() {
        return "/repos/" + owner + "/" + repo;
    }

    /** Release id for {@code tag}, creating the release if it does not exist yet. */
    public long getOrCreateReleaseId(String tag) throws IOException, InterruptedException {
        HttpResponse<String> found =
                trySend(request(repoPath() + "/releases/tags/" + tag).GET().build());
        if (found.statusCode() == 200) {
            return Json.MAPPER.readTree(found.body()).get("id").asLong();
        }
        if (found.statusCode() != 404) {
            throw new IOException("GitHub " + found.statusCode() + " resolving release " + tag + ": " + found.body());
        }
        String payload = Json.MAPPER.writeValueAsString(
                Map.of("tag_name", tag, "name", tag, "body", "Archived attachments migrated from Jira."));
        HttpResponse<String> created = send(request(repoPath() + "/releases")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build());
        return Json.MAPPER.readTree(created.body()).get("id").asLong();
    }

    // Retry budget for the post-422 recheck: GitHub's list-assets endpoint has been observed to lag behind its own
    // uniqueness check by a moment (a POST 422s as a duplicate, yet the very next listing call does not show it
    // yet), independent of any concurrent upload on our side. Short exponential backoff rides out that window.
    private static final int RACE_RECHECK_ATTEMPTS = 4;
    long raceRecheckInitialMillis = 500; // package-private so tests can shrink the wait

    /**
     * Uploads {@code file} as a release asset and returns its browser download URL. Checks for an existing asset under
     * that name first (e.g. the ledger was reset, or the process died right after a prior upload), so a resumed run
     * never re-sends bytes GitHub already has: an asset with identical content (MD5, since the API exposes no checksum
     * of its own) is reused as-is; any other asset under that name is stale and is deleted and replaced.
     *
     * <p>Callers may run uploads concurrently (attachments have no ordering dependency on each other); two threads can
     * both see "not found" and both POST the same name, so a 422 after that check is not necessarily stale data - it
     * can mean a sibling thread's upload just won the race, or GitHub's own listing lagging behind its uniqueness
     * check. Either way, the resolution is the same the second time around: look the name up again (retrying briefly if
     * it is still not visible) and reuse it if the content matches, or replace it if not.
     */
    public String uploadReleaseAsset(long releaseId, String assetName, Path file, String contentType)
            throws IOException, InterruptedException {
        JsonNode existing = findReleaseAsset(releaseId, assetName);
        if (existing != null) {
            if (sameContent(existing, file))
                return existing.path("browser_download_url").asText();
            deleteReleaseAsset(existing.path("id").asLong());
        }
        HttpResponse<String> resp = postAsset(releaseId, assetName, file, contentType);
        if (resp.statusCode() == 422) {
            return resolveNameCollision(releaseId, assetName, file, contentType, resp);
        }
        if (resp.statusCode() >= 400) {
            throw new IOException("GitHub " + resp.statusCode() + " uploading asset " + assetName + ": " + resp.body());
        }
        return Json.MAPPER.readTree(resp.body()).get("browser_download_url").asText();
    }

    private String resolveNameCollision(
            long releaseId, String assetName, Path file, String contentType, HttpResponse<String> conflictResponse)
            throws IOException, InterruptedException {
        long backoff = raceRecheckInitialMillis;
        for (int attempt = 1; attempt <= RACE_RECHECK_ATTEMPTS; attempt++) {
            JsonNode racedWith = findReleaseAsset(releaseId, assetName);
            if (racedWith != null) {
                if (sameContent(racedWith, file)) {
                    System.out.println("asset " + assetName + " already present after a name collision (attempt "
                            + attempt + "); reusing it");
                    return racedWith.path("browser_download_url").asText();
                }
                System.out.println("asset " + assetName + " collided with different content (attempt " + attempt
                        + "); replacing it");
                deleteReleaseAsset(racedWith.path("id").asLong());
                HttpResponse<String> retry = postAsset(releaseId, assetName, file, contentType);
                if (retry.statusCode() < 400) {
                    return Json.MAPPER
                            .readTree(retry.body())
                            .get("browser_download_url")
                            .asText();
                }
                conflictResponse = retry;
                if (retry.statusCode() != 422) break;
            }
            if (attempt < RACE_RECHECK_ATTEMPTS) {
                System.out.println("asset " + assetName
                        + " reported already_exists but is not yet visible in the listing (attempt " + attempt
                        + "/" + RACE_RECHECK_ATTEMPTS + "); retrying in " + backoff + "ms");
                Thread.sleep(backoff);
                backoff *= 2;
            }
        }
        throw new IOException("GitHub " + conflictResponse.statusCode() + " uploading asset " + assetName + ": "
                + conflictResponse.body());
    }

    private boolean sameContent(JsonNode existing, Path file) throws IOException, InterruptedException {
        if (!"uploaded".equals(existing.path("state").asText())) return false;
        if (existing.path("size").asLong() != Files.size(file)) return false;
        byte[] remote = downloadAssetBytes(existing.path("id").asLong());
        return Arrays.equals(md5(remote), md5(Files.readAllBytes(file)));
    }

    private byte[] downloadAssetBytes(long assetId) throws IOException, InterruptedException {
        HttpRequest req = request(repoPath() + "/releases/assets/" + assetId)
                .header("Accept", "application/octet-stream")
                .GET()
                .build();
        HttpResponse<byte[]> resp;
        try {
            resp = http.send(req, HttpResponse.BodyHandlers.ofByteArray());
        } catch (IOException e) {
            throw new IOException("Cannot download release asset " + assetId + " for content check", e);
        }
        if (resp.statusCode() >= 400) {
            throw new IOException("GitHub " + resp.statusCode() + " downloading release asset " + assetId);
        }
        return resp.body();
    }

    private static byte[] md5(byte[] content) {
        try {
            return MessageDigest.getInstance("MD5").digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e); // MD5 is guaranteed present on every JDK
        }
    }

    private HttpResponse<String> postAsset(long releaseId, String assetName, Path file, String contentType)
            throws IOException, InterruptedException {
        String url = uploadBase + repoPath() + "/releases/" + releaseId + "/assets?name="
                + URLEncoder.encode(assetName, StandardCharsets.UTF_8);
        return trySend(request(url)
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofFile(file))
                .build());
    }

    // Follows the "Link: rel=next" header GitHub returns, rather than assuming a fixed page/per_page contract; a
    // release with over 100 assets otherwise silently truncates this scan to the first page.
    private JsonNode findReleaseAsset(long releaseId, String assetName) throws IOException, InterruptedException {
        String url = apiBase + repoPath() + "/releases/" + releaseId + "/assets?per_page=100";
        while (url != null) {
            HttpResponse<String> resp = send(request(url).GET().build());
            JsonNode assets = Json.MAPPER.readTree(resp.body());
            if (assets.isArray()) {
                for (JsonNode a : assets) {
                    if (assetName.equals(a.path("name").asText())) return a;
                }
            }
            url = nextPageUrl(resp);
        }
        return null;
    }

    private static String nextPageUrl(HttpResponse<?> resp) {
        return resp.headers().firstValue("Link").stream()
                .flatMap(link -> Arrays.stream(link.split(",")))
                .filter(part -> part.contains("rel=\"next\""))
                .map(part -> part.substring(part.indexOf('<') + 1, part.indexOf('>')))
                .findFirst()
                .orElse(null);
    }

    private void deleteReleaseAsset(long assetId) throws IOException, InterruptedException {
        send(request(repoPath() + "/releases/assets/" + assetId).DELETE().build());
    }

    public String owner() {
        return owner;
    }

    public String repo() {
        return repo;
    }

    /**
     * Display name -> logins for every member of {@code org}. Names require a per-user fetch (the members list carries
     * only logins), so this is O(members) calls; it runs once during user mapping. Names are returned raw and a name
     * shared by several members keeps all its logins, so the user map can see the collision and refuse to guess; it
     * owns the matching rule and normalizes both sides when guessing.
     */
    public Map<String, List<String>> orgMemberNames(String org) throws IOException, InterruptedException {
        Map<String, List<String>> result = new LinkedHashMap<>();
        int page = 1;
        while (true) {
            JsonNode members = getJson("/orgs/" + org + "/members?per_page=100&page=" + page);
            if (!members.isArray() || members.isEmpty()) break;
            for (JsonNode m : members) {
                String login = m.get("login").asText();
                JsonNode user = getJson("/users/" + login);
                JsonNode name = user.get("name");
                if (name != null && !name.isNull()) {
                    result.computeIfAbsent(name.asText(), k -> new ArrayList<>())
                            .add(login);
                }
            }
            page++;
        }
        return result;
    }

    /** Existing milestones as title -> number, all states, across all pages. */
    public Map<String, Integer> listMilestones() throws IOException, InterruptedException {
        Map<String, Integer> result = new LinkedHashMap<>();
        int page = 1;
        while (true) {
            JsonNode arr = getJson(repoPath() + "/milestones?state=all&per_page=100&page=" + page);
            if (!arr.isArray() || arr.isEmpty()) break;
            for (JsonNode m : arr)
                result.put(m.get("title").asText(), m.get("number").asInt());
            page++;
        }
        return result;
    }

    public int createMilestone(String title) throws IOException, InterruptedException {
        String payload = Json.MAPPER.writeValueAsString(Map.of("title", title));
        HttpResponse<String> resp = send(request(repoPath() + "/milestones")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build());
        return Json.MAPPER.readTree(resp.body()).get("number").asInt();
    }

    /** Creates a label, tolerating the 422 that means it already exists. */
    public void createLabel(String name) throws IOException, InterruptedException {
        String payload = Json.MAPPER.writeValueAsString(Map.of("name", name, "color", "ededed"));
        HttpResponse<String> resp = trySend(request(repoPath() + "/labels")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build());
        if (resp.statusCode() != 201 && resp.statusCode() != 422) {
            throw new IOException("GitHub " + resp.statusCode() + " creating label " + name + ": " + resp.body());
        }
    }

    public String getIssueBody(int number) throws IOException, InterruptedException {
        return getJson(repoPath() + "/issues/" + number).path("body").asText("");
    }

    public void updateIssueBody(int number, String body) throws IOException, InterruptedException {
        send(patch(repoPath() + "/issues/" + number, Map.of("body", body)));
    }

    /** id -> body for every comment on {@code number}, all pages. The import API never returns comment ids. */
    public List<IssueComment> listIssueComments(int number) throws IOException, InterruptedException {
        List<IssueComment> result = new ArrayList<>();
        int page = 1;
        while (true) {
            JsonNode arr = getJson(repoPath() + "/issues/" + number + "/comments?per_page=100&page=" + page);
            if (!arr.isArray() || arr.isEmpty()) break;
            for (JsonNode c : arr)
                result.add(new IssueComment(c.get("id").asLong(), c.path("body").asText("")));
            page++;
        }
        return result;
    }

    public void updateComment(long commentId, String body) throws IOException, InterruptedException {
        send(patch(repoPath() + "/issues/comments/" + commentId, Map.of("body", body)));
    }

    public record IssueComment(long id, String body) {}

    private HttpRequest patch(String path, Map<String, String> jsonBody) throws IOException {
        return request(path)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(Json.MAPPER.writeValueAsString(jsonBody)))
                .build();
    }

    /**
     * Submits an import request and returns the status URL to poll. Uses the golden-comet preview media type the Issue
     * Import API still requires.
     */
    public String startImport(String issueJson) throws IOException, InterruptedException {
        HttpResponse<String> resp = send(request(repoPath() + "/import/issues")
                .header("Content-Type", "application/json")
                .header("Accept", "application/vnd.github.golden-comet-preview+json")
                .POST(HttpRequest.BodyPublishers.ofString(issueJson))
                .build());
        return Json.MAPPER.readTree(resp.body()).get("url").asText();
    }

    /**
     * Polls an import status URL until it settles, returning the created issue number. While pending, honors a
     * {@code Retry-After} header when present, otherwise backs off exponentially; gives up only after
     * {@link #pollBudgetMillis} of wall-clock time so a slow-but-healthy import is not declared dead. Throws if the
     * import reports {@code failed} or does not settle within the budget.
     */
    public int pollImport(String statusUrl) throws IOException, InterruptedException {
        long deadline = System.nanoTime() + pollBudgetMillis * 1_000_000L;
        long wait = pollInitialWaitMillis;
        while (true) {
            HttpResponse<String> resp = send(request(statusUrl)
                    .header("Accept", "application/vnd.github.golden-comet-preview+json")
                    .GET()
                    .build());
            JsonNode node = Json.MAPPER.readTree(resp.body());
            String status = node.path("status").asText();
            if ("imported".equals(status)) {
                String issueUrl = node.get("issue_url").asText();
                return Integer.parseInt(issueUrl.substring(issueUrl.lastIndexOf('/') + 1));
            }
            if ("failed".equals(status)) {
                throw new IOException("Import failed: " + node.path("errors"));
            }
            if (System.nanoTime() >= deadline) {
                throw new IOException("Import did not settle within budget: " + statusUrl);
            }
            Thread.sleep(retryAfterMillis(resp, wait));
            wait = Math.min(wait * 2, pollMaxWaitMillis);
        }
    }

    /**
     * Number of an existing issue whose title starts with {@code key + ": "}, or -1 if none. Restart safety net: an
     * issue created just before a crash may not be in the ledger yet. Search matches are fuzzy (they also hit issues
     * that merely reference the key in title or body), so the prefix is re-checked exactly; {@code GEOS-1234} never
     * matches {@code GEOS-12340} thanks to the {@code ": "} delimiter.
     */
    public int findIssueByTitlePrefix(String key) throws IOException, InterruptedException {
        String q = URLEncoder.encode(
                "repo:" + owner + "/" + repo + " in:title \"" + key + ":\" type:issue", StandardCharsets.UTF_8);
        JsonNode items = getJson("/search/issues?q=" + q).path("items");
        String prefix = key + ": ";
        for (JsonNode it : items) {
            if (it.path("title").asText().startsWith(prefix)) {
                return it.path("number").asInt();
            }
        }
        return -1;
    }

    JsonNode getJson(String path) throws IOException, InterruptedException {
        HttpRequest req = request(path).GET().build();
        return Json.MAPPER.readTree(send(req).body());
    }

    HttpRequest.Builder request(String path) {
        String url = path.startsWith("http") ? path : apiBase + path;
        return HttpRequest.newBuilder(URI.create(url))
                .header("Authorization", "Bearer " + token)
                .header("Accept", "application/vnd.github+json")
                .header("X-GitHub-Api-Version", "2022-11-28");
    }

    HttpResponse<String> send(HttpRequest req) throws IOException, InterruptedException {
        HttpResponse<String> resp = trySend(req);
        if (resp.statusCode() >= 400) {
            throw new IOException("GitHub " + resp.statusCode() + " for " + req.uri() + ": " + resp.body());
        }
        return resp;
    }

    // Sends with rate-limit retry but returns the response as-is, so callers can
    // treat an expected status (e.g. 404 for a missing release) without an exception.
    HttpResponse<String> trySend(HttpRequest req) throws IOException, InterruptedException {
        for (int attempt = 0; ; attempt++) {
            HttpResponse<String> resp = http.send(req, HttpResponse.BodyHandlers.ofString());
            if (attempt < MAX_RETRIES) {
                if (isRateLimited(resp)) {
                    sleepForRetry(resp);
                    continue;
                }
                if (isServerError(resp)) {
                    Thread.sleep(serverErrorBackoffMillis(attempt));
                    continue;
                }
            }
            return resp;
        }
    }

    // GitHub also returns 403 for permission/scope/SSO failures, which retrying cannot fix. A real throttle carries
    // Retry-After, an exhausted x-ratelimit-remaining, or a secondary-rate-limit body; a 429 is always a throttle.
    private static boolean isRateLimited(HttpResponse<String> resp) {
        int code = resp.statusCode();
        if (code == 429) return true;
        if (code != 403) return false;
        return resp.headers().firstValue("Retry-After").isPresent()
                || resp.headers()
                        .firstValue("x-ratelimit-remaining")
                        .filter("0"::equals)
                        .isPresent()
                || (resp.body() != null && resp.body().contains("secondary rate limit"));
    }

    // Transient upstream failures (bad gateway, unavailable, timeout) are worth a bounded retry; a long-running
    // migration should not die on a single GitHub blip.
    private static boolean isServerError(HttpResponse<String> resp) {
        int code = resp.statusCode();
        return code == 502 || code == 503 || code == 504;
    }

    private static long serverErrorBackoffMillis(int attempt) {
        return Duration.ofSeconds(1L << attempt).toMillis();
    }

    private void sleepForRetry(HttpResponse<String> resp) throws InterruptedException {
        Thread.sleep(retryAfterMillis(resp, Duration.ofSeconds(60).toMillis()));
    }

    // Retry-After may be delta-seconds or an HTTP-date (RFC 7231 section 7.1.3). We only honor the numeric seconds
    // form;
    // a date (or any non-numeric value) falls back to the caller's backoff rather than crashing a long-running job.
    private static long retryAfterMillis(HttpResponse<?> resp, long fallbackMillis) {
        return resp.headers()
                .firstValue("Retry-After")
                .filter(s -> !s.isBlank() && s.chars().allMatch(Character::isDigit))
                .map(s -> Duration.ofSeconds(Long.parseLong(s)).toMillis())
                .orElse(fallbackMillis);
    }
}
