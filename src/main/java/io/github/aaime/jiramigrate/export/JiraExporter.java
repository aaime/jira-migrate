/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import javax.xml.stream.XMLStreamException;
import io.github.aaime.jiramigrate.Ledger;
import io.github.aaime.jiramigrate.Urls;
import io.github.aaime.jiramigrate.model.Ticket;

/**
 * Fetches every issue matching a JQL query from Jira's legacy XML export view, one {@code tempMax}-sized page at a
 * time, so an export is not capped at whatever single-page limit the Jira instance enforces (Jira Cloud caps a single
 * XML view request at 1000 issues).
 *
 * <p>Each page is downloaded to a scratch file and parsed with {@link BulkXmlParser}, so no more than one page is held
 * in memory at a time. Paging stops the first time a page returns fewer than {@code pageSize} items.
 *
 * <p>Paging is <b>keyset</b> when {@link #keyPrefix} is set (the {@code --project} path): each request asks for
 * {@code key > <prefix>-<lastId> ORDER BY key ASC} at {@code pager/start=0}, moving a cursor over the issue key rather
 * than using an offset. Jira Cloud's legacy XML view cannot page past its ~1000-issue window with {@code pager/start}
 * (a deep offset just 500s), so offsets cannot reach a large project at all; a moving key window can. With no prefix
 * the query is taken verbatim and paged by {@code pager/start} offset, kept for a caller-supplied {@code --jql} whose
 * ordering we do not control (and thus limited to that first ~1000-issue window).
 *
 * <p>When a {@link Ledger} is set on {@link #progress}, the cursor (last key id in keyset mode, next offset otherwise)
 * is recorded after each page is fully processed, so a crashed export resumes there instead of re-fetching everything
 * (a crash mid-page redoes at most that one page, since its cursor was not yet committed).
 */
public class JiraExporter {

    // Jira Cloud caps a single XML view request at 1000; kept well below so a resume point is committed every page and
    // an interrupted run redoes at most this many tickets. Package-private so tests can shrink it.
    int pageSize = 100;

    /** Issue key prefix (e.g. "GEOT") enabling keyset paging; null falls back to pager/start offset paging. */
    public String keyPrefix;

    /** Optional resume ledger (jql -> cursor); null disables resume (e.g. tests, bulk-xml-file mode). */
    public Ledger progress;

    // Cooldown before re-attempting a ticket's web links after the per-request retries are exhausted; package-private
    // so tests can shrink it. Web links must not be lost, so we keep retrying rather than skip.
    long webLinkCooldownMillis = 60_000;

    private final String jiraBaseUrl;
    private final JiraDownloader downloader;
    private final BulkXmlParser parser;
    private final JiraRemoteLinkClient remoteLinkClient; // null: web links are not fetched (e.g. bulk-xml-file mode)

    /** Builds an exporter that does not fetch web links. */
    public JiraExporter(String jiraBaseUrl, JiraDownloader downloader, BulkXmlParser parser) {
        this(jiraBaseUrl, downloader, parser, null);
    }

    /** Builds an exporter; a null {@code remoteLinkClient} disables web link fetching. */
    public JiraExporter(
            String jiraBaseUrl,
            JiraDownloader downloader,
            BulkXmlParser parser,
            JiraRemoteLinkClient remoteLinkClient) {
        this.jiraBaseUrl = Urls.stripTrailingSlash(jiraBaseUrl);
        this.downloader = downloader;
        this.parser = parser;
        this.remoteLinkClient = remoteLinkClient;
    }

