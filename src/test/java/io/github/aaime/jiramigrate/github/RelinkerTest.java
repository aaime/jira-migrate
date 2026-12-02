/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.model.Ticket;
import java.nio.file.Path;
import java.util.Map;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RelinkerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    private String base;
    private ExportStore store;
    private Ledger migrationLedger;
    private Ledger relinkDoneLedger;

    @Before
    public void setUp() {
        base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        store = new ExportStore(work);
        migrationLedger = new Ledger(work.migrationLedger());
        relinkDoneLedger = new Ledger(work.relinkDoneLedger());
        wire.stubFor(patch(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));
    }

    @Test
    public void testResolvesCrossProjectReferenceAgainstExternalRepo() throws Exception {
        saveMigrated("GEOS-1", 42, link("GEOT-99"));
        stubIssue("see https://relink.invalid/GEOT-99", "[]");
        stubExternalSearch("GEOT-99", "{\"items\":[{\"title\":\"GEOT-99: fix\",\"number\":7}]}");

        relinker().relinkAll();

        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(equalToJson("{\"body\":\"see https://github.com/other/geotools/issues/7\"}")));
        assertTrue(relinkDoneLedger.done("GEOS-1"));
    }

    @Test
    public void testLeavesTicketPendingWhenExternalProjectNotYetImported() throws Exception {
        saveMigrated("GEOS-1", 42, link("GEOT-99"));
        stubIssue("see https://relink.invalid/GEOT-99", "[]");
        stubExternalSearch("GEOT-99", "{\"items\":[]}");

        relinker().relinkAll();

        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(equalToJson("{\"body\":\"see " + base + "/browse/GEOT-99\"}")));
        assertFalse("still pending: GeoTools has not been imported yet", relinkDoneLedger.done("GEOS-1"));
    }

    /**
     * A Jira link left by an earlier run, when the other project was not imported yet, resolves once that project
     * exists. The "Migrated from" footer links the ticket itself on Jira and stays.
     */
    @Test
    public void testJiraLinkFromEarlierRun() throws Exception {
        saveMigrated("GEOS-1", 42, link("GEOT-99"));
        String footer = "Migrated from [GEOS-1](" + base + "/browse/GEOS-1)";
        stubIssue("see [GEOT-99](" + base + "/browse/GEOT-99)\\n" + footer, "[]");
        stubExternalSearch("GEOT-99", "{\"items\":[{\"title\":\"GEOT-99: fix\",\"number\":7}]}");

        relinker().relinkAll();

        String expected = "see [GEOT-99](https://github.com/other/geotools/issues/7)\\n" + footer;
        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(equalToJson("{\"body\":\"" + expected + "\"}")));
        assertTrue(relinkDoneLedger.done("GEOS-1"));
    }

    /**
     * A ticket that links itself renders a placeholder, since it is not imported yet while it is transformed. The
     * relink pass still visits it, though its only link target is imported by then.
     */
    @Test
    public void testSelfReference() throws Exception {
        Ticket t = ticket("GEOS-1", "");
        Ticket.Comment c = new Ticket.Comment();
        c.body = link("GEOS-1");
        t.comments.add(c);
        store.save(t);
        migrationLedger.record("GEOS-1", "42");
        stubIssue("no links", "[{\"id\":501,\"body\":\"same as https://relink.invalid/GEOS-1\"}]");
        wire.stubFor(patch(urlPathEqualTo("/repos/o/r/issues/comments/501"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        relinker().relinkAll();

        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/comments/501"))
                .withRequestBody(equalToJson("{\"body\":\"same as https://github.com/o/r/issues/42\"}")));
        wire.verify(0, patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42")));
        assertTrue(relinkDoneLedger.done("GEOS-1"));
    }

    /** A Jira link to a project that is not migrated stays, and does not keep the ticket pending. */
    @Test
    public void testKeepsLinkToOtherProject() throws Exception {
        saveMigrated("GEOS-1", 42, link("GEOS-2"));
        migrationLedger.record("GEOS-2", "43");
        store.save(ticket("GEOS-2", ""));
        String other = "[OTHER-5](" + base + "/browse/OTHER-5)";
        stubIssue("see https://relink.invalid/GEOS-2 and " + other, "[]");

        relinker().relinkAll();

        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(equalToJson("{\"body\":\"see https://github.com/o/r/issues/43 and " + other + "\"}")));
        assertTrue(relinkDoneLedger.done("GEOS-1"));
    }

    /** A ticket that links nothing migrated is never fetched from GitHub. */
    @Test
    public void testSkipsTicketWithoutLinks() throws Exception {
        saveMigrated("GEOS-1", 42, "<p>see <a href=\"" + base + "/browse/OTHER-5\">OTHER-5</a></p>");

        relinker().relinkAll();

        wire.verify(0, getRequestedFor(urlPathEqualTo("/repos/o/r/issues/42")));
        assertFalse(relinkDoneLedger.done("GEOS-1"));
    }

    private String link(String key) {
        return "<p>see <a href=\"" + base + "/browse/" + key + "\">" + key + "</a></p>";
    }

    private static Ticket ticket(String key, String description) {
        Ticket t = new Ticket();
        t.key = key;
        t.description = description;
        return t;
    }

    private void saveMigrated(String key, int number, String description) throws Exception {
        store.save(ticket(key, description));
        migrationLedger.record(key, String.valueOf(number));
    }

    private void stubIssue(String body, String commentsJson) {
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{\"body\":\"" + body + "\"}")));
        // comments are paged until an empty page
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42/comments"))
                .withQueryParam("page", equalTo("1"))
                .willReturn(aResponse().withStatus(200).withBody(commentsJson)));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42/comments"))
                .withQueryParam("page", equalTo("2"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
    }

    private void stubExternalSearch(String key, String responseJson) {
        wire.stubFor(get(urlPathEqualTo("/search/issues"))
                .withQueryParam("q", equalTo("repo:other/geotools in:title \"" + key + ":\" type:issue"))
                .willReturn(aResponse().withStatus(200).withBody(responseJson)));
    }

    private Relinker relinker() {
        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        GitHubClient external = new GitHubClient("tok", "other", "geotools", base, base);
        ProjectRegistry registry = new ProjectRegistry(Map.of("GEOT", external));
        return new Relinker(github, store, migrationLedger, relinkDoneLedger, registry, base);
    }
}
