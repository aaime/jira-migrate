/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import com.fasterxml.jackson.databind.JsonNode;
import io.github.aaime.jiramigrate.HttpRetry;
import io.github.aaime.jiramigrate.Json;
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
import java.util.concurrent.ConcurrentHashMap;

/**
 * Thin GitHub REST v3 client over the JDK {@link HttpClient}, holding only the token and target repo. Honors secondary
 * rate limits by sleeping on the {@code Retry-After} header and retrying.
 */
public class GitHubClient {

    // Import polling backoff; package-private so tests can shrink the waits. A slow but healthy import is bounded
    // by wall-clock budget, not a fixed attempt count.
    long pollInitialWaitMillis = 1000;
    long pollMaxWaitMillis = 30_000;
    long pollBudgetMillis = Duration.ofMinutes(10).toMillis();

    // Flat per-request timeout for ordinary API calls; the asset upload POST overrides it with a size-based deadline.
    private static final Duration REQUEST_TIMEOUT = Duration.ofMinutes(2);

    // Assumed floor upload throughput: the asset-upload timeout scales with file size so a large asset is not killed
    // mid-transfer by REQUEST_TIMEOUT (a 340 MB asset cannot cross a home uplink in two minutes). Public so Main can
    // override it from ATTACHMENT_MIN_UPLOAD_KBPS and tests can raise it.
    public long minUploadBytesPerSec = 256 * 1024;

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(30)).build();
    final HttpRetry retry = new HttpRetry(http); // package-private so tests can shrink its retry budget
    private final String token;
    private final String owner;
    private final String repo;
    private final String apiBase;
    private final String uploadBase;

    // Asset name -> asset json, one map per release, loaded lazily by scanning every page once. A release with
    // hundreds of assets otherwise gets rescanned page by page on every single upload call just to check for a
    // name collision, which burns the primary rate limit budget fast under concurrent uploads.
    private final Map<Long, ConcurrentHashMap<String, JsonNode>> assetsByRelease = new ConcurrentHashMap<>();

    /** Client against the public GitHub API and upload hosts for {@code owner/repo}. */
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
            deleteReleaseAsset(releaseId, assetName, existing.path("id").asLong());
        }
        HttpResponse<String> resp = postAsset(releaseId, assetName, file, contentType);
        if (resp.statusCode() == 422) {
            if (isDisallowedExtension(resp)) {
                // GitHub blocks a fixed set of asset extensions (e.g. .app) with no published list; append .bin so
                // the extension is allowed while the original name stays readable. The recursion runs the existence
                // check and collision handling for the safe name, then stops: .bin is never itself rejected.
                String safe = assetName + ".bin";
                System.out.println("asset " + assetName + " has an extension GitHub rejects; uploading as " + safe);
                return uploadReleaseAsset(releaseId, safe, file, contentType);
            }
            return resolveNameCollision(releaseId, assetName, file, contentType, resp);
        }
        if (resp.statusCode() >= 400) {
            throw new IOException("GitHub " + resp.statusCode() + " uploading asset " + assetName + ": " + resp.body());
        }
        JsonNode created = Json.MAPPER.readTree(resp.body());
        cacheNewAsset(releaseId, assetName, created);
        return created.get("browser_download_url").asText();
    }

    private void cacheNewAsset(long releaseId, String assetName, JsonNode asset) {
        ConcurrentHashMap<String, JsonNode> cached = assetsByRelease.get(releaseId);
        if (cached != null) cached.put(assetName, asset);
    }

    private String resolveNameCollision(
            long releaseId, String assetName, Path file, String contentType, HttpResponse<String> conflictResponse)
            throws IOException, InterruptedException {
        long backoff = raceRecheckInitialMillis;
        for (int attempt = 1; attempt <= RACE_RECHECK_ATTEMPTS; attempt++) {
            // The cached listing may predate the sibling upload that caused this collision; force a live rescan
            // rather than trusting a snapshot that is exactly what this loop exists to wait out.
            assetsByRelease.remove(releaseId);
            JsonNode racedWith = findReleaseAsset(releaseId, assetName);
            if (racedWith != null) {
                if (sameContent(racedWith, file)) {
                    System.out.println("asset " + assetName + " already present after a name collision (attempt "
                            + attempt + "); reusing it");
                    return racedWith.path("browser_download_url").asText();
                }
                System.out.println("asset " + assetName + " collided with different content (attempt " + attempt
                        + "); replacing it");
                deleteReleaseAsset(releaseId, assetName, racedWith.path("id").asLong());
                HttpResponse<String> retry = postAsset(releaseId, assetName, file, contentType);
                if (retry.statusCode() < 400) {
                    JsonNode created = Json.MAPPER.readTree(retry.body());
                    cacheNewAsset(releaseId, assetName, created);
                    return created.get("browser_download_url").asText();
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

    /** True when a 422 is GitHub rejecting the asset name's extension, as opposed to an already_exists collision. */
    private static boolean isDisallowedExtension(HttpResponse<String> resp) throws IOException {
        for (JsonNode e : Json.MAPPER.readTree(resp.body()).path("errors")) {
            if (e.path("message").asText().contains("extension")) return true;
        }
        return false;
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
            resp = retry.send(req, HttpResponse.BodyHandlers.ofByteArray());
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
                .timeout(uploadTimeout(Files.size(file)))
                .header("Content-Type", contentType)
                .POST(HttpRequest.BodyPublishers.ofFile(file))
                .build());
    }

    /**
     * Upload deadline for a body of {@code fileSize} bytes: {@link #REQUEST_TIMEOUT}, extended for a large file so a
     * slow uplink at {@link #minUploadBytesPerSec} still finishes before the request times out.
     */
    private Duration uploadTimeout(long fileSize) {
        Duration scaled = Duration.ofSeconds(fileSize / minUploadBytesPerSec);
        return scaled.compareTo(REQUEST_TIMEOUT) > 0 ? scaled : REQUEST_TIMEOUT;
    }

    private JsonNode findReleaseAsset(long releaseId, String assetName) throws IOException, InterruptedException {
        return releaseAssets(releaseId).get(assetName);
    }

    /** Number of assets currently attached to {@code releaseId}. */
    public int countReleaseAssets(long releaseId) throws IOException, InterruptedException {
        return releaseAssets(releaseId).size();
    }

    /**
     * Asset-name -> asset json for {@code releaseId}, loaded once and cached; follows the {@code Link: rel=next} header
     * across all pages, so a release with over 100 assets is not silently truncated to the first page. A race between
     * two callers loading the same release just runs the scan twice and discards the second result.
     */
    private ConcurrentHashMap<String, JsonNode> releaseAssets(long releaseId) throws IOException, InterruptedException {
        ConcurrentHashMap<String, JsonNode> cached = assetsByRelease.get(releaseId);
        if (cached != null) return cached;
        ConcurrentHashMap<String, JsonNode> loaded = new ConcurrentHashMap<>();
        String url = apiBase + repoPath() + "/releases/" + releaseId + "/assets?per_page=100";
        while (url != null) {
            HttpResponse<String> resp = send(request(url).GET().build());
            JsonNode assets = Json.MAPPER.readTree(resp.body());
            if (assets.isArray()) {
                for (JsonNode a : assets) loaded.put(a.path("name").asText(), a);
            }
            url = nextPageUrl(resp);
        }
        ConcurrentHashMap<String, JsonNode> raced = assetsByRelease.putIfAbsent(releaseId, loaded);
        return raced != null ? raced : loaded;
    }

    private static String nextPageUrl(HttpResponse<?> resp) {
        return resp.headers().firstValue("Link").stream()
                .flatMap(link -> Arrays.stream(link.split(",")))
                .filter(part -> part.contains("rel=\"next\""))
                .map(part -> part.substring(part.indexOf('<') + 1, part.indexOf('>')))
                .findFirst()
                .orElse(null);
    }

    private void deleteReleaseAsset(long releaseId, String assetName, long assetId)
            throws IOException, InterruptedException {
        send(request(repoPath() + "/releases/assets/" + assetId).DELETE().build());
        ConcurrentHashMap<String, JsonNode> cached = assetsByRelease.get(releaseId);
        if (cached != null) cached.remove(assetName);
    }

    /** The repo owner (user or org). */
    public String owner() {
        return owner;
    }

    /** The repo name. */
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

    /** Creates a label, tolerating the 422 that means it already exists. */
    public void createLabel(String name, String colorHex) throws IOException, InterruptedException {
        String payload = Json.MAPPER.writeValueAsString(Map.of("name", name, "color", colorHex));
        HttpResponse<String> resp = trySend(request(repoPath() + "/labels")
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build());
        if (resp.statusCode() != 201 && resp.statusCode() != 422) {
            throw new IOException("GitHub " + resp.statusCode() + " creating label " + name + ": " + resp.body());
        }
    }

    /** Every existing label name in the repo, all pages, in the casing GitHub stores. */
    public List<String> listLabelNames() throws IOException, InterruptedException {
        List<String> result = new ArrayList<>();
        int page = 1;
        while (true) {
            JsonNode arr = getJson(repoPath() + "/labels?per_page=100&page=" + page);
            if (!arr.isArray() || arr.isEmpty()) break;
            for (JsonNode l : arr) result.add(l.path("name").asText());
            page++;
        }
        return result;
    }

    /** Current body of issue {@code number}, empty string if it has none. */
    public String getIssueBody(int number) throws IOException, InterruptedException {
        return getIssue(number).body();
    }

    /** Current title and body of issue {@code number}; the body is an empty string if it has none. */
    public IssueText getIssue(int number) throws IOException, InterruptedException {
        JsonNode issue = getJson(repoPath() + "/issues/" + number);
        return new IssueText(issue.path("title").asText(""), issue.path("body").asText(""));
    }

    /** Title and body of an issue, as GitHub stores them. */
    public record IssueText(String title, String body) {}

    /** Replaces the body of issue {@code number}. */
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

    /** Replaces the body of an issue comment. */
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
            Thread.sleep(HttpRetry.retryAfterMillis(resp, wait));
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
                .timeout(REQUEST_TIMEOUT)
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

    /**
     * Sends with rate-limit retry and returns the response as-is (no status check), so callers can handle an expected
     * status such as 404 for a missing release without an exception.
     */
    HttpResponse<String> trySend(HttpRequest req) throws IOException, InterruptedException {
        return retry.send(req, HttpResponse.BodyHandlers.ofString());
    }
}
