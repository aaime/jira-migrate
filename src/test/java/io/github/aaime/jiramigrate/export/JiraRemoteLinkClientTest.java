/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import io.github.aaime.jiramigrate.model.Ticket.WebLink;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;

public class JiraRemoteLinkClientTest {

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Test
    public void testWebLinksParsed() throws Exception {
        wire.stubFor(get(urlPathEqualTo("/rest/api/2/issue/GEOS-1/remotelink"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("[{\"object\":{\"url\":\"https://example.org/a\",\"title\":\"A\"}},"
                                + "{\"object\":{\"url\":\"https://example.org/b\"}}]")));

        JiraRemoteLinkClient client = new JiraRemoteLinkClient("http://localhost:" + wire.port(), "e", "t");
        List<WebLink> links = client.fetch("GEOS-1");

        assertEquals(2, links.size());
        assertEquals("https://example.org/a", links.get(0).url);
        assertEquals("A", links.get(0).title);
        assertEquals("https://example.org/b", links.get(1).title); // no title: falls back to the url itself
    }

    @Test
    public void testNoWebLinksReturnsEmptyList() throws Exception {
        wire.stubFor(get(urlPathEqualTo("/rest/api/2/issue/GEOS-1/remotelink"))
                .willReturn(aResponse().withStatus(200).withBody("[]")));

        JiraRemoteLinkClient client = new JiraRemoteLinkClient("http://localhost:" + wire.port(), "e", "t");

        assertTrue(client.fetch("GEOS-1").isEmpty());
    }
}
