/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import static java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * Wraps an {@link HttpClient} with the bounded retry every remote call in this tool needs: sleep and retry on a rate
 * limit ({@code 429}, or a GitHub {@code 403} carrying a throttle signal), exponential backoff on a transient
 * {@code 5xx} or a request timeout, then give up after {@link #MAX_RETRIES}. Requests must set their own
 * {@code .timeout(...)}; without it a stalled server parks the calling thread forever, which is exactly the hang this
 * class exists to bound.
 */
public class HttpRetry {

    private static final int MAX_RETRIES = 5;

    private static final String RETRY_AFTER = "Retry-After";

    // The primary quota resets within the hour, so no real throttle needs a longer wait. A broken header cannot park
    // the run for longer than this.
    private static final long MAX_RATE_LIMIT_WAIT_MILLIS = 61 * 60 * 1000;

    // More digits than any real wait or epoch time; also keeps Long.parseLong and Duration.toMillis from overflowing.
    private static final int MAX_SECONDS_DIGITS = 12;

    // Rate-limit waits get their own, much larger budget than MAX_RETRIES: waiting out a throttle is expected
    // behavior, not a failure, and with several upload threads sharing the same quota each can get throttled again
    // right after a wait, well within a bounded number of transient-error retries. Still finite, so a permanently
    // rate-limited endpoint (or a bad reset signal) cannot hang forever. A used-up quota on uploads.github.com comes
    // without reset headers, so it waits the fallback each time, and the budget must outlast the hourly reset.
    // Public so tests (including cross-package, via GitHubClient.retry) can shrink it.
    public int maxRateLimitRetries = 80;

    // A request timeout under a heavy write load is usually a throttle symptom, not a one-off blip: GitHub stalls the
    // connection instead of returning a clean 429. So timeouts get a budget in line with the rate-limit path rather
    // than the tiny MAX_RETRIES used for a genuine transient 5xx. Public so tests can shrink it.
    public int maxTimeoutRetries = 15;

    // Package-private so tests can shrink the waits; a healthy run never sleeps here.
    long serverErrorBackoffBaseMillis = 1000;
    long throttleFallbackMillis = Duration.ofSeconds(60).toMillis();

    // Cap on the exponential backoff so a long timeout budget does not grow the wait without bound.
    long backoffCapMillis = Duration.ofSeconds(60).toMillis();

    private final HttpClient http;

    public HttpRetry(HttpClient http) {
        this.http = http;
    }

    /**
     * Sends {@code req}, retrying rate limits, transient 5xx and timeouts; returns the last response as-is otherwise.
     */
    public <T> HttpResponse<T> send(HttpRequest req, BodyHandler<T> handler) throws IOException, InterruptedException {
        int rateLimitAttempt = 0;
        int timeoutAttempt = 0;
        int serverErrorAttempt = 0;
        while (true) {
            HttpResponse<T> resp;
            try {
                resp = http.send(req, handler);
            } catch (HttpTimeoutException e) {
                if (timeoutAttempt >= maxTimeoutRetries) throw e;
                Thread.sleep(serverErrorBackoffMillis(timeoutAttempt));
                timeoutAttempt++;
                continue;
            }
            if (isRateLimited(resp)) {
                if (rateLimitAttempt >= maxRateLimitRetries) return resp;
                rateLimitAttempt++;
                long waitMillis = rateLimitWaitMillis(resp);
                System.out.printf(
                        "Rate limited (%d) on %s %s, waiting %d s%n",
                        resp.statusCode(), req.method(), req.uri(), waitMillis / 1000);
                Thread.sleep(waitMillis);
                continue;
            }
            if (serverErrorAttempt < MAX_RETRIES && isServerError(resp)) {
                Thread.sleep(serverErrorBackoffMillis(serverErrorAttempt));
                serverErrorAttempt++;
                continue;
            }
            return resp;
        }
    }

    // GitHub also returns 403 for permission/scope/SSO failures, which retrying cannot fix. A real throttle carries
    // Retry-After, an exhausted x-ratelimit-remaining, or a rate-limit body (primary or secondary); a 429 is always a
    // throttle.
    private static boolean isRateLimited(HttpResponse<?> resp) {
        int code = resp.statusCode();
        if (code == 429) return true;
        if (code != 403) return false;
        if (resp.headers().firstValue(RETRY_AFTER).isPresent()) return true;
        if (isQuotaUsedUp(resp)) return true;
        String body = bodyText(resp.body());
        return body.contains("secondary rate limit") || body.contains("API rate limit exceeded");
    }

    /** The response body as text; the asset download reads bytes. A file body is never a GitHub error page. */
    private static String bodyText(Object body) {
        if (body instanceof String s) return s;
        if (body instanceof byte[] bytes) return new String(bytes, StandardCharsets.UTF_8);
        return "";
    }

    private static boolean isQuotaUsedUp(HttpResponse<?> resp) {
        return resp.headers()
                .firstValue("x-ratelimit-remaining")
                .filter("0"::equals)
                .isPresent();
    }

    /**
     * Follows GitHub's order: Retry-After first, then the quota reset time, then the fallback. GitHub sends
     * {@code x-ratelimit-reset} on every response, so it counts only when the quota is used up. A secondary limit
     * leaves quota and clears in about a minute, while the reset can be an hour away. See
     * https://docs.github.com/en/rest/using-the-rest-api/best-practices-for-using-the-rest-api#handle-rate-limit-errors-appropriately
     */
    long rateLimitWaitMillis(HttpResponse<?> resp) {
        if (resp.headers().firstValue(RETRY_AFTER).isPresent()) return retryAfterMillis(resp, throttleFallbackMillis);
        if (!isQuotaUsedUp(resp)) return throttleFallbackMillis;
        long resetEpochSeconds = seconds(resp.headers().firstValue("x-ratelimit-reset"));
        if (resetEpochSeconds < 0) return throttleFallbackMillis;
        long waitSeconds = Math.max(0, resetEpochSeconds - serverEpochSeconds(resp)) + 1;
        return Math.min(Duration.ofSeconds(waitSeconds).toMillis(), MAX_RATE_LIMIT_WAIT_MILLIS);
    }

    /** A header holding a whole number of seconds, or -1 when it is missing, not a number, or too long. */
    private static long seconds(Optional<String> header) {
        String s = header.orElse("");
        if (s.isEmpty() || s.length() > MAX_SECONDS_DIGITS || !s.chars().allMatch(Character::isDigit)) return -1;
        return Long.parseLong(s);
    }

    /** The server's clock from the {@code Date} header, so a skewed local clock cannot shorten the wait. */
    private static long serverEpochSeconds(HttpResponse<?> resp) {
        try {
            return resp.headers()
                    .firstValue("Date")
                    .map(d -> RFC_1123_DATE_TIME.parse(d, Instant::from).getEpochSecond())
                    .orElseGet(() -> System.currentTimeMillis() / 1000);
        } catch (DateTimeParseException e) {
            return System.currentTimeMillis() / 1000;
        }
    }

    // Any 5xx is worth a bounded retry (Jira's legacy XML view routinely 500s under load); a long-running migration
    // should not die on a single server blip.
    private static boolean isServerError(HttpResponse<?> resp) {
        return resp.statusCode() >= 500;
    }

    private long serverErrorBackoffMillis(int attempt) {
        // Shift is bounded before it can overflow a long; the cap then holds the wait steady for a long timeout budget.
        long backoff = attempt >= 40 ? backoffCapMillis : serverErrorBackoffBaseMillis << attempt;
        return Math.min(backoff, backoffCapMillis);
    }

    /**
     * The {@code Retry-After} delay in millis, or {@code fallbackMillis} if the header is absent or not numeric.
     * Retry-After may be delta-seconds or an HTTP-date (RFC 7231 section 7.1.3); only the numeric seconds form is
     * honored, so a date never crashes a long-running job. The delay is capped at a little over an hour.
     */
    public static long retryAfterMillis(HttpResponse<?> resp, long fallbackMillis) {
        long delaySeconds = seconds(resp.headers().firstValue(RETRY_AFTER));
        if (delaySeconds < 0) return fallbackMillis;
        return Math.min(Duration.ofSeconds(delaySeconds).toMillis(), MAX_RATE_LIMIT_WAIT_MILLIS);
    }
}
