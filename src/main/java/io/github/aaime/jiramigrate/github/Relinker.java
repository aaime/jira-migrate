/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.Urls;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.model.Ticket;
import io.github.aaime.jiramigrate.transform.MarkupConverter;
import java.io.IOException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Second pass over every migrated ticket that links another migrated ticket, patching its issue body and comments once
 * the reference resolves - to an issue imported later in this same run, or to one in another project's repo (looked up
 * live via {@link ProjectRegistry}, since one project's migration has no fixed order relative to another's).
 *
 * <p>A ticket is marked done only once every link to a migrated ticket resolves to a real issue. A link this pass
 * cannot resolve yet goes back to the Jira browse link, which stays readable, and the ticket stays pending. A later run
 * (once the other project exists) matches that Jira link again and replaces it. PATCH is idempotent, so a crash here
 * just re-patches on restart.
 */
public class Relinker {

    // Reserved TLD (RFC 2606): can never collide with a real link, and reads as obviously broken if one ever leaks.
    static final String RELINK_HOST = "https://relink.invalid/";

    private final GitHubClient github;
    private final ExportStore store;
    private final Ledger migrationLedger;
    private final Ledger relinkDoneLedger;
    private final ProjectRegistry registry;
    private final String jiraBrowsePrefix; // e.g. https://osgeo-org.atlassian.net/browse/
    private final Pattern issueLink;
    private final Set<String> exportKeys;
    private final Map<String, Integer> externalCache = new HashMap<>();

    /** Builds a relinker over the ledgers the import pass populated, plus the registry for cross-project lookups. */
    public Relinker(
            GitHubClient github,
            ExportStore store,
            Ledger migrationLedger,
            Ledger relinkDoneLedger,
            ProjectRegistry registry,
            String jiraBaseUrl) {
        this.github = github;
        this.store = store;
        this.migrationLedger = migrationLedger;
        this.relinkDoneLedger = relinkDoneLedger;
        this.registry = registry;
        this.jiraBrowsePrefix = Urls.stripTrailingSlash(jiraBaseUrl) + "/browse/";
        this.issueLink = Pattern.compile(
                "(" + Pattern.quote(RELINK_HOST) + "|" + Pattern.quote(jiraBrowsePrefix) + ")([A-Z]+-\\d+)");
        this.exportKeys = new HashSet<>(store.keys());
    }

    /** Patches every migrated issue whose links now resolve; leaves the rest pending for a later run. */
    public void relinkAll() throws IOException, InterruptedException {
        int patched = 0;
        int stillPending = 0;
        for (String key : store.keys()) {
            if (relinkDoneLedger.done(key) || !migrationLedger.done(key)) continue;
            if (!linksMigratedTicket(store.load(key))) continue;

            // body and comments; PATCH only what changed
            int number = Integer.parseInt(migrationLedger.get(key));
            String body = github.getIssueBody(number);
            RelinkResult bodyResult = relinkText(key, body);
            boolean changed = !bodyResult.text().equals(body);
            if (changed) github.updateIssueBody(number, bodyResult.text());
            boolean fullyResolved = bodyResult.fullyResolved();
            for (GitHubClient.IssueComment c : github.listIssueComments(number)) {
                RelinkResult commentResult = relinkText(key, c.body());
                if (!commentResult.text().equals(c.body())) {
                    github.updateComment(c.id(), commentResult.text());
                    changed = true;
                }
                fullyResolved &= commentResult.fullyResolved();
            }

            if (changed) patched++;
            if (fullyResolved) relinkDoneLedger.record(key, "");
            else stillPending++;
        }
        System.out.println("relink done: " + patched + " issues patched"
                + (stillPending == 0 ? "" : ", " + stillPending + " still waiting on a cross-project reference"));
    }

    /**
     * True when the ticket links a ticket of this export or of a registry project. The check reads the export, not the
     * import: a link may render as a placeholder even when its target is imported by the time the ticket finishes.
     */
    private boolean linksMigratedTicket(Ticket t) {
        if (MarkupConverter.referencedKeys(t.description).stream().anyMatch(this::isMigrated)) return true;
        for (Ticket.Comment c : t.comments) {
            if (MarkupConverter.referencedKeys(c.body).stream().anyMatch(this::isMigrated)) return true;
        }
        return false;
    }

    private boolean isMigrated(String key) {
        return exportKeys.contains(key) || registry.knows(key);
    }

    private record RelinkResult(String text, boolean fullyResolved) {}

    /**
     * Replaces placeholders and Jira links to migrated tickets with their GitHub issue URL. The Jira link to the ticket
     * itself stays: it is the "Migrated from" footer.
     */
    private RelinkResult relinkText(String ownKey, String text) throws IOException, InterruptedException {
        Matcher m = issueLink.matcher(text);
        StringBuilder out = new StringBuilder();
        boolean fullyResolved = true;
        while (m.find()) {
            String key = m.group(2);
            boolean placeholder = m.group(1).equals(RELINK_HOST);
            if (!placeholder && (key.equals(ownKey) || !isMigrated(key))) continue;
            String replacement = resolve(key);
            if (replacement == null) {
                fullyResolved = false;
                replacement = jiraBrowsePrefix + key;
            }
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return new RelinkResult(out.toString(), fullyResolved);
    }

    /**
     * The GitHub issue URL for {@code key}, or null when unresolved for now: an in-project ticket not yet imported
     * (rare, relinkAll runs after the whole import loop), or a cross-project ticket whose project is not imported yet.
     */
    private String resolve(String key) throws IOException, InterruptedException {
        if (migrationLedger.done(key)) return issueUrl(github, migrationLedger.get(key));
        GitHubClient external = registry.clientFor(key);
        if (external == null) return null;
        Integer number = lookupExternalCached(external, key);
        return number == null ? null : issueUrl(external, String.valueOf(number));
    }

    private Integer lookupExternalCached(GitHubClient external, String key) throws IOException, InterruptedException {
        if (externalCache.containsKey(key)) return externalCache.get(key);
        int found = external.findIssueByTitlePrefix(key);
        Integer value = found >= 0 ? found : null;
        externalCache.put(key, value);
        return value;
    }

    private static String issueUrl(GitHubClient client, String number) {
        return "https://github.com/" + client.owner() + "/" + client.repo() + "/issues/" + number;
    }
}
