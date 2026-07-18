/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import java.io.IOException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class GitHubClientTest {

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testPollSettlesAfterPending() throws Exception {
        String base = "http://localhost:" + wire.port();
        String statusUrl = base + "/repos/o/r/import/issues/11";
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .inScenario("poll")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"pending\"}"))
                .willSetStateTo("done"));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .inScenario("poll")
                .whenScenarioStateIs("done")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/42\"}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        github.pollInitialWaitMillis = 1;
        github.pollMaxWaitMillis = 2;
        assertEquals(42, github.pollImport(statusUrl));
    }

    @Test
    public void testPollGivesUpAfterBudget() {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .willReturn(aResponse().withStatus(200).withBody("{\"status\":\"pending\"}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        github.pollInitialWaitMillis = 5;
        github.pollMaxWaitMillis = 5;
        github.pollBudgetMillis = 20;
        try {
            github.pollImport(base + "/repos/o/r/import/issues/11");
            fail("expected the poll to give up once the wall-clock budget elapsed");
        } catch (IOException e) {
            assertThat(e.getMessage(), containsString("did not settle"));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            fail("unexpected interruption");
        }
    }

    @Test
    public void testForbiddenWithoutRateLimitSignalsFailsFast() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .willReturn(aResponse().withStatus(403).withBody("Resource not accessible by personal access token")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(403, resp.statusCode());
        wire.verify(1, getRequestedFor(urlPathEqualTo("/x"))); // no wasted retries on a permission error
    }

    @Test
    public void testForbiddenWithRetryAfterIsRetried() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(403).withHeader("Retry-After", "0"))
                .willSetStateTo("ok"));
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(200, resp.statusCode());
        wire.verify(2, getRequestedFor(urlPathEqualTo("/x")));
    }

    @Test
    public void testTooManyRequestsIsRetried() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(429).withHeader("Retry-After", "0"))
                .willSetStateTo("ok"));
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(200, resp.statusCode());
        wire.verify(2, getRequestedFor(urlPathEqualTo("/x")));
    }

    @Test
    public void testExhaustedRateLimitRemainingIsRetried() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse()
                        .withStatus(403)
                        .withHeader("x-ratelimit-remaining", "0")
                        .withHeader("Retry-After", "0"))
                .willSetStateTo("ok"));
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(200, resp.statusCode());
        wire.verify(2, getRequestedFor(urlPathEqualTo("/x")));
    }

    @Test
    public void testSecondaryRateLimitBodyIsRetried() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse()
                        .withStatus(403)
                        .withHeader("Retry-After", "0")
                        .withBody("You have exceeded a secondary rate limit"))
                .willSetStateTo("ok"));
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("rl")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(200, resp.statusCode());
        wire.verify(2, getRequestedFor(urlPathEqualTo("/x")));
    }

    @Test
    public void testRateLimitRetriesExhaustedReturnsLastResponse() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(
                get(urlPathEqualTo("/x")).willReturn(aResponse().withStatus(429).withHeader("Retry-After", "0")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        github.retry.maxRateLimitRetries = 2;
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(429, resp.statusCode());
        wire.verify(3, getRequestedFor(urlPathEqualTo("/x"))); // initial attempt + maxRateLimitRetries retries
    }

    @Test
    public void testRequestTimeoutIsRetried() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("timeout")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200).withFixedDelay(500).withBody("{}"))
                .willSetStateTo("ok"));
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("timeout")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpRequest req =
                github.request("/x").timeout(Duration.ofMillis(100)).GET().build();
        HttpResponse<String> resp = github.trySend(req);

        assertEquals(200, resp.statusCode());
        wire.verify(2, getRequestedFor(urlPathEqualTo("/x")));
    }

    @Test
    public void testTimeoutRetriesExhaustedThrows() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .willReturn(aResponse().withStatus(200).withFixedDelay(500).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        github.retry.maxTimeoutRetries = 2;
        HttpRequest req =
                github.request("/x").timeout(Duration.ofMillis(100)).GET().build();
        try {
            github.trySend(req);
            fail("expected timeout to propagate after budget exhausted");
        } catch (HttpTimeoutException expected) {
        }
        wire.verify(3, getRequestedFor(urlPathEqualTo("/x"))); // initial attempt + maxTimeoutRetries retries
    }

    @Test
    public void testCreateLabelTolerates422AlreadyExists() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(
                post(urlPathEqualTo("/repos/o/r/labels")).willReturn(aResponse().withStatus(422)));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        github.createLabel("bug", "d73a4a"); // must not throw
    }

    @Test
    public void testBadGatewayIsRetried() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("5xx")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(502))
                .willSetStateTo("ok"));
        wire.stubFor(get(urlPathEqualTo("/x"))
                .inScenario("5xx")
                .whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(200, resp.statusCode());
        wire.verify(2, getRequestedFor(urlPathEqualTo("/x")));
    }

    // Reproduces a restart against a release that already has the asset from a prior run (ledger reset or lost):
    // the existence check must find it and reuse it without ever POSTing the file again.
    @Test
    public void testUploadReleaseAssetReusesExistingCompleteAsset() throws Exception {
        String base = "http://localhost:" + wire.port();
        Path file = tmp.newFile("a.png").toPath();
        Files.writeString(file, "hello");

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":42,\"name\":\"a.png\",\"state\":\"uploaded\",\"size\":5,"
                                + "\"browser_download_url\":\"https://example.org/a.png\"}]")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/assets/42"))
                .willReturn(aResponse().withStatus(200).withBody("hello")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        String url = github.uploadReleaseAsset(1, "a.png", file, "image/png");

        assertEquals("https://example.org/a.png", url);
        wire.verify(
                0,
                com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor(
                        urlPathEqualTo("/repos/o/r/releases/1/assets"))); // no bytes ever re-sent to GitHub
    }

    // A release with more assets than fit on one page: the match sits on the second page, reached only by
    // following the "Link: rel=next" header GitHub returns, not by guessing a page number.
    @Test
    public void testUploadReleaseAssetFollowsLinkHeaderPastFirstPage() throws Exception {
        String base = "http://localhost:" + wire.port();
        Path file = tmp.newFile("a.png").toPath();
        Files.writeString(file, "hello");

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withHeader("Link", "<" + base + "/repos/o/r/releases/1/assets?page=2>; rel=\"next\"")
                        .withBody("[{\"id\":1,\"name\":\"other.png\",\"state\":\"uploaded\",\"size\":9}]")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .withQueryParam("page", com.github.tomakehurst.wiremock.client.WireMock.equalTo("2"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":42,\"name\":\"a.png\",\"state\":\"uploaded\",\"size\":5,"
                                + "\"browser_download_url\":\"https://example.org/a.png\"}]")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/assets/42"))
                .willReturn(aResponse().withStatus(200).withBody("hello")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        String url = github.uploadReleaseAsset(1, "a.png", file, "image/png");

        assertEquals("https://example.org/a.png", url);
    }

    // Two concurrent uploads of the same name both see "not found" and both POST; the loser's 422 must resolve to
    // reusing the winner's asset rather than failing the whole run.
    @Test
    public void testUploadReleaseAssetResolvesConcurrentRaceOn422() throws Exception {
        String base = "http://localhost:" + wire.port();
        Path file = tmp.newFile("a.png").toPath();
        Files.writeString(file, "hello");

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .inScenario("race")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .inScenario("race")
                .whenScenarioStateIs(STARTED)
                .willReturn(
                        aResponse()
                                .withStatus(422)
                                .withBody(
                                        "{\"errors\":[{\"resource\":\"ReleaseAsset\",\"code\":\"already_exists\",\"field\":\"name\"}]}"))
                .willSetStateTo("won-by-sibling"));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .inScenario("race")
                .whenScenarioStateIs("won-by-sibling")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":42,\"name\":\"a.png\",\"state\":\"uploaded\",\"size\":5,"
                                + "\"browser_download_url\":\"https://example.org/a.png\"}]")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/assets/42"))
                .willReturn(aResponse().withStatus(200).withBody("hello")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        String url = github.uploadReleaseAsset(1, "a.png", file, "image/png");

        assertEquals("https://example.org/a.png", url);
    }

    // Reproduces the real-world case where GitHub's listing endpoint lags behind its own uniqueness check: the
    // asset genuinely is not visible for the first couple of rechecks, and only appears a bit later.
    @Test
    public void testUploadReleaseAssetRetriesWhenNotYetVisibleAfter422() throws Exception {
        String base = "http://localhost:" + wire.port();
        Path file = tmp.newFile("a.png").toPath();
        Files.writeString(file, "hello");

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .inScenario("lag")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(200).withBody("[]"))
                .willSetStateTo("still-missing"));
        wire.stubFor(
                post(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                        .willReturn(
                                aResponse()
                                        .withStatus(422)
                                        .withBody(
                                                "{\"errors\":[{\"resource\":\"ReleaseAsset\",\"code\":\"already_exists\",\"field\":\"name\"}]}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .inScenario("lag")
                .whenScenarioStateIs("still-missing")
                .willReturn(aResponse().withStatus(200).withBody("[]"))
                .willSetStateTo("now-visible"));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .inScenario("lag")
                .whenScenarioStateIs("now-visible")
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":42,\"name\":\"a.png\",\"state\":\"uploaded\",\"size\":5,"
                                + "\"browser_download_url\":\"https://example.org/a.png\"}]")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/assets/42"))
                .willReturn(aResponse().withStatus(200).withBody("hello")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        github.raceRecheckInitialMillis = 1;
        String url = github.uploadReleaseAsset(1, "a.png", file, "image/png");

        assertEquals("https://example.org/a.png", url);
    }

    // Same name and size, but different bytes (a collision, not a resumed upload): the MD5 mismatch must still
    // trigger delete + replace, not a false-positive reuse.
    @Test
    public void testUploadReleaseAssetReplacesSameSizeDifferentContent() throws Exception {
        String base = "http://localhost:" + wire.port();
        Path file = tmp.newFile("a.png").toPath();
        Files.writeString(file, "hello"); // 5 bytes, matches remote size but not remote content below

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":43,\"name\":\"a.png\",\"state\":\"uploaded\",\"size\":5,"
                                + "\"browser_download_url\":\"https://example.org/a.png\"}]")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/assets/43"))
                .willReturn(aResponse().withStatus(200).withBody("HELLO"))); // same size, different bytes
        wire.stubFor(
                com.github.tomakehurst.wiremock.client.WireMock.delete(urlPathEqualTo("/repos/o/r/releases/assets/43"))
                        .willReturn(aResponse().withStatus(204)));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"browser_download_url\":\"https://example.org/new.png\"}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        String url = github.uploadReleaseAsset(1, "a.png", file, "image/png");

        assertEquals("https://example.org/new.png", url);
    }

    // A prior run's asset with a matching name but a mismatched size (e.g. a truncated upload) must not be treated
    // as complete: it is deleted and the file is re-uploaded.
    @Test
    public void testUploadReleaseAssetReplacesIncompleteAsset() throws Exception {
        String base = "http://localhost:" + wire.port();
        Path file = tmp.newFile("a.png").toPath();
        Files.writeString(file, "hello");

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":42,\"name\":\"a.png\",\"state\":\"uploaded\",\"size\":1,"
                                + "\"browser_download_url\":\"https://example.org/a.png\"}]")));
        wire.stubFor(
                com.github.tomakehurst.wiremock.client.WireMock.delete(urlPathEqualTo("/repos/o/r/releases/assets/42"))
                        .willReturn(aResponse().withStatus(204)));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"browser_download_url\":\"https://example.org/new.png\"}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        String url = github.uploadReleaseAsset(1, "a.png", file, "image/png");

        assertEquals("https://example.org/new.png", url);
    }

    // GitHub rejects some asset extensions (e.g. .app) with a 422 whose message differs from an already_exists
    // collision: the name must be retried with a .bin suffix rather than treated as a race and eventually failing.
    @Test
    public void testUploadReleaseAssetRetriesWithSafeExtensionWhenRejected() throws Exception {
        String base = "http://localhost:" + wire.port();
        Path file = tmp.newFile("a.app").toPath();
        Files.writeString(file, "hello");

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .withQueryParam("name", com.github.tomakehurst.wiremock.client.WireMock.equalTo("x.app"))
                .willReturn(aResponse()
                        .withStatus(422)
                        .withBody("{\"errors\":[{\"resource\":\"ReleaseAsset\",\"code\":\"custom\",\"field\":\"name\","
                                + "\"message\":\"name has a file extension that is not allowed\"}]}")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/1/assets"))
                .withQueryParam("name", com.github.tomakehurst.wiremock.client.WireMock.equalTo("x.app.bin"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"browser_download_url\":\"https://example.org/x.app.bin\"}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        String url = github.uploadReleaseAsset(1, "x.app", file, "application/octet-stream");

        assertEquals("https://example.org/x.app.bin", url);
    }
}
