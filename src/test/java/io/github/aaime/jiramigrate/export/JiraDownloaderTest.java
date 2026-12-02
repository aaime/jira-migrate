/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlPathEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.junit.Assert.assertEquals;

import com.github.tomakehurst.wiremock.junit.WireMockRule;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class JiraDownloaderTest {

    @Rule
    public WireMockRule wire = new WireMockRule(0);

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    /** A retried download replaces the error page written by the first attempt, even when the file is shorter. */
    @Test
    public void testRetryReplacesErrorPage() throws Exception {
        wire.stubFor(get(urlPathEqualTo("/a"))
                .inScenario("retry")
                .whenScenarioStateIs(STARTED)
                .willReturn(aResponse()
                        .withStatus(429)
                        .withHeader("Retry-After", "0")
                        .withBody("Too many requests, please slow down"))
                .willSetStateTo("ready"));
        wire.stubFor(get(urlPathEqualTo("/a"))
                .inScenario("retry")
                .whenScenarioStateIs("ready")
                .willReturn(aResponse().withStatus(200).withBody("ok")));
        Path dest = tmp.getRoot().toPath().resolve("a.txt");

        new JiraDownloader(null, null).download("http://localhost:" + wire.port() + "/a", dest);

        assertEquals("ok", Files.readString(dest));
    }
}
