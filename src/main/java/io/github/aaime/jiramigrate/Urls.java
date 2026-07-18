/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

/** URL helpers shared across stages. */
public final class Urls {

    private Urls() {}

    /** Removes a single trailing slash so a base URL can be concatenated with an absolute path. */
    public static String stripTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }

    /**
     * Percent-encodes a single path segment (e.g. a filename), so spaces and other reserved chars survive
     * {@code URI.create}. {@link URLEncoder} targets form data, not URL paths, so {@code +} is fixed back to
     * {@code %20} for spaces.
     */
    public static String encodePathSegment(String segment) {
        return URLEncoder.encode(segment, StandardCharsets.UTF_8).replace("+", "%20");
    }
}
