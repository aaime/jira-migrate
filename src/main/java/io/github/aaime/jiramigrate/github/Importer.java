/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import io.github.aaime.jiramigrate.Concurrency;
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.export.JiraCommentClient;
import io.github.aaime.jiramigrate.model.Ticket;
import io.github.aaime.jiramigrate.transform.ImportPayload;
import io.github.aaime.jiramigrate.transform.LabelColors;
import io.github.aaime.jiramigrate.transform.MarkupConverter;
import io.github.aaime.jiramigrate.transform.Transformer;
import io.github.aaime.jiramigrate.usermap.UserMap;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.UnaryOperator;

/**
 * Drives the GitHub Issue Import API over every exported ticket, recording each issue's resulting number in the
 * migration ledger, which makes the whole pass idempotent and restartable. Labels are created up front, sequentially.
 * There are no GitHub milestones: a GEOS fix routinely backports to several maintained branches at once, and GitHub
 * allows only one milestone per issue, so every fixVersion is a label instead (see {@link Transformer#labels}).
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
    private final Ledger relinkDoneLedger;
    private final Ledger breadcrumbLedger;
    private final Transformer transformer;
    private final Set<String> exportKeys;
    private final ProjectRegistry registry;
    private final String jiraBrowseBase;
    private final JiraCommentClient breadcrumbClient;

    // Set once in createLabels() before the import pool starts, then only read: an immutable lowercased-name ->
    // chosen-casing map, safe to share across the import threads without further synchronization.
    private Map<String, String> canonicalLabel = Map.of();

    /** Imports with mentions enabled, no cross-project registry, and no Jira breadcrumb. */
    public Importer(GitHubClient github, ExportStore store, WorkDir work, String jiraBaseUrl) {
        this(github, store, work, jiraBaseUrl, false, ProjectRegistry.EMPTY);
    }

    /** Imports with the given mention and cross-project settings, but no Jira breadcrumb. */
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
     * Fully configured importer.
     *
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

    /** Imports every not-yet-migrated ticket, then runs the relink pass; idempotent and restartable via the ledgers. */
    public void importAll() throws IOException, InterruptedException {
        createLabels();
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
                    importOne(t, resuming);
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
        return new Relinker(github, store, migrationLedger, relinkDoneLedger, registry, jiraBrowseBase);
    }

    /**
     * Converts each migrated ticket again, with its links resolved, and updates the issue body and the comments whose
     * text changed. Comments are matched by position. A ticket is skipped when its issue title does not start with the
     * ticket key, or when the issue has a different number of comments than the export. Other mention or project
     * settings than the import's rewrite names and cross-project links.
     */
    public void refresh(Collection<String> keys) throws IOException, InterruptedException {
        Relinker relinker = newRelinker();
        int updated = 0;
        for (String key : new LinkedHashSet<>(keys)) {
            // checks: migrated, the ledger number is this ticket's issue, no comments added or removed
            if (!migrationLedger.done(key)) {
                System.out.println("skipping " + key + ": not migrated");
                continue;
            }
            int number = Integer.parseInt(migrationLedger.get(key));
            GitHubClient.IssueText issue = github.getIssue(number);
            if (!issue.title().startsWith(key + ": ")) {
                System.out.printf("skipping %s: issue #%d has title \"%s\"%n", key, number, issue.title());
                continue;
            }
            ImportPayload payload = transformer.transform(store.load(key));
            List<GitHubClient.IssueComment> comments = github.listIssueComments(number);
            if (comments.size() != payload.comments.size()) {
                System.out.printf(
                        "skipping %s: issue #%d has %d comments, the export has %d%n",
                        key, number, comments.size(), payload.comments.size());
                continue;
            }

            // body and comments; PATCH only what changed
            Relinker.RelinkResult body = relinker.relinkText(key, payload.issue.body);
            boolean changed = !body.text().equals(issue.body());
            if (changed) github.updateIssueBody(number, body.text());
            boolean fullyResolved = body.fullyResolved();
            for (int i = 0; i < comments.size(); i++) {
                Relinker.RelinkResult comment = relinker.relinkText(key, payload.comments.get(i).body);
                if (!comment.text().equals(comments.get(i).body())) {
                    github.updateComment(comments.get(i).id(), comment.text());
                    changed = true;
                }
                fullyResolved &= comment.fullyResolved();
            }

            if (changed) updated++;
            if (fullyResolved) relinkDoneLedger.record(key, "");
        }
        System.out.println("refresh done: " + updated + " issues updated");
    }

    private void importOne(Ticket t, boolean resuming) throws IOException, InterruptedException {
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
            payload.issue.labels.replaceAll(n -> canonicalLabel.getOrDefault(n.toLowerCase(Locale.ROOT), n));
            statusUrl = github.startImport(Json.MAPPER.writeValueAsString(payload));
            // Recorded before polling: a crash mid-poll re-polls this URL on restart, never resubmits the import.
            pendingLedger.record(t.key, statusUrl);
        }
        finishTicket(t, resolveNumber(t.key, statusUrl));
    }

    private void finishTicket(Ticket t, int issueNumber) throws IOException, InterruptedException {
        migrationLedger.record(t.key, String.valueOf(issueNumber));
        postBreadcrumb(t.key, issueNumber);
    }

    /**
     * Posts a "migrated to GitHub" comment back on the Jira issue; best-effort, a Jira-side write failure (e.g. the
     * ticket was locked or archived since export) is logged and skipped rather than propagated.
     */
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

    /** Polls the import; if the status URL has expired since a prior run, finds the already-created issue by title. */
    private int resolveNumber(String key, String statusUrl) throws IOException, InterruptedException {
        try {
            return github.pollImport(statusUrl);
        } catch (IOException e) {
            int existing = github.findIssueByTitlePrefix(key);
            if (existing < 0) throw e;
            return existing;
        }
    }

    /**
     * Live cross-reference target for {@code key}: the GitHub issue URL if already imported, a relink placeholder if it
     * is a forward reference within this export or a registry-known project, or null to leave the Jira browse link.
     */
    private String migratedIssueUrl(String key) {
        if (migrationLedger.done(key))
            return "https://github.com/" + github.owner() + "/" + github.repo() + "/issues/" + migrationLedger.get(key);
        if (exportKeys.contains(key) || registry.knows(key)) return Relinker.RELINK_HOST + key;
        return null;
    }

    /**
     * Collects every label in one read of the export, picks one casing per case-insensitive name, and creates them all
     * up front, sequentially; see {@link Transformer#labels} for why every fixVersion becomes a label.
     */
    private void createLabels() throws IOException, InterruptedException {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (String key : store.keys()) {
            for (String name : Transformer.labels(store.load(key))) counts.merge(name, 1, Integer::sum);
        }
        canonicalLabel = canonicalize(counts, github.listLabelNames());
        Set<String> toCreate = new LinkedHashSet<>();
        for (String name : counts.keySet()) toCreate.add(canonicalLabel.get(name.toLowerCase(Locale.ROOT)));
        for (String name : toCreate) {
            github.createLabel(name, LabelColors.colorFor(name));
        }
    }

    /**
     * Chooses one casing per case-insensitive label so creation and the issue payload reference an identical string:
     * GitHub label names are unique case-insensitively yet the import API matches them case-sensitively. A casing
     * already present in the repo always wins (a prior run created it and GitHub keeps that casing, so import must use
     * it); otherwise the most-used export variant wins, ties broken lexically for determinism. Returns lowercased name
     * -> chosen casing.
     */
    private static Map<String, String> canonicalize(Map<String, Integer> counts, List<String> existing) {
        Map<String, String> best = new HashMap<>();
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            String name = e.getKey();
            String lower = name.toLowerCase(Locale.ROOT);
            String cur = best.get(lower);
            if (cur == null
                    || e.getValue() > counts.get(cur)
                    || (e.getValue().equals(counts.get(cur)) && name.compareTo(cur) < 0)) {
                best.put(lower, name);
            }
        }
        for (String name : existing) best.put(name.toLowerCase(Locale.ROOT), name);
        return best;
    }
}
