/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpResponse.BodyHandler;
import java.net.http.HttpTimeoutException;
import java.time.Duration;

/**
 * Wraps an {@link HttpClient} with the bounded retry every remote call in this tool needs: sleep and retry on a rate
 * limit ({@code 429}, or a GitHub {@code 403} carrying a throttle signal), exponential backoff on a transient
 * {@code 5xx} or a request timeout, then give up after {@link #MAX_RETRIES}. Requests must set their own
 * {@code .timeout(...)}; without it a stalled server parks the calling thread forever, which is exactly the hang this
 * class exists to bound.
 */
public class HttpRetry {

    private static final int MAX_RETRIES = 5;

    // Rate-limit waits get their own, much larger budget than MAX_RETRIES: waiting out a throttle is expected
    // behavior, not a failure, and with several upload threads sharing the same quota each can get throttled again
    // right after a wait, well within a bounded number of transient-error retries. Still finite, so a permanently
    // rate-limited endpoint (or a bad reset signal) cannot hang forever. Public so tests (including cross-package,
    // via GitHubClient.retry) can shrink it.
    public int maxRateLimitRetries = 20;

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
        for (int attempt = 0; ; attempt++) {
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
                Thread.sleep(rateLimitWaitMillis(resp));
                continue;
            }
            if (attempt < MAX_RETRIES && isServerError(resp)) {
                Thread.sleep(serverErrorBackoffMillis(attempt));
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
        if (resp.headers().firstValue("Retry-After").isPresent()) return true;
        if (resp.headers()
                .firstValue("x-ratelimit-remaining")
                .filter("0"::equals)
                .isPresent()) return true;
        return resp.body() instanceof String s
                && (s.contains("secondary rate limit") || s.contains("API rate limit exceeded"));
    }

    // The primary rate limit resets on a fixed clock tick up to an hour away, not within a few retries at
    // throttleFallbackMillis; x-ratelimit-reset (epoch seconds) tells us exactly when, so wait for that instead of
    // guessing short and burning the retry budget.
    private long rateLimitWaitMillis(HttpResponse<?> resp) {
        return resp.headers()
                .firstValue("x-ratelimit-reset")
                .filter(s -> !s.isBlank() && s.chars().allMatch(Character::isDigit))
                .map(s -> {
                    long resetEpochSeconds = Long.parseLong(s);
                    long nowEpochSeconds = System.currentTimeMillis() / 1000;
                    return Duration.ofSeconds(Math.max(0, resetEpochSeconds - nowEpochSeconds) + 1)
                            .toMillis();
                })
                .orElse(retryAfterMillis(resp, throttleFallbackMillis));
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
     * honored, so a date never crashes a long-running job.
     */
    public static long retryAfterMillis(HttpResponse<?> resp, long fallbackMillis) {
        return resp.headers()
                .firstValue("Retry-After")
                .filter(s -> !s.isBlank() && s.chars().allMatch(Character::isDigit))
                .map(s -> Duration.ofSeconds(Long.parseLong(s)).toMillis())
                .orElse(fallbackMillis);
    }
}
