/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.export;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import io.github.aaime.jiramigrate.model.Ticket;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class BulkXmlParserTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testSecurityLevelParsed() throws Exception {
        String xml = "<rss version=\"0.92\"><channel>"
                + "<item><key>GEOS-1</key><summary>restricted</summary>"
                + "<security id=\"10100\">Vulnerability</security></item>"
                + "<item><key>GEOS-2</key><summary>public</summary></item>"
                + "</channel></rss>";
        Path file = tmp.newFile("bulk.xml").toPath();
        Files.writeString(file, xml, StandardCharsets.UTF_8);

        List<Ticket> tickets = new ArrayList<>();
        new BulkXmlParser("https://jira.example", new HashMap<>()).parse(file, tickets::add);

        assertEquals("Vulnerability", tickets.get(0).securityLevel);
        assertNull(tickets.get(1).securityLevel);
    }
}
