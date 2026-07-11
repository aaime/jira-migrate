/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.github;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;
import io.github.aaime.jiramigrate.Concurrency;
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.export.JiraCommentClient;
import io.github.aaime.jiramigrate.model.Ticket;
import io.github.aaime.jiramigrate.transform.ImportPayload;
import io.github.aaime.jiramigrate.transform.MarkupConverter;
import io.github.aaime.jiramigrate.transform.Transformer;
import io.github.aaime.jiramigrate.usermap.UserMap;

/**
 * Drives the GitHub Issue Import API over every exported ticket, recording each issue's resulting number in the
 * migration ledger, which makes the whole pass idempotent and restartable. Milestones and labels are created up front
 * (sequentially; the resulting map is read-only for the rest of the run).
 *
 * <p>Imports run on a small fixed thread pool: a cross-reference to a ticket not yet imported - whether it is a genuine
 * forward reference, a sibling still in flight on another thread, or a ticket that belongs to another project
 * altogether (see {@link ProjectRegistry}) - renders with a relink placeholder, resolved by {@link Relinker} after
 * every import in this run has finished. So import order carries no correctness dependency; nothing here needs a
 * dependency graph.
 */
public class Importer {

    // Package-private so tests that assert on strict submission order (WireMock scenario state machines) can force
    // one ticket at a time; production always runs the default.
    int concurrency = 6;

    private final GitHubClient github;
    private final ExportStore store;
    private final Ledger migrationLedger;
    private final Ledger pendingLedger;
    private final Ledger relinkLedger;
    private final Ledger relinkDoneLedger;
    private final Ledger breadcrumbLedger;
    private final Transformer transformer;
    private final Set<String> exportKeys;
    private final ProjectRegistry registry;
    private final String jiraBrowseBase;
    private final JiraCommentClient breadcrumbClient;

    public Importer(GitHubClient github, ExportStore store, WorkDir work, String jiraBaseUrl) {
        this(github, store, work, jiraBaseUrl, false, ProjectRegistry.EMPTY);
    }

    public Importer(GitHubClient github, ExportStore store, WorkDir work, String jiraBaseUrl, boolean skipMentions) {
        this(github, store, work, jiraBaseUrl, skipMentions, ProjectRegistry.EMPTY);
    }

    public Importer(
            GitHubClient github,
            ExportStore store,
            WorkDir work,
            String jiraBaseUrl,
            boolean skipMentions,
            ProjectRegistry registry) {
        this(github, store, work, jiraBaseUrl, skipMentions, registry, null);
    }

    /**
     * @param skipMentions when true the user map is used only to resolve display names, never {@code @mentions}, so the
     *     migration can run without confirmed identities (or before consent is gathered)
     * @param registry other projects' repos, for cross-project references (e.g. a GEOS ticket linking to a GEOT one)
     * @param breadcrumbClient when non-null, posts a "migrated to GitHub" comment back on each ticket's original Jira
     *     issue right after it is imported; null disables the breadcrumb entirely
     */
    public Importer(
            GitHubClient github,
            ExportStore store,
            WorkDir work,
            String jiraBaseUrl,
            boolean skipMentions,
            ProjectRegistry registry,
            JiraCommentClient breadcrumbClient) {
        this.github = github;
        this.store = store;
        this.migrationLedger = new Ledger(work.migrationLedger());
        this.pendingLedger = new Ledger(work.pendingImportLedger());
        this.relinkLedger = new Ledger(work.relinkLedger());
        this.relinkDoneLedger = new Ledger(work.relinkDoneLedger());
        this.breadcrumbLedger = new Ledger(work.breadcrumbLedger());
        this.exportKeys = new HashSet<>(store.keys());
        this.registry = registry;
        this.jiraBrowseBase = jiraBaseUrl;
        this.breadcrumbClient = breadcrumbClient;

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
        List<Ticket> pending = new ArrayList<>();
        int skipped = 0;
        for (String key : store.keys()) {
            if (migrationLedger.done(key)) {
                skipped++;
                continue;
            }
            pending.add(store.load(key));
        }

        AtomicInteger done = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(concurrency);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (Ticket t : pending) {
                futures.add(pool.submit(() -> {
                    importOne(t, milestones, resuming);
                    int count = done.incrementAndGet();
                    if (count % 100 == 0) System.out.println("imported " + count + " issues");
                    return null;
                }));
            }
            Concurrency.awaitAll(futures);
        } finally {
            pool.shutdown();
        }

