/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathMatching;
import static org.junit.Assert.assertEquals;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.export.JiraDownloader;
import io.github.aaime.jiramigrate.model.Ticket;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class AttachmentUploaderTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Test
    public void testUploadAndIdempotentRerun() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket t = new Ticket();
        t.key = "GEOS-1";
        Ticket.Attachment a = new Ticket.Attachment();
        a.id = "555";
        a.filename = "shot.png";
        a.sourceUrl = base + "/secure/attachment/555/shot.png";
        t.attachments.add(a);
        store.save(t);

        wire.stubFor(get(urlPathEqualTo("/secure/attachment/555/shot.png"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {1, 2, 3, 4})));
        wire.stubFor(get(urlPathMatching("/repos/o/r/releases/tags/.*"))
                .willReturn(aResponse().withStatus(404)));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases"))
                .willReturn(aResponse().withStatus(201).withBody("{\"id\":99}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/99/assets"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/99/assets"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"browser_download_url\":\"" + base + "/dl/GEOS-1-shot.png\"}")));

        GitHubClient github = new GitHubClient("tok", "o", "r", base, base);
        JiraDownloader downloader = new JiraDownloader(null, null);
        Ledger ledger = new Ledger(work.attachmentsLedger());
        AttachmentUploader up = new AttachmentUploader(github, downloader, store, work, ledger, "jira-attachments");

        up.uploadAll();
        assertEquals(base + "/dl/GEOS-1-shot.png", ledger.get("555"));

        // second run: ledger already has 555, so no further Jira download happens
        new AttachmentUploader(
                        github, downloader, store, work, new Ledger(work.attachmentsLedger()), "jira-attachments")
                .uploadAll();
        wire.verify(1, getRequestedFor(urlPathEqualTo("/secure/attachment/555/shot.png")));
    }

    // A prior run uploaded the asset fully but crashed before recording it (e.g. the ledger was reset): the
    // existence check finds the complete, matching asset and reuses it without re-uploading.
    @Test
    public void testReusesCompletedAssetAfterCrashBeforeRecord() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket t = new Ticket();
        t.key = "GEOS-1";
        Ticket.Attachment a = new Ticket.Attachment();
        a.id = "555";
        a.filename = "shot.png";
        a.sourceUrl = base + "/secure/attachment/555/shot.png";
        t.attachments.add(a);
        store.save(t);

        wire.stubFor(get(urlPathEqualTo("/secure/attachment/555/shot.png"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {1, 2, 3, 4})));
        wire.stubFor(get(urlPathMatching("/repos/o/r/releases/tags/.*"))
                .willReturn(aResponse().withStatus(404)));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases"))
                .willReturn(aResponse().withStatus(201).withBody("{\"id\":99}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/99/assets"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":1,\"name\":\"GEOS-1-shot.png\",\"state\":\"uploaded\",\"size\":4,"
                                + "\"browser_download_url\":\"" + base + "/dl/GEOS-1-shot.png\"}]")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/assets/1"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {1, 2, 3, 4})));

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
        wire.verify(0, deleteRequestedFor(urlPathMatching("/repos/o/r/releases/assets/.*")));
    }

    // A prior upload died mid-transfer, leaving a partial asset (state not uploaded, wrong size). The existence
    // check must not treat it as complete: it is deleted and re-uploaded, so the issue never links a truncated blob.
    @Test
    public void testReplacesPartialAssetLeftByInterruptedUpload() throws Exception {
        String base = "http://localhost:" + wire.port();
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        ExportStore store = new ExportStore(work);

        Ticket t = new Ticket();
        t.key = "GEOS-1";
        Ticket.Attachment a = new Ticket.Attachment();
        a.id = "555";
        a.filename = "shot.png";
        a.sourceUrl = base + "/secure/attachment/555/shot.png";
        t.attachments.add(a);
        store.save(t);

        wire.stubFor(get(urlPathEqualTo("/secure/attachment/555/shot.png"))
                .willReturn(aResponse().withStatus(200).withBody(new byte[] {1, 2, 3, 4})));
        wire.stubFor(get(urlPathMatching("/repos/o/r/releases/tags/.*"))
                .willReturn(aResponse().withStatus(404)));
        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases"))
                .willReturn(aResponse().withStatus(201).withBody("{\"id\":99}")));

        wire.stubFor(post(urlPathEqualTo("/repos/o/r/releases/99/assets"))
                .willReturn(aResponse()
                        .withStatus(201)
                        .withBody("{\"browser_download_url\":\"" + base + "/dl/GEOS-1-shot.png\"}")));
        wire.stubFor(get(urlPathEqualTo("/repos/o/r/releases/99/assets"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"id\":7,\"name\":\"GEOS-1-shot.png\",\"state\":\"starting\",\"size\":2}]")));
        wire.stubFor(delete(urlPathEqualTo("/repos/o/r/releases/assets/7"))
                .willReturn(aResponse().withStatus(204)));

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
        wire.verify(1, deleteRequestedFor(urlPathEqualTo("/repos/o/r/releases/assets/7")));
        wire.verify(1, postRequestedFor(urlPathEqualTo("/repos/o/r/releases/99/assets")));
    }

    // GitHub collapses a run of consecutive dots in an asset name down to one dot, both in what it stores and in
    // what it matches for the uniqueness check. Two disallowed characters back-to-back in the original filename (a
    // real case: GEOS-11204's "iShot ... .png") each get replaced with a dot, so without collapsing, the computed
    // name would drift from what GitHub actually stores and never match on a later lookup.
    @Test
    public void testSanitizeCollapsesConsecutiveDots() {
        assertEquals("a.b.png-6e346544", AttachmentUploader.sanitize("a  b.png"));
        assertEquals("a.b.png-31fbd55", AttachmentUploader.sanitize("a!!b.png"));
    }
}
