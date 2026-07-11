/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.export;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;
import javax.xml.stream.XMLStreamException;
import io.github.aaime.jiramigrate.Urls;
import io.github.aaime.jiramigrate.model.Ticket;

/**
 * Fetches every issue matching a JQL query from Jira's legacy XML export view, one {@code tempMax}-sized page at a
 * time, so an export is not capped at whatever single-page limit the Jira instance enforces (Jira Cloud caps a single
 * XML view request at 1000 issues).
 *
 * <p>Each page is downloaded to a scratch file and parsed with {@link BulkXmlParser}, so no more than one page is held
 * in memory at a time. Paging stops the first time a page returns fewer than {@code pageSize} items.
 */
public class JiraExporter {

    // Jira Cloud caps a single XML view request at 1000; package-private so tests can shrink it.
    int pageSize = 1000;

    private final String jiraBaseUrl;
    private final JiraDownloader downloader;
    private final BulkXmlParser parser;

    public JiraExporter(String jiraBaseUrl, JiraDownloader downloader, BulkXmlParser parser) {
        this.jiraBaseUrl = Urls.stripTrailingSlash(jiraBaseUrl);
        this.downloader = downloader;
        this.parser = parser;
    }

    /** Fetches every page matching {@code jql}, invoking {@code sink} once per issue in ascending page order. */
    public void fetchAll(String jql, Consumer<Ticket> sink) throws IOException, InterruptedException {
        int start = 0;
        while (true) {
            int[] pageCount = {0};
            Path page = Files.createTempFile("jira-export-page-", ".xml");
            try {
                downloader.download(pageUrl(jql, start), page);
                parser.parse(page, t -> {
                    pageCount[0]++;
                    sink.accept(t);
                });
            } catch (XMLStreamException e) {
                throw new IOException("Cannot parse Jira export page at start=" + start, e);
            } finally {
                Files.deleteIfExists(page);
            }
            if (pageCount[0] < pageSize) return;
            start += pageSize;
        }
    }

    private String pageUrl(String jql, int start) {
        return jiraBaseUrl + "/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml?jqlQuery="
                + URLEncoder.encode(jql, StandardCharsets.UTF_8) + "&tempMax=" + pageSize + "&pager/start=" + start;
    }
}
