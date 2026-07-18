/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import java.util.Map;

/**
 * Maps a Jira project prefix (e.g. {@code GEOT}) to the {@link GitHubClient} for the repo that project was migrated (or
 * will be migrated) to, so a cross-project reference (e.g. a GeoServer ticket linking to a GeoTools one) can be
 * resolved by searching that repo directly - live, with no stored ticket-to-issue map and no import-order dependency
 * between the two projects.
 */
public class ProjectRegistry {

    public static final ProjectRegistry EMPTY = new ProjectRegistry(Map.of());

    private final Map<String, GitHubClient> byPrefix;

    /** Builds a registry from Jira project prefix to the client for that project's target repo. */
    public ProjectRegistry(Map<String, GitHubClient> byPrefix) {
        this.byPrefix = byPrefix;
    }

    /** The Jira project prefix of a ticket key, e.g. {@code "GEOT"} for {@code "GEOT-1234"}. */
    public static String prefixOf(String key) {
        int dash = key.indexOf('-');
        return dash < 0 ? key : key.substring(0, dash);
    }

    /** True when this registry has an entry for {@code key}'s project prefix. */
    public boolean knows(String key) {
        return byPrefix.containsKey(prefixOf(key));
    }

    /** The client for the repo {@code key}'s project migrates to, or null if this registry has no entry for it. */
    public GitHubClient clientFor(String key) {
        return byPrefix.get(prefixOf(key));
    }
}
