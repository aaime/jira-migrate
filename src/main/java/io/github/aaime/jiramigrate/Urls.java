/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate;

/** URL helpers shared across stages. */
public final class Urls {

    private Urls() {}

    /** Removes a single trailing slash so a base URL can be concatenated with an absolute path. */
    public static String stripTrailingSlash(String s) {
        return s.endsWith("/") ? s.substring(0, s.length() - 1) : s;
    }
}
