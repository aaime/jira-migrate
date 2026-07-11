/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.export;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.Assert.assertEquals;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import io.github.aaime.jiramigrate.model.Ticket;
import org.junit.Rule;
import org.junit.Test;

public class JiraExporterTest {

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    private static String page(String... keys) {
        StringBuilder items = new StringBuilder();
        for (String key : keys) {
            items.append("<item><key>").append(key).append("</key><summary>s</summary></item>");
        }
        return "<rss version=\"0.92\"><channel>" + items + "</channel></rss>";
    }

    @Test
    public void testPagesUntilShortPage() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                .withQueryParam("pager/start", equalTo("0"))
                .willReturn(aResponse().withStatus(200).withBody(page("GEOS-1", "GEOS-2"))));
        wire.stubFor(get(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                .withQueryParam("pager/start", equalTo("2"))
                .willReturn(aResponse().withStatus(200).withBody(page("GEOS-3"))));

        BulkXmlParser parser = new BulkXmlParser(base, new HashMap<>());
        JiraExporter exporter = new JiraExporter(base, new JiraDownloader(null, null), parser);
        exporter.pageSize = 2;

        List<String> keys = new ArrayList<>();
        exporter.fetchAll("project = GEOS ORDER BY key ASC", (Ticket t) -> keys.add(t.key));

        assertEquals(List.of("GEOS-1", "GEOS-2", "GEOS-3"), keys);
        wire.verify(
                1,
                getRequestedFor(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                        .withQueryParam("pager/start", equalTo("0"))
                        .withQueryParam("jqlQuery", equalTo("project = GEOS ORDER BY key ASC")));
        wire.verify(
                1,
                getRequestedFor(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                        .withQueryParam("pager/start", equalTo("2")));
    }

    @Test
    public void testStopsImmediatelyOnFullFirstPageFollowedByEmptyPage() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                .withQueryParam("pager/start", equalTo("0"))
                .willReturn(aResponse().withStatus(200).withBody(page("GEOS-1", "GEOS-2"))));
        wire.stubFor(get(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                .withQueryParam("pager/start", equalTo("2"))
                .willReturn(aResponse().withStatus(200).withBody(page())));

        BulkXmlParser parser = new BulkXmlParser(base, new HashMap<>());
        JiraExporter exporter = new JiraExporter(base, new JiraDownloader(null, null), parser);
        exporter.pageSize = 2;

        List<String> keys = new ArrayList<>();
        exporter.fetchAll("project = GEOS ORDER BY key ASC", (Ticket t) -> keys.add(t.key));

        assertEquals(List.of("GEOS-1", "GEOS-2"), keys);
    }

    @Test
    public void testWebLinksFetchedWhenRemoteLinkClientProvided() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(get(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                .withQueryParam("pager/start", equalTo("0"))
                .willReturn(aResponse().withStatus(200).withBody(page("GEOS-1"))));
        wire.stubFor(get(urlPathEqualTo("/sr/jira.issueviews:searchrequest-xml/temp/SearchRequest.xml"))
                .withQueryParam("pager/start", equalTo("1"))
                .willReturn(aResponse().withStatus(200).withBody(page())));
        wire.stubFor(get(urlPathEqualTo("/rest/api/2/issue/GEOS-1/remotelink"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"object\":{\"url\":\"https://example.org/x\",\"title\":\"External\"}}]")));

        BulkXmlParser parser = new BulkXmlParser(base, new HashMap<>());
        JiraExporter exporter = new JiraExporter(
                base, new JiraDownloader(null, null), parser, new JiraRemoteLinkClient(base, "e", "t"));
        exporter.pageSize = 1;

        List<Ticket> tickets = new ArrayList<>();
        exporter.fetchAll("project = GEOS ORDER BY key ASC", tickets::add);

        assertEquals(1, tickets.get(0).webLinks.size());
        assertEquals("https://example.org/x", tickets.get(0).webLinks.get(0).url);
        assertEquals("External", tickets.get(0).webLinks.get(0).title);
    }
}
