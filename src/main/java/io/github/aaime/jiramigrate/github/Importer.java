/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.github;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.model.Ticket;
import io.github.aaime.jiramigrate.transform.ImportPayload;
import io.github.aaime.jiramigrate.transform.MarkupConverter;
import io.github.aaime.jiramigrate.transform.Transformer;
import io.github.aaime.jiramigrate.usermap.UserMap;

/**
 * Drives the GitHub Issue Import API over every exported ticket in ascending GEOS-id order, so backward
 * cross-references resolve to already-imported issues. Milestones and labels are created up front; each issue is
 * imported and its resulting number recorded in the migration ledger, which makes the whole pass idempotent and
 * restartable.
 */
public class Importer {

    private final GitHubClient github;
    private final ExportStore store;
    private final Ledger migrationLedger;
    private final Ledger pendingLedger;
    private final Transformer transformer;

    public Importer(GitHubClient github, ExportStore store, WorkDir work, String jiraBaseUrl) {
        this(github, store, work, jiraBaseUrl, false);
    }

    /**
     * @param skipMentions when true the user map is used only to resolve display names, never {@code @mentions}, so the
     *     migration can run without confirmed identities (or before consent is gathered)
     */
    public Importer(GitHubClient github, ExportStore store, WorkDir work, String jiraBaseUrl, boolean skipMentions) {
        this.github = github;
        this.store = store;
        this.migrationLedger = new Ledger(work.migrationLedger());
        this.pendingLedger = new Ledger(work.pendingImportLedger());

        UserMap users = new UserMap(work.usersFile());
        users.seed(store.loadAccounts());
        Ledger attachments = new Ledger(work.attachmentsLedger());
        UnaryOperator<String> display = skipMentions ? users::plainName : users::displayName;
        UnaryOperator<String> attachmentUrl = id -> attachments.done(id) ? attachments.get(id) : null;
        UnaryOperator<String> issueRef = this::migratedIssueUrl;
        MarkupConverter converter = new MarkupConverter(display, attachmentUrl, issueRef);
        this.transformer = new Transformer(jiraBaseUrl, display, converter);
    }

    public void importAll() throws IOException, InterruptedException {
        Map<String, Integer> milestones = createMilestonesAndLabels();
        // A prior run left progress: an import may have been submitted but died before its pending URL was recorded, so
        // before resubmitting we look for an already-created issue by title. On a clean first run this never fires.
        boolean resuming = !migrationLedger.isEmpty() || !pendingLedger.isEmpty();
        int done = 0;
        int skipped = 0;
        for (String key : store.keys()) {
            if (migrationLedger.done(key)) {
                skipped++;
                continue;
            }
            importOne(store.load(key), milestones, resuming);
            if (++done % 100 == 0) System.out.println("imported " + done + " issues");
        }
        System.out.println("import done: " + done + " imported, " + skipped + " skipped");
    }

    private void importOne(Ticket t, Map<String, Integer> milestones, boolean resuming)
            throws IOException, InterruptedException {
        String statusUrl = pendingLedger.get(t.key);
        if (statusUrl == null) {
            if (resuming) {
                int existing = github.findIssueByTitlePrefix(t.key);
                if (existing >= 0) {
                    migrationLedger.record(t.key, String.valueOf(existing));
                    return;
                }
            }
            ImportPayload payload = transformer.transform(t);
            if (payload.milestoneName != null) {
                payload.issue.milestone = milestones.get(payload.milestoneName);
            }
            statusUrl = github.startImport(Json.MAPPER.writeValueAsString(payload));
            // Recorded before polling: a crash mid-poll re-polls this URL on restart, never resubmits the import.
            pendingLedger.record(t.key, statusUrl);
        }
        migrationLedger.record(t.key, String.valueOf(resolveNumber(t.key, statusUrl)));
    }

    // Poll the import; if the status URL has expired since a prior run, find the already-created issue by title.
    private int resolveNumber(String key, String statusUrl) throws IOException, InterruptedException {
        try {
            return github.pollImport(statusUrl);
        } catch (IOException e) {
            int existing = github.findIssueByTitlePrefix(key);
            if (existing < 0) throw e;
            return existing;
        }
    }

    // Live cross-reference target: only issues already recorded this run can link.
    private String migratedIssueUrl(String key) {
        if (!migrationLedger.done(key)) return null;
        return "https://github.com/" + github.owner() + "/" + github.repo() + "/issues/" + migrationLedger.get(key);
    }

    // Single pre-pass: collect every fixVersion and label in one read of the export, then create the milestones and
    // labels the import references. The per-ticket load in importAll is unavoidable; this avoids two extra full scans.
    private Map<String, Integer> createMilestonesAndLabels() throws IOException, InterruptedException {
        Set<String> versions = new LinkedHashSet<>();
        Set<String> labels = new LinkedHashSet<>();
        for (String key : store.keys()) {
            Ticket t = store.load(key);
            versions.addAll(t.fixVersions);
            labels.addAll(Transformer.labels(t));
        }
        Map<String, Integer> byTitle = new HashMap<>(github.listMilestones());
        for (String v : versions) {
            if (!byTitle.containsKey(v)) byTitle.put(v, github.createMilestone(v));
        }
        for (String name : labels) github.createLabel(name);
        return byTitle;
    }
}