        System.out.println("import done: " + done.get() + " imported, " + skipped + " skipped");
        newRelinker().relinkAll();
    }

    private Relinker newRelinker() {
        return new Relinker(github, store, migrationLedger, relinkLedger, relinkDoneLedger, registry, jiraBrowseBase);
    }

    private void importOne(Ticket t, Map<String, Integer> milestones, boolean resuming)
            throws IOException, InterruptedException {
        String statusUrl = pendingLedger.get(t.key);
        if (statusUrl == null && resuming) {
            int existing = github.findIssueByTitlePrefix(t.key);
            if (existing >= 0) {
                finishTicket(t, existing);
                return;
            }
        }
        if (statusUrl == null) {
            ImportPayload payload = transformer.transform(t);
            if (payload.milestoneName != null) {
                payload.issue.milestone = milestones.get(payload.milestoneName);
            }
            statusUrl = github.startImport(Json.MAPPER.writeValueAsString(payload));
            // Recorded before polling: a crash mid-poll re-polls this URL on restart, never resubmits the import.
            pendingLedger.record(t.key, statusUrl);
        }
        finishTicket(t, resolveNumber(t.key, statusUrl));
    }

    private void finishTicket(Ticket t, int issueNumber) throws IOException, InterruptedException {
        migrationLedger.record(t.key, String.valueOf(issueNumber));
        if (hasForwardReference(t)) relinkLedger.record(t.key, "");
        postBreadcrumb(t.key, issueNumber);
    }

    // Best-effort: a Jira-side write failure (e.g. the ticket was locked or archived since export) must not fail
    // the migration itself, so it is logged and skipped rather than propagated.
    private void postBreadcrumb(String key, int issueNumber) {
        if (breadcrumbClient == null || breadcrumbLedger.done(key)) return;
        String url = "https://github.com/" + github.owner() + "/" + github.repo() + "/issues/" + issueNumber;
        try {
            breadcrumbClient.postComment(key, "This issue was migrated to GitHub: " + url);
            breadcrumbLedger.record(key, "");
        } catch (IOException e) {
            System.out.println("could not post breadcrumb comment on " + key + ": " + e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.out.println("could not post breadcrumb comment on " + key + ": interrupted");
        }
    }

    // A forward reference is one to a ticket that is part of this export but was not yet imported when t was
    // transformed; it rendered with the relink placeholder and needs the second pass.
    private boolean hasForwardReference(Ticket t) {
        if (referencesPlaceholder(t.description)) return true;
        for (Ticket.Comment c : t.comments) {
            if (referencesPlaceholder(c.body)) return true;
        }
        return false;
    }

    private boolean referencesPlaceholder(String html) {
        for (String key : MarkupConverter.referencedKeys(html)) {
            if (migrationLedger.done(key)) continue;
            if (exportKeys.contains(key) || registry.knows(key)) return true;
        }
        return false;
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

    // Live cross-reference target: an already-imported issue links directly. A forward reference (to a ticket in
    // this export, or in another project the registry knows about, not yet imported) gets a placeholder that
    // Relinker replaces once it resolves; a reference to something outside both (e.g. an untracked project) is
    // left as its Jira browse link.
    private String migratedIssueUrl(String key) {
        if (migrationLedger.done(key))
            return "https://github.com/" + github.owner() + "/" + github.repo() + "/issues/" + migrationLedger.get(key);
        if (exportKeys.contains(key) || registry.knows(key)) return Relinker.RELINK_HOST + key;
        return null;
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
