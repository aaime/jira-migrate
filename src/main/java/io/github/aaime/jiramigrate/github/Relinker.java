/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.export.ExportStore;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Second pass over every ticket that rendered with a relink placeholder, patching its issue body and comments once the
 * reference resolves - to an issue imported later in this same run, or to one in another project's repo (looked up live
 * via {@link ProjectRegistry}, since one project's migration has no fixed order relative to another's).
 *
 * <p>A ticket is marked done only once every placeholder it held resolves to a real issue; a remaining cross-project
 * reference whose target project has not been imported yet leaves the ticket pending, so a later standalone run (once
 * that other project exists) picks it up again. PATCH is idempotent, so a crash here just re-patches on restart.
 */
public class Relinker {

    // Reserved TLD (RFC 2606): can never collide with a real link, and reads as obviously broken if one ever leaks.
    static final String RELINK_HOST = "https://relink.invalid/";
    private static final Pattern RELINK_TOKEN = Pattern.compile(Pattern.quote(RELINK_HOST) + "([A-Z]+-\\d+)");

    private final GitHubClient github;
    private final ExportStore store;
    private final Ledger migrationLedger;
    private final Ledger relinkLedger;
    private final Ledger relinkDoneLedger;
    private final ProjectRegistry registry;
    private final String jiraBrowseBase;
    private final Map<String, Integer> externalCache = new HashMap<>();

    /** Builds a relinker over the ledgers the import pass populated, plus the registry for cross-project lookups. */
    public Relinker(
            GitHubClient github,
            ExportStore store,
            Ledger migrationLedger,
            Ledger relinkLedger,
            Ledger relinkDoneLedger,
            ProjectRegistry registry,
            String jiraBrowseBase) {
        this.github = github;
        this.store = store;
        this.migrationLedger = migrationLedger;
        this.relinkLedger = relinkLedger;
        this.relinkDoneLedger = relinkDoneLedger;
        this.registry = registry;
        this.jiraBrowseBase = jiraBrowseBase;
    }

    /**
     * Patches every placeholder-bearing issue whose references now resolve; leaves the rest pending for a later run.
     */
    public void relinkAll() throws IOException, InterruptedException {
        int patched = 0;
        int stillPending = 0;
        for (String key : store.keys()) {
            if (!relinkLedger.done(key) || relinkDoneLedger.done(key)) continue;
            int number = Integer.parseInt(migrationLedger.get(key));
            String body = github.getIssueBody(number);
            RelinkResult bodyResult = relinkText(body);
            if (!bodyResult.text().equals(body)) github.updateIssueBody(number, bodyResult.text());
            boolean fullyResolved = bodyResult.fullyResolved();
            for (GitHubClient.IssueComment c : github.listIssueComments(number)) {
                RelinkResult commentResult = relinkText(c.body());
                if (!commentResult.text().equals(c.body())) github.updateComment(c.id(), commentResult.text());
                fullyResolved &= commentResult.fullyResolved();
            }
            if (fullyResolved) {
                relinkDoneLedger.record(key, "");
                patched++;
            } else {
                stillPending++;
            }
        }
        System.out.println("relink done: " + patched + " issues patched"
                + (stillPending == 0 ? "" : ", " + stillPending + " still waiting on a cross-project reference"));
    }

    private record RelinkResult(String text, boolean fullyResolved) {}

    private RelinkResult relinkText(String text) throws IOException, InterruptedException {
        Matcher m = RELINK_TOKEN.matcher(text);
        StringBuilder out = new StringBuilder();
        boolean fullyResolved = true;
        while (m.find()) {
            String key = m.group(1);
            String replacement = resolve(key);
            if (replacement == null) {
                fullyResolved = false;
                replacement = jiraBrowseBase + "/browse/" + key;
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
