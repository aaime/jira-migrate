/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.github;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.export.ExportStore;
import io.github.aaime.jiramigrate.export.JiraDownloader;
import io.github.aaime.jiramigrate.model.Ticket;

/**
 * Downloads every ticket attachment and re-hosts it as an asset of one archive release, recording attachment-id ->
 * download URL in the attachments ledger.
 *
 * <p>Both steps are idempotent through the ledger: an id already present is skipped, so a restart resumes exactly where
 * it stopped. Asset names are prefixed with the ticket key to avoid collisions across tickets that reuse a common
 * filename such as {@code image.png}.
 */
public class AttachmentUploader {

    private final GitHubClient github;
    private final JiraDownloader downloader;
    private final ExportStore store;
    private final WorkDir work;
    private final Ledger ledger;
    private final String releaseTag;

    public AttachmentUploader(
            GitHubClient github,
            JiraDownloader downloader,
            ExportStore store,
            WorkDir work,
            Ledger ledger,
            String releaseTag) {
        this.github = github;
        this.downloader = downloader;
        this.store = store;
        this.work = work;
        this.ledger = ledger;
        this.releaseTag = releaseTag;
    }

    public void uploadAll() throws IOException, InterruptedException {
        long releaseId = github.getOrCreateReleaseId(releaseTag);
        int uploaded = 0;
        int skipped = 0;
        for (String key : store.keys()) {
            Ticket t = store.load(key);
            for (Ticket.Attachment a : t.attachments) {
                if (a.id == null || a.sourceUrl == null) continue;
                if (ledger.done(a.id)) {
                    skipped++;
                    continue;
                }
                uploadOne(releaseId, key, a);
                if (++uploaded % 50 == 0) System.out.println("uploaded " + uploaded + " attachments");
            }
        }
        System.out.println("attachments done: " + uploaded + " uploaded, " + skipped + " skipped");
        System.out.println("downloaded attachments kept at " + work.attachmentsDir() + " for restart safety; "
                + "delete manually once the migration is final");
    }

    private void uploadOne(long releaseId, String ticketKey, Ticket.Attachment a)
            throws IOException, InterruptedException {
        String assetName = sanitize(ticketKey + "-" + a.filename);
        Path local = work.attachment(ticketKey, assetName);
        downloader.download(a.sourceUrl, local);
        String contentType = probe(local);
        String url = github.uploadReleaseAsset(releaseId, assetName, local, contentType);
        ledger.record(a.id, url);
    }

    private static String probe(Path file) throws IOException {
        String type = Files.probeContentType(file);
        return type != null ? type : "application/octet-stream";
    }

    // GitHub rewrites characters outside a small set in asset names, and also collapses runs of consecutive dots
    // (observed: a name containing ".." is stored and matched for uniqueness as a single "."). Both passes below
    // mirror that so the recorded name matches what the API actually stores and matches on lookup. Two names
    // differing only in disallowed characters (e.g. "a!b.png" and "a?b.png") would otherwise sanitize to the same
    // string, so a CRC32 of the original is appended whenever a character was actually replaced or collapsed.
    static String sanitize(String name) {
        String cleaned = name.replaceAll("[^A-Za-z0-9._-]", ".").replaceAll("\\.{2,}", ".");
        if (cleaned.equals(name)) return cleaned;
        CRC32 crc = new CRC32();
        crc.update(name.getBytes(StandardCharsets.UTF_8));
        return cleaned + "-" + Long.toHexString(crc.getValue());
    }
}
