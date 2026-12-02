/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static java.nio.charset.StandardCharsets.UTF_8;
import static java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME;
import static org.hamcrest.CoreMatchers.anyOf;
import static org.hamcrest.CoreMatchers.is;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.junit.WireMockRule;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandlers;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;

public class HttpRetryTest {

    private static final long FALLBACK_MILLIS = 7000;

    private static final ResponseDefinitionBuilder OK =
            aResponse().withStatus(200).withBody("ok");

    // One hour ahead, like the primary quota reset GitHub sends on every response.
    private static final long RESET_DELAY_SECONDS = 3600;

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    /** A secondary limit leaves quota, so the wait is the fallback, not the time to the quota reset. */
    @Test
    public void testSecondaryLimitIgnoresReset() throws Exception {
        HttpResponse<String> resp = throttled(aResponse()
                .withStatus(403)
                .withHeader("x-ratelimit-remaining", "4900")
                .withHeader("x-ratelimit-reset", resetInOneHour())
                .withBody("You have exceeded a secondary rate limit"));

        assertEquals(FALLBACK_MILLIS, fallbackRetry().rateLimitWaitMillis(resp));
    }

    @Test
    public void testRetryAfterWinsOverReset() throws Exception {
        HttpResponse<String> resp = throttled(aResponse()
                .withStatus(429)
                .withHeader("Retry-After", "3")
                .withHeader("x-ratelimit-remaining", "0")
                .withHeader("x-ratelimit-reset", resetInOneHour()));

        assertEquals(3000, fallbackRetry().rateLimitWaitMillis(resp));
    }

    /**
     * A used-up quota waits until the reset, plus one second of margin. The reset is in whole epoch seconds, so the
     * clock can tick once between building the header and computing the wait.
     */
    @Test
    public void testUsedUpQuotaWaitsForReset() throws Exception {
        HttpResponse<String> resp = throttled(aResponse()
                .withStatus(403)
                .withHeader("x-ratelimit-remaining", "0")
                .withHeader("x-ratelimit-reset", resetInOneHour()));

        long resetMillis = RESET_DELAY_SECONDS * 1000;
        assertThat(fallbackRetry().rateLimitWaitMillis(resp), anyOf(is(resetMillis), is(resetMillis + 1000)));
    }

    /**
     * A used-up quota without reset headers, as uploads.github.com sends it, waits the fallback each time. The default
     * budget must cover an hour of fallback waits, so the request outlasts the hourly reset.
     */
    @Test
    public void testQuotaWithoutHeaders() throws Exception {
        HttpRetry retry = noWaitRetry();
        int throttles = (int) (Duration.ofHours(1).toMillis() / new HttpRetry(null).throttleFallbackMillis) + 1;
        List<ResponseDefinitionBuilder> responses = new ArrayList<>();
        for (int i = 0; i < throttles; i++) responses.add(quotaPage());
        responses.add(OK);
        stubSequence(responses);

        HttpResponse<String> resp = retry.send(request(), BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertEquals("ok", resp.body());
    }

    /** A rate-limit 403 is recognized from its body when the handler reads bytes, as the asset download does. */
    @Test
    public void testRateLimitBodyAsBytes() throws Exception {
        stubSequence(List.of(quotaPage(), OK));

        HttpResponse<byte[]> resp = noWaitRetry().send(request(), BodyHandlers.ofByteArray());

        assertEquals(200, resp.statusCode());
        assertEquals("ok", new String(resp.body(), UTF_8));
    }

    /** Rate-limit waits do not use up the retries of a later 5xx. */
    @Test
    public void testServerErrorAfterRateLimits() throws Exception {
        List<ResponseDefinitionBuilder> responses = new ArrayList<>();
        for (int i = 0; i < 6; i++) responses.add(quotaPage());
        responses.add(aResponse().withStatus(500));
        responses.add(OK);
        stubSequence(responses);

        HttpResponse<String> resp = noWaitRetry().send(request(), BodyHandlers.ofString());

        assertEquals(200, resp.statusCode());
        assertEquals("ok", resp.body());
    }

    /** A Retry-After too long to be a real delay falls back to the default wait instead of failing. */
    @Test
    public void testOverlongRetryAfter() throws Exception {
        HttpResponse<String> resp =
                throttled(aResponse().withStatus(429).withHeader("Retry-After", "99999999999999999999"));

        assertEquals(FALLBACK_MILLIS, fallbackRetry().rateLimitWaitMillis(resp));
    }

    /** A reset far in the future, from a broken header or a wrong Date, waits no longer than 61 minutes. */
    @Test
    public void testWaitIsCapped() throws Exception {
        HttpResponse<String> resp = throttled(aResponse()
                .withStatus(403)
                .withHeader("x-ratelimit-remaining", "0")
                .withHeader("x-ratelimit-reset", String.valueOf(System.currentTimeMillis() / 1000 + 36000)));

        assertEquals(Duration.ofMinutes(61).toMillis(), fallbackRetry().rateLimitWaitMillis(resp));
    }

    /** The wait to the reset uses the server's Date header, not the local clock, here one hour ahead of the server. */
    @Test
    public void testResetUsesServerClock() throws Exception {
        Instant serverNow = Instant.now().minus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS);
        HttpResponse<String> resp = throttled(aResponse()
                .withStatus(403)
                .withHeader("Date", RFC_1123_DATE_TIME.format(serverNow.atZone(ZoneOffset.UTC)))
                .withHeader("x-ratelimit-remaining", "0")
                .withHeader("x-ratelimit-reset", String.valueOf(serverNow.getEpochSecond() + RESET_DELAY_SECONDS)));

        assertEquals((RESET_DELAY_SECONDS + 1) * 1000, fallbackRetry().rateLimitWaitMillis(resp));
    }

    /** A retry that never sleeps, for tests that drive {@link HttpRetry#send}. */
    private static HttpRetry noWaitRetry() {
        HttpRetry retry = new HttpRetry(HttpClient.newHttpClient());
        retry.throttleFallbackMillis = 0;
        retry.serverErrorBackoffBaseMillis = 0;
        return retry;
    }

    private static ResponseDefinitionBuilder quotaPage() {
        return aResponse().withStatus(403).withBody("API rate limit exceeded for user ID 1");
    }

    /** Answers {@code /x} with each response in turn. */
    private void stubSequence(List<ResponseDefinitionBuilder> responses) {
        for (int i = 0; i < responses.size(); i++) {
            wire.stubFor(get(urlPathEqualTo("/x"))
                    .inScenario("sequence")
                    .whenScenarioStateIs(i == 0 ? STARTED : "step" + i)
                    .willReturn(responses.get(i))
                    .willSetStateTo("step" + (i + 1)));
        }
    }

    private HttpRequest request() {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + wire.port() + "/x"))
                .GET()
                .build();
    }

    private HttpRetry fallbackRetry() {
        HttpRetry retry = new HttpRetry(null); // rateLimitWaitMillis only reads the response
        retry.throttleFallbackMillis = FALLBACK_MILLIS;
        return retry;
    }

    private static String resetInOneHour() {
        return String.valueOf(System.currentTimeMillis() / 1000 + RESET_DELAY_SECONDS);
    }

    private HttpResponse<String> throttled(ResponseDefinitionBuilder response) throws Exception {
        wire.stubFor(get(urlPathEqualTo("/x")).willReturn(response));
        return HttpClient.newHttpClient().send(request(), BodyHandlers.ofString());
    }
}
