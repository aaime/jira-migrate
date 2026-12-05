/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.github.GitHubClient.IssueComment;
import io.github.aaime.jiramigrate.model.Ticket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ImporterTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Before
    public void stubLabels() {
        // createLabels() lists existing labels (none in tests) and creates each; default stubs so every test can run.
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/labels"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/labels"))
                .willReturn(aResponse().withStatus(201).withBody("{}")));
    }

    @Test
    public void testImportOrderCrossRefAndIdempotency() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        one.fixVersions.add("2.28.0");
        store.save(one);

        Ticket two = new Ticket();
        two.key = "GEOS-2";
        two.summary = "second";
        // references GEOS-1, which imports first and must relink to its GitHub issue
        two.description = "<p>see <a href=\"" + base + "/browse/GEOS-1\">GEOS-1</a></p>";
        store.save(two);
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/labels"))
                .willReturn(aResponse().withStatus(201).withBody("{}")));

        wire.stubFor(post(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("GEOS-1:"))
                .willReturn(
                        aResponse().withStatus(202).withBody("{\"url\":\"" + base + "/repos/o/r/import/issues/11\"}")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("GEOS-2:"))
                .willReturn(
                        aResponse().withStatus(202).withBody("{\"url\":\"" + base + "/repos/o/r/import/issues/22\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/42\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/22"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/43\"}")));
        // relink pass: GEOS-2 links a migrated ticket, so it is checked, and needs no change
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/43"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"body\":\"see [GEOS-1](https://github.com/o/r/issues/42)\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/43/comments"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        newImporter(github, store, work, base).importAll();

        Ledger ledger = new Ledger(work.migrationLedger());
        assertEquals("42", ledger.get("GEOS-1"));
        assertEquals("43", ledger.get("GEOS-2"));

        // GEOS-2 body must have relinked GEOS-1 to its migrated GitHub issue
        wire.verify(postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("GEOS-2:"))
                .withRequestBody(containing("github.com/o/r/issues/42")));

        // relink checked GEOS-2, whose link was already resolved at import, and left it unchanged
        wire.verify(getRequestedFor(urlPathEqualTo("/repos/o/r/issues/43")));
        wire.verify(0, patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/43")));

        // rerun: both already in ledger, no further import submissions
        newImporter(github, store, work, base).importAll();
        wire.verify(2, postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues")));
    }

    // A crash after startImport recorded the status URL, but before the migration ledger was written, must not
    // resubmit the import on restart: the pending status URL is re-polled instead, so no duplicate issue is created.
    @Test
    public void testRestartRepollsPendingWithoutResubmitting() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        store.save(one);

        String statusUrl = base + "/repos/o/r/import/issues/11";
        new Ledger(work.pendingImportLedger()).record("GEOS-1", statusUrl);
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/42\"}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        newImporter(github, store, work, base).importAll();

        assertEquals("42", new Ledger(work.migrationLedger()).get("GEOS-1"));
        wire.verify(0, postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues")));
    }

    // A crash between startImport and recording the pending URL leaves no pending entry at all. On restart (detected
    // because a prior ticket is already in the migration ledger) the issue is found by title, not resubmitted.
    @Test
    public void testRestartFindsSubmittedButUnrecordedImportByTitle() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        store.save(one);
        Ticket two = new Ticket();
        two.key = "GEOS-2";
        two.summary = "second";
        store.save(two);

        // prior run imported GEOS-1, then submitted GEOS-2 and died before recording its pending URL
        new Ledger(work.migrationLedger()).record("GEOS-1", "42");
        wire.stubFor(get(urlPathEqualTo("/search/issues"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"items\":[{\"title\":\"GEOS-2: second\",\"number\":43}]}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        newImporter(github, store, work, base).importAll();

        assertEquals("43", new Ledger(work.migrationLedger()).get("GEOS-2"));
        wire.verify(0, postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues")));
    }

    // If the pending status URL has expired by restart time, fall back to finding the already-created issue by title.
    // A decoy issue that merely references GEOS-1 in its title must be ignored: only a "GEOS-1: " prefix matches.
    @Test
    public void testRestartFallsBackToTitleSearchWhenStatusUrlExpired() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        store.save(one);

        new Ledger(work.pendingImportLedger()).record("GEOS-1", base + "/repos/o/r/import/issues/gone");
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/gone"))
                .willReturn(aResponse().withStatus(404)));
        wire.stubFor(get(urlPathEqualTo("/search/issues"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"items\":["
                                + "{\"title\":\"Regression from GEOS-1: keep old\",\"number\":99},"
                                + "{\"title\":\"GEOS-1: first\",\"number\":42}]}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        newImporter(github, store, work, base).importAll();

        assertEquals("42", new Ledger(work.migrationLedger()).get("GEOS-1"));
        wire.verify(0, postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues")));
    }

    // GEOS-1 references GEOS-2, a higher (not-yet-imported) id: it must render with the relink placeholder, then the
    // second pass patches both the issue body and a comment once GEOS-2 exists.
    @Test
    public void testForwardReferenceIsRelinkedAfterTargetImports() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        one.description = "<p>see <a href=\"" + base + "/browse/GEOS-2\">GEOS-2</a></p>";
        Ticket.Comment comment = new Ticket.Comment();
        comment.body = "<p>also see <a href=\"" + base + "/browse/GEOS-2\">GEOS-2</a></p>";
        one.comments.add(comment);
        store.save(one);

        Ticket two = new Ticket();
        two.key = "GEOS-2";
        two.summary = "second";
        store.save(two);
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("GEOS-1:"))
                .willReturn(
                        aResponse().withStatus(202).withBody("{\"url\":\"" + base + "/repos/o/r/import/issues/11\"}")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("GEOS-2:"))
                .willReturn(
                        aResponse().withStatus(202).withBody("{\"url\":\"" + base + "/repos/o/r/import/issues/22\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/42\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/22"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/43\"}")));

        // relink second pass: GEOS-1 (issue 42) body and one comment both still carry the placeholder
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"body\":\"see https://relink.invalid/GEOS-2 for details\"}")));
        wire.stubFor(get(urlPathMatching("/repos/o/r/issues/42/comments.*"))
                .withQueryParam("page", equalTo("1"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":501,\"body\":\"also https://relink.invalid/GEOS-2\"}]")));
        wire.stubFor(get(urlPathMatching("/repos/o/r/issues/42/comments.*"))
                .withQueryParam("page", equalTo("2"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(patch(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));
        wire.stubFor(patch(urlPathEqualTo("/repos/o/r/issues/comments/501"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        newImporter(github, store, work, base).importAll();

        // GEOS-1 was submitted before GEOS-2 existed, so it must have carried the relink placeholder, not a dead link
        wire.verify(postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("GEOS-1:"))
                .withRequestBody(containing("relink.invalid/GEOS-2")));

        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(containing("github.com/o/r/issues/43")));
        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/comments/501"))
                .withRequestBody(containing("github.com/o/r/issues/43")));
    }

    // A GEOS ticket references a GEOT ticket: the registry resolves it against the external repo, live, with no
    // stored ticket-to-issue map and no dependency on which project imports first.
    @Test
    public void testCrossProjectReferenceIsRelinkedAgainstExternalRepo() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        one.description = "<p>see <a href=\"" + base + "/browse/GEOT-99\">GEOT-99</a></p>";
        store.save(one);
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/import/issues"))
                .willReturn(
                        aResponse().withStatus(202).withBody("{\"url\":\"" + base + "/repos/o/r/import/issues/11\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/42\"}")));

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{\"body\":\"see https://relink.invalid/GEOT-99\"}")));
        wire.stubFor(get(urlPathMatching("/repos/o/r/issues/42/comments.*"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(get(urlPathEqualTo("/search/issues"))
                .withQueryParam("q", equalTo("repo:other/geotools in:title \"GEOT-99:\" type:issue"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"items\":[{\"title\":\"GEOT-99: fix\",\"number\":7}]}")));
        wire.stubFor(patch(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        GitHubClient geotools = new GitHubClient("tok", "other", "geotools", base, base);
        ProjectRegistry registry = new ProjectRegistry(java.util.Map.of("GEOT", geotools));
        Importer importer = new Importer(github, store, work, base, false, registry);
        importer.concurrency = 1;
        importer.importAll();

        wire.verify(postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("relink.invalid/GEOT-99")));
        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(containing("github.com/other/geotools/issues/7")));
    }

    // A confirmed migration posts a breadcrumb comment back on the original Jira issue, once, pointing at the new
    // GitHub issue; a rerun (already in the ledger) must not post it again.
    @Test
    public void testPostsJiraBreadcrumbOnceAfterImport() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        store.save(one);
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/import/issues"))
                .willReturn(
                        aResponse().withStatus(202).withBody("{\"url\":\"" + base + "/repos/o/r/import/issues/11\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/11"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/42\"}")));
        wire.stubFor(post(urlPathEqualTo("/rest/api/2/issue/GEOS-1/comment"))
                .willReturn(aResponse().withStatus(201).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        io.github.aaime.jiramigrate.export.JiraCommentClient breadcrumb =
                new io.github.aaime.jiramigrate.export.JiraCommentClient(base, "e", "t");
        Importer importer = new Importer(github, store, work, base, false, ProjectRegistry.EMPTY, breadcrumb);
        importer.concurrency = 1;
        importer.importAll();

        wire.verify(postRequestedFor(urlPathEqualTo("/rest/api/2/issue/GEOS-1/comment"))
                .withRequestBody(containing("github.com/o/r/issues/42")));

        // rerun: GEOS-1 already migrated, must not post the breadcrumb a second time
        Importer rerun = new Importer(github, store, work, base, false, ProjectRegistry.EMPTY, breadcrumb);
        rerun.concurrency = 1;
        rerun.importAll();
        wire.verify(1, postRequestedFor(urlPathEqualTo("/rest/api/2/issue/GEOS-1/comment")));
    }

    // Two JIRA labels differing only in case collapse to one GitHub label (names are unique case-insensitively). The
    // most-used casing wins, ties broken lexically, and the import payload must reference that same casing or the
    // import API rejects it as an unknown label.
    @Test
    public void testLabelCaseCollapsesToMostUsedCasing() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        one.labels.add("SLD");
        store.save(one);
        Ticket two = new Ticket();
        two.key = "GEOS-2";
        two.summary = "second";
        two.labels.add("sld"); // ties 1-1 with "SLD"; "SLD" wins on the lexical tie-break
        store.save(two);

        stubImport(base, "GEOS-1", 11, 42);
        stubImport(base, "GEOS-2", 22, 43);

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        newImporter(github, store, work, base).importAll();

        wire.verify(postRequestedFor(urlPathEqualTo("/repos/o/r/labels")).withRequestBody(containing("\"SLD\"")));
        wire.verify(0, postRequestedFor(urlPathEqualTo("/repos/o/r/labels")).withRequestBody(containing("\"sld\"")));
        wire.verify(postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing("GEOS-2:"))
                .withRequestBody(containing("\"SLD\"")));
    }

    // Restart safety: a casing already present in the repo (created by a prior run, which GitHub keeps verbatim) must
    // win over the most-used heuristic, otherwise the payload would reference a casing the repo does not hold.
    @Test
    public void testExistingRepoLabelCasingWins() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket one = new Ticket();
        one.key = "GEOS-1";
        one.summary = "first";
        one.labels.add("SLD"); // export favours "SLD", but the repo already holds "sld"
        store.save(one);

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/labels"))
                .withQueryParam("page", equalTo("1"))
                .willReturn(aResponse().withStatus(200).withBody("[{\"name\":\"sld\"}]")));
        stubImport(base, "GEOS-1", 11, 42);

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        newImporter(github, store, work, base).importAll();

        wire.verify(
                postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues")).withRequestBody(containing("\"sld\"")));
    }

    /** Refresh writes the current conversion, with links resolved, over an issue and comment imported earlier. */
    @Test
    public void testRefresh() throws Exception {
        saveBrokenSpanTicket();
        stubIssue("GEOS-1: first", "old body", List.of(new IssueComment(501, "old comment")));

        refresher().refresh(List.of("GEOS-1"));

        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(containing("the `clip` parameter and `bbox`, see"))
                .withRequestBody(containing("(https://github.com/other/geotools/issues/7)")));
        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/comments/501"))
                .withRequestBody(containing("`a` b`c`")));
        assertTrue(new Ledger(work().relinkDoneLedger()).done("GEOS-1"));
    }

    /** A second refresh finds the text GitHub holds equal to the conversion and patches nothing. */
    @Test
    public void testRefreshUnchanged() throws Exception {
        saveBrokenSpanTicket();
        stubIssue("GEOS-1: first", "old body", List.of(new IssueComment(501, "old comment")));
        refresher().refresh(List.of("GEOS-1"));
        String body = patchedBody("/repos/o/r/issues/42");
        String comment = patchedBody("/repos/o/r/issues/comments/501");
        stubIssue("GEOS-1: first", body, List.of(new IssueComment(501, comment)));
        wire.resetRequests();

        refresher().refresh(List.of("GEOS-1"));

        wire.verify(0, patchRequestedFor(urlPathMatching("/repos/o/r/issues/.*")));
    }

    /** A migration ledger pointing at an issue of another ticket, e.g. in another repo, leaves that issue alone. */
    @Test
    public void testRefreshSkipsOtherIssue() throws Exception {
        saveBrokenSpanTicket();
        stubIssue("GEOS-9: other", "old body", List.of(new IssueComment(501, "old comment")));

        refresher().refresh(List.of("GEOS-1"));

        wire.verify(0, patchRequestedFor(urlPathMatching("/repos/o/r/issues/.*")));
    }

    /** A comment added on GitHub after the import makes refresh leave the issue alone. */
    @Test
    public void testRefreshSkipsExtraComments() throws Exception {
        saveBrokenSpanTicket();
        stubIssue(
                "GEOS-1: first",
                "old body",
                List.of(new IssueComment(501, "old comment"), new IssueComment(502, "added on GitHub")));

        refresher().refresh(List.of("GEOS-1"));

        wire.verify(0, patchRequestedFor(urlPathMatching("/repos/o/r/issues/.*")));
    }

    /** GEOS-1, migrated as issue 42, with a code span Jira joined and a link to GEOT-99, issue 7 in other/geotools. */
    private void saveBrokenSpanTicket() throws Exception {
        String base = base();
        Ticket t = new Ticket();
        t.key = "GEOS-1";
        t.summary = "first";
        t.description = "<p>the <tt>clip }}parameter and {{bbox</tt>, see <a href=\"" + base
                + "/browse/GEOT-99\">GEOT-99</a></p>";
        Ticket.Comment comment = new Ticket.Comment();
        comment.body = "<p><tt>a }}b{{c</tt></p>";
        t.comments.add(comment);
        new ExportStore(work()).save(t);
        new Ledger(work().migrationLedger()).record("GEOS-1", "42");
        wire.stubFor(get(urlPathEqualTo("/search/issues"))
                .withQueryParam("q", equalTo("repo:other/geotools in:title \"GEOT-99:\" type:issue"))
                .willReturn(
                        aResponse().withStatus(200).withBody("{\"items\":[{\"title\":\"GEOT-99: x\",\"number\":7}]}")));
        wire.stubFor(patch(urlPathMatching("/repos/o/r/issues/(42|comments/\\d+)"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));
    }

    /** Answers GET for issue 42 and its comments, which are paged until an empty page. */
    private void stubIssue(String title, String body, List<IssueComment> comments) throws Exception {
        List<Map<String, Object>> commentsJson = new ArrayList<>();
        for (IssueComment c : comments) commentsJson.add(Map.of("id", c.id(), "body", c.body()));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody(Json.MAPPER.writeValueAsString(Map.of("title", title, "body", body)))));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42/comments"))
                .withQueryParam("page", equalTo("1"))
                .willReturn(aResponse().withStatus(200).withBody(Json.MAPPER.writeValueAsString(commentsJson))));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42/comments"))
                .withQueryParam("page", equalTo("2"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
    }

    private String patchedBody(String path) throws Exception {
        List<LoggedRequest> patches = wire.findAll(patchRequestedFor(urlPathEqualTo(path)));
        assertEquals(1, patches.size());
        return Json.MAPPER
                .readTree(patches.get(0).getBodyAsString())
                .path("body")
                .asText();
    }

    private Importer refresher() {
        String base = base();
        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        GitHubClient geotools = new GitHubClient("tok", "other", "geotools", base, base);
        ProjectRegistry registry = new ProjectRegistry(Map.of("GEOT", geotools));
        return new Importer(github, new ExportStore(work()), work(), base, false, registry);
    }

    private String base() {
        return "http://localhost:" + wire.port();
    }

    private WorkDir work() {
        return new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
    }

    private void stubImport(String base, String key, int statusId, int issueId) {
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/import/issues"))
                .withRequestBody(containing(key + ":"))
                .willReturn(aResponse()
                        .withStatus(202)
                        .withBody("{\"url\":\"" + base + "/repos/o/r/import/issues/" + statusId + "\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/import/issues/" + statusId))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"status\":\"imported\",\"issue_url\":\"" + base + "/repos/o/r/issues/" + issueId
                                + "\"}")));
    }

    // Forces one ticket at a time: assertions here rely on the exact ascending submission order that concurrency
    // would make nondeterministic.
    private static Importer newImporter(GitHubClient github, ExportStore store, WorkDir work, String base) {
        Importer importer = new Importer(github, store, work, base);
        importer.concurrency = 1;
        return importer;
    }
}
