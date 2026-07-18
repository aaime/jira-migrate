/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static org.junit.Assert.assertThrows;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import java.io.IOException;
import org.junit.Rule;
import org.junit.Test;

public class JiraCommentClientTest {

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Test
    public void testPostsCommentBody() throws Exception {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(post(urlPathEqualTo("/rest/api/2/issue/GEOS-1/comment"))
                .willReturn(aResponse().withStatus(201).withBody("{}")));

        new JiraCommentClient(base, "e", "t").postComment("GEOS-1", "migrated: https://github.com/o/r/issues/42");

        wire.verify(postRequestedFor(urlPathEqualTo("/rest/api/2/issue/GEOS-1/comment"))
                .withRequestBody(containing("https://github.com/o/r/issues/42")));
    }

    @Test
    public void testFailureThrows() {
        String base = "http://localhost:" + wire.port();
        wire.stubFor(post(urlPathEqualTo("/rest/api/2/issue/GEOS-1/comment"))
                .willReturn(aResponse().withStatus(404)));

        assertThrows(IOException.class, () -> new JiraCommentClient(base, "e", "t").postComment("GEOS-1", "x"));
    }
}
