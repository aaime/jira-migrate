/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.github;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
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
 * it stopped. Asset names are prefixed with the ticket key, but two distinct attachments can still sanitize to the same
 * asset name (e.g. two tickets each carrying a screenshot literally named the same way); those are grouped up front and
 * uploaded one after another on the same thread, so no two threads ever race to create the same asset name. Distinct
 * names run in parallel on a small fixed thread pool, since they carry no ordering dependency on each other (unlike
 * {@code import}, which must run in ascending GEOS-id order for cross-reference resolution).
 */
public class AttachmentUploader {

    private static final int CONCURRENCY = 6;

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

    private record Pending(String ticketKey, Ticket.Attachment attachment, String assetName) {}

    public void uploadAll() throws IOException, InterruptedException {
        long releaseId = github.getOrCreateReleaseId(releaseTag);
        Map<String, List<Pending>> byAssetName = new LinkedHashMap<>();
        int skipped = 0;
        for (String key : store.keys()) {
            Ticket t = store.load(key);
            for (Ticket.Attachment a : t.attachments) {
                if (a.id == null || a.sourceUrl == null) continue;
                if (ledger.done(a.id)) {
                    skipped++;
                    continue;
                }
                String assetName = sanitize(key + "-" + a.filename);
                byAssetName.computeIfAbsent(assetName, k -> new ArrayList<>()).add(new Pending(key, a, assetName));
            }
        }

        AtomicInteger uploaded = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(CONCURRENCY);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (List<Pending> group : byAssetName.values()) {
                futures.add(pool.submit(() -> {
                    for (Pending p : group) {
                        uploadOne(releaseId, p.ticketKey(), p.attachment(), p.assetName());
                        int done = uploaded.incrementAndGet();
                        if (done % 50 == 0) System.out.println("uploaded " + done + " attachments");
                    }
                    return null;
                }));
            }
            awaitAll(futures);
        } finally {
            pool.shutdown();
        }

        System.out.println("attachments done: " + uploaded.get() + " uploaded, " + skipped + " skipped");
        System.out.println("downloaded attachments kept at " + work.attachmentsDir() + " for restart safety; "
                + "delete manually once the migration is final");
    }

    // Surfaces the first real failure with its original type, cancelling the rest so one broken attachment does not
    // let the whole pool run to completion silently swallowing sibling errors.
    private static void awaitAll(List<Future<Void>> futures) throws IOException, InterruptedException {
        try {
            for (Future<Void> f : futures) f.get();
        } catch (ExecutionException e) {
            futures.forEach(f -> f.cancel(true));
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof InterruptedException ie) throw ie;
            if (cause instanceof RuntimeException re) throw re;
            throw new IOException("Attachment upload failed", cause);
        }
    }

    private void uploadOne(long releaseId, String ticketKey, Ticket.Attachment a, String assetName)
            throws IOException, InterruptedException {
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
