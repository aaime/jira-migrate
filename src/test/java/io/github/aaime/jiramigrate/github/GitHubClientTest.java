/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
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
import java.net.http.HttpResponse;
import org.junit.Rule;
import org.junit.Test;

public class GitHubClientTest {

    @Rule
    public WireMockRule wire = new WireMockRule(0);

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
    public void testRetriesExhaustedReturnsLastResponse() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(
                get(urlPathEqualTo("/x")).willReturn(aResponse().withStatus(429).withHeader("Retry-After", "0")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        HttpResponse<String> resp = github.trySend(github.request("/x").GET().build());

        assertEquals(429, resp.statusCode());
        wire.verify(6, getRequestedFor(urlPathEqualTo("/x"))); // initial attempt + MAX_RETRIES retries
    }

    @Test
    public void testCreateLabelTolerates422AlreadyExists() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(
                post(urlPathEqualTo("/repos/o/r/labels")).willReturn(aResponse().withStatus(422)));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        github.createLabel("bug"); // must not throw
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
}
