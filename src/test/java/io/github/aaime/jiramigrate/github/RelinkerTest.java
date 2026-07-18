/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.patch;
import static com.github.tomakehurst.wiremock.client.WireMock.patchRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import java.nio.file.Path;
import java.util.Map;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.model.Ticket;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RelinkerTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Test
    public void testResolvesCrossProjectReferenceAgainstExternalRepo() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket t = new Ticket();
        t.key = "GEOS-1";
        store.save(t);

        Ledger migrationLedger = new Ledger(work.migrationLedger());
        migrationLedger.record("GEOS-1", "42");
        Ledger relinkLedger = new Ledger(work.relinkLedger());
        relinkLedger.record("GEOS-1", "");
        Ledger relinkDoneLedger = new Ledger(work.relinkDoneLedger());

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{\"body\":\"see https://relink.invalid/GEOT-99\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42/comments"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(get(urlPathEqualTo("/search/issues"))
                .withQueryParam("q", equalTo("repo:other/geotools in:title \"GEOT-99:\" type:issue"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("{\"items\":[{\"title\":\"GEOT-99: fix\",\"number\":7}]}")));
        wire.stubFor(patch(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        GitHubClient external = new GitHubClient("tok", "other", "geotools", base, base);
        ProjectRegistry registry = new ProjectRegistry(Map.of("GEOT", external));

        new Relinker(github, store, migrationLedger, relinkLedger, relinkDoneLedger, registry, base).relinkAll();

        wire.verify(patchRequestedFor(urlPathEqualTo("/repos/o/r/issues/42"))
                .withRequestBody(com.github.tomakehurst.wiremock.client.WireMock.containing(
                        "https://github.com/other/geotools/issues/7")));
        assertTrue(relinkDoneLedger.done("GEOS-1"));
    }

    @Test
    public void testLeavesTicketPendingWhenExternalProjectNotYetImported() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket t = new Ticket();
        t.key = "GEOS-1";
        store.save(t);

        Ledger migrationLedger = new Ledger(work.migrationLedger());
        migrationLedger.record("GEOS-1", "42");
        Ledger relinkLedger = new Ledger(work.relinkLedger());
        relinkLedger.record("GEOS-1", "");
        Ledger relinkDoneLedger = new Ledger(work.relinkDoneLedger());

        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{\"body\":\"see https://relink.invalid/GEOT-99\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/issues/42/comments"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(get(urlPathEqualTo("/search/issues"))
                .willReturn(aResponse().withStatus(200).withBody("{\"items\":[]}")));
        wire.stubFor(patch(urlPathEqualTo("/repos/o/r/issues/42"))
                .willReturn(aResponse().withStatus(200).withBody("{}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        GitHubClient external = new GitHubClient("tok", "other", "geotools", base, base);
        ProjectRegistry registry = new ProjectRegistry(Map.of("GEOT", external));

        new Relinker(github, store, migrationLedger, relinkLedger, relinkDoneLedger, registry, base).relinkAll();

        assertFalse("still pending: GeoTools has not been imported yet", relinkDoneLedger.done("GEOS-1"));
    }
}
