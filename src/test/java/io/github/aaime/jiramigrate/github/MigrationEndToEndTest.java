/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.hasItems;
import static org.hamcrest.CoreMatchers.startsWith;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.junit.WireMockRule;
import com.github.tomakehurst.wiremock.verification.LoggedRequest;
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.BulkXmlParser;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.export.JiraDownloader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Full-pipeline test: export a real Jira XML fixture to disk, seed the user map, upload attachments and import, all
 * driving the production classes against a WireMock GitHub. Asserts the payloads GitHub actually received, so it covers
 * parsing, HTML-to-Markdown with the three context rewrites, closed-state mapping, label creation, ledger idempotency
 * and ascending-order cross-reference relinking in one pass.
 */
public class MigrationEndToEndTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Test
    public void testExportThenUploadThenImport() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));

        stubGitHub(base);

        // export: real StAX parser -> on-disk ticket store
        ExportStore store = new ExportStore(work);
        Map<String, String> accounts = new HashMap<>();
        Path fixture = Path.of(getClass().getResource("/bulk-sample.xml").toURI());
        new BulkXmlParser(base, accounts).parse(fixture, store::save);
        store.saveAccounts(accounts);

        assertEquals(List.of("GEOS-1", "GEOS-2"), store.keys());
        assertThat(store.loadAccounts().keySet(), hasItems("acc:1", "acc:2"));

        // one confirmed mapping (acc:1 -> @janedoe); acc:2 stays unmapped and must render as the plain name
        Files.writeString(
                work.usersFile(),
                "- accountId: \"acc:1\"\n"
                        + "  displayName: \"Jane Doe\"\n"
                        + "  githubLogin: janedoe\n"
                        + "  confirmed: true\n");

        // upload-attachments: downloads the blob from Jira (WireMock) and re-hosts it as a release asset
        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        new AttachmentUploader(
                        github,
                        new JiraDownloader(null, null),
                        store,
                        work,
                        new Ledger(work.attachmentsLedger()),
                        "jira-attachments")
                .uploadAll();
        assertEquals(base + "/dl/GEOS-1-shot.png", new Ledger(work.attachmentsLedger()).get("555"));

        // relink pass: GEOS-2 links a migrated ticket, so it is checked, and needs no change
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/43"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"body\":\"see [GEOS-1](https://github.com/o/r/issues/42)\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/43/comments"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        // import: milestones/labels up front, then each issue in ascending GEOS-id order
        newImporter(github, store, work, base).importAll();

        Ledger migration = new Ledger(work.migrationLedger());
        assertEquals("42", migration.get("GEOS-1"));
        assertEquals("43", migration.get("GEOS-2"));

        List<LoggedRequest> imports = wire.findAll(postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues")));

        // GEOS-1: closed with a resolution date, labelled (including its fixVersion as a plain label, since GitHub
        // allows only one milestone per issue but a GEOS fix routinely backports to several branches at once),
        // inline image rewritten to the asset URL
        JsonNode one = payloadTitled(imports, "GEOS-1:");
        assertEquals("GEOS-1: First ticket", one.at("/issue/title").asText());
        assertTrue(one.at("/issue/closed").asBoolean());
        assertThat(one.at("/issue/closed_at").asText(), startsWith("2026-07-02"));
        List<String> labels = new ArrayList<>();
        one.at("/issue/labels").forEach(l -> labels.add(l.asText()));
        assertThat(labels, hasItems("type: Bug", "priority: High", "component: WMS", "fixVersion: 2.28.0"));
        assertThat(one.at("/issue/body").asText(), containsString(base + "/dl/GEOS-1-shot.png"));
        assertThat(one.at("/comments/0/body").asText(), containsString("Fixed in trunk"));

        // GEOS-2: cross-reference relinked to the migrated GEOS-1 issue, confirmed user becomes an @mention,
        // the unmapped reporter renders as the plain display name
        String body2 = payloadTitled(imports, "GEOS-2:").at("/issue/body").asText();
        assertThat(body2, containsString("github.com/o/r/issues/42"));
        assertThat(body2, containsString("@janedoe"));
        assertThat(body2, containsString("Bob Smith"));

        // relink checked GEOS-2, whose link was already resolved at import, and left it unchanged
        wire.verify(getRequestedFor(urlPathEqualTo("/repos/o/r/issues/43")));
        wire.verify(0, patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/43")));

        // rerun is idempotent: both already in the ledger, no further imports submitted
        newImporter(github, store, work, base).importAll();
        wire.verify(2, postRequestedFor(urlPathEqualTo("/repos/o/r/import/issues")));
    }

    // Forces one ticket at a time: assertions here rely on the exact ascending submission order that concurrency
    // would make nondeterministic.
    private static Importer newImporter(GitHubClient github, ExportStore store, WorkDir work, String base) {
        Importer importer = new Importer(github, store, work, base);
        importer.concurrency = 1;
        return importer;
    }

    private static JsonNode payloadTitled(List<LoggedRequest> imports, String titlePrefix) throws Exception {
        for (LoggedRequest r : imports) {
            JsonNode payload = Json.MAPPER.readTree(r.getBodyAsString());
            if (payload.at("/issue/title").asText().startsWith(titlePrefix)) return payload;
        }
        throw new AssertionError("no import payload titled " + titlePrefix);
    }

    private void stubGitHub(String base) {
        wire.stubFor(get(urlPathMatching("/repos/o/r/releases/tags/.*"))
                .willReturn(aResponse().withStatus(404)));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases"))
                .willReturn(aResponse().withStatus(201).withBody("{\"id\":99}")));
        wire.stubFor(get(urlPathEqualTo("/secure/attachment/555/shot.png"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {1, 2, 3, 4})));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/99/assets"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/99/assets"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"browser_download_url\":\"" + base + "/dl/GEOS-1-shot.png\"}")));

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/labels"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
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
    }
}