    /** Fetches every page matching {@code jql}, invoking {@code sink} once per issue in ascending page order. */
    public void fetchAll(String jql, Consumer<Ticket> sink) throws IOException, InterruptedException {
        long cursor = progress != null && progress.get(jql) != null ? Long.parseLong(progress.get(jql)) : 0;
        String links = remoteLinkClient != null ? " (with web links, paced)" : "";
        while (true) {
            int[] pageCount = {0};
            long[] maxId = {cursor};
            Path page = Files.createTempFile("jira-export-page-", ".xml");
            System.out.println("fetching tickets " + describeCursor(cursor) + links + " ...");
            try {
                downloader.download(pageUrl(jql, cursor), page);
                parser.parse(page, t -> {
                    pageCount[0]++;
                    if (keyPrefix != null) maxId[0] = Math.max(maxId[0], numericId(t.key));
                    if (remoteLinkClient != null) fetchWebLinks(t);
                    sink.accept(t);
                });
            } catch (XMLStreamException e) {
                throw new IOException("Cannot parse Jira export page at cursor=" + cursor, e);
            } catch (RemoteLinkFetchException e) {
                if (e.getCause() instanceof InterruptedException ie) throw ie;
                throw (IOException) e.getCause();
            } finally {
                Files.deleteIfExists(page);
            }
            // Keyset must strictly advance or the moving-window filter would refetch the same page forever.
            if (keyPrefix != null && pageCount[0] > 0 && maxId[0] <= cursor) {
                throw new IOException("Keyset paging did not advance past " + keyPrefix + "-" + cursor);
            }
            cursor = keyPrefix != null ? maxId[0] : cursor + pageSize;
            // Committed only after the whole page was sinked, so a mid-page crash re-fetches this page, never skips it.
            if (progress != null) progress.record(jql, Long.toString(cursor));
            if (pageCount[0] < pageSize) return;
        }
    }

    private String describeCursor(long cursor) {
        if (keyPrefix == null) return (cursor + 1) + "-" + (cursor + pageSize);
        return cursor > 0 ? "after " + keyPrefix + "-" + cursor : "from the start";
    }

    private static int numericId(String key) {
        return Integer.parseInt(key.substring(key.lastIndexOf('-') + 1));
    }

    /**
     * Fetches a ticket's web links, retrying indefinitely across a cooldown so a transient throttle never drops them.
     *
     * <p>Web links must not be lost to a transient throttle, so a ticket whose per-request retries are exhausted is not
     * skipped: we sleep a cooldown (letting Jira's rate-limit window clear) and try it again, indefinitely. A run can
     * still be interrupted safely - the resume ledger picks up the current page next time.
     *
     * <p>Consumer&lt;Ticket&gt; cannot declare checked exceptions, so an InterruptedException is carried out of the
     * parser.parse lambda via RemoteLinkFetchException for fetchAll to rethrow.
     */
    private void fetchWebLinks(Ticket t) {
        for (long attempt = 1; ; attempt++) {
            try {
                t.webLinks = remoteLinkClient.fetch(t.key);
                return;
            } catch (IOException e) {
                System.err.println("web links for " + t.key + " failed (attempt " + attempt + "), retrying in "
                        + webLinkCooldownMillis / 1000 + "s: " + e.getMessage());
                sleep(webLinkCooldownMillis);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RemoteLinkFetchException(e);
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RemoteLinkFetchException(e);
        }
    }

    private static final class RemoteLinkFetchException extends RuntimeException {
        RemoteLinkFetchException(Exception cause) {
            super(cause);
        }
    }

    private String pageUrl(String jql, long cursor) {
        if (keyPrefix == null) {
            return url(jql, cursor);
        }
        // cursor > 0 is always an issue key we already received, so it exists and the JQL is valid; "key > <PREFIX>-0"
        // would be rejected (400) because issue keys start at 1, so the first page carries no key clause.
        String bound = cursor > 0 ? " AND key > " + keyPrefix + "-" + cursor : "";
        return url(jql + bound + " ORDER BY key ASC", 0);
    }

    private String url(String query, long start) {
        return jiraBaseUrl + "/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml?jqlQuery="
                + URLEncoder.encode(query, StandardCharsets.UTF_8) + "&tempMax=" + pageSize + "&pager/start=" + start;
    }
}
