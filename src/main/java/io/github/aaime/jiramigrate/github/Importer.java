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
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.github.aaime.jiramigrate.Concurrency;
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
 * Drives the GitHub Issue Import API over every exported ticket, recording each issue's resulting number in the
 * migration ledger, which makes the whole pass idempotent and restartable. Milestones and labels are created up front
 * (sequentially; the resulting map is read-only for the rest of the run).
 *
 * <p>Imports run on a small fixed thread pool: a cross-reference to a ticket not yet imported - whether it is a genuine
 * forward reference or simply a sibling still in flight on another thread - renders with a relink placeholder and is
 * patched by the second pass, which runs only after every import has finished. So import order carries no correctness
 * dependency; nothing here needs a dependency graph.
 */
public class Importer {

    // Package-private so tests that assert on strict submission order (WireMock scenario state machines) can force
    // one ticket at a time; production always runs the default.
    int concurrency = 6;

    // Reserved TLD (RFC 2606): can never collide with a real link, and reads as obviously broken if one ever leaks.
    private static final String RELINK_HOST = "https://relink.invalid/";
    private static final Pattern RELINK_TOKEN = Pattern.compile(Pattern.quote(RELINK_HOST) + "([A-Z]+-\\d+)");

    private final GitHubClient github;
    private final ExportStore store;
    private final Ledger migrationLedger;
    private final Ledger pendingLedger;
    private final Ledger relinkLedger;
    private final Ledger relinkDoneLedger;
    private final Transformer transformer;
    private final Set<String> exportKeys;
    private final String jiraBrowseBase;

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
        this.relinkLedger = new Ledger(work.relinkLedger());
        this.relinkDoneLedger = new Ledger(work.relinkDoneLedger());
        this.exportKeys = new HashSet<>(store.keys());
        this.jiraBrowseBase = jiraBaseUrl;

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
        relinkForwardRefs();
    }

    private void importOne(Ticket t, Map<String, Integer> milestones, boolean resuming)
            throws IOException, InterruptedException {
        String statusUrl = pendingLedger.get(t.key);
        if (statusUrl == null && resuming) {
            int existing = github.findIssueByTitlePrefix(t.key);
            if (existing >= 0) {
                migrationLedger.record(t.key, String.valueOf(existing));
                if (hasForwardReference(t)) relinkLedger.record(t.key, "");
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
        migrationLedger.record(t.key, String.valueOf(resolveNumber(t.key, statusUrl)));
        if (hasForwardReference(t)) relinkLedger.record(t.key, "");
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
            if (exportKeys.contains(key) && !migrationLedger.done(key)) return true;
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
    // this export not yet imported) gets a placeholder that the second pass replaces once every ticket is done;
    // a reference to something outside this export (e.g. a GEOT- ticket) is left as its Jira browse link.
    private String migratedIssueUrl(String key) {
        if (migrationLedger.done(key)) return issueUrl(migrationLedger.get(key));
        if (exportKeys.contains(key)) return RELINK_HOST + key;
        return null;
    }

    private String issueUrl(String number) {
        return "https://github.com/" + github.owner() + "/" + github.repo() + "/issues/" + number;
    }

    // Second pass: every ticket that rendered with a relink placeholder gets its issue body and comments patched
    // now that the whole export has been imported and every reference resolves. PATCH is idempotent, so a crash
    // here just re-patches the same content on restart; relinkDoneLedger only avoids the redundant calls.
    private void relinkForwardRefs() throws IOException, InterruptedException {
        int patched = 0;
        for (String key : store.keys()) {
            if (!relinkLedger.done(key) || relinkDoneLedger.done(key)) continue;
            int number = Integer.parseInt(migrationLedger.get(key));
            String body = github.getIssueBody(number);
            String relinked = relinkText(body);
            if (!relinked.equals(body)) github.updateIssueBody(number, relinked);
            for (GitHubClient.IssueComment c : github.listIssueComments(number)) {
                String relinkedComment = relinkText(c.body());
                if (!relinkedComment.equals(c.body())) github.updateComment(c.id(), relinkedComment);
            }
            relinkDoneLedger.record(key, "");
            patched++;
        }
        System.out.println("relink done: " + patched + " issues patched");
    }

    // Replaces every relink placeholder with the now-real issue URL, or the original Jira browse link if its target
    // was somehow never imported (e.g. excluded from the export after the forward reference was recorded).
    private String relinkText(String text) {
        Matcher m = RELINK_TOKEN.matcher(text);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            String key = m.group(1);
            String replacement =
                    migrationLedger.done(key) ? issueUrl(migrationLedger.get(key)) : jiraBrowseBase + "/browse/" + key;
            m.appendReplacement(out, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(out);
        return out.toString();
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
