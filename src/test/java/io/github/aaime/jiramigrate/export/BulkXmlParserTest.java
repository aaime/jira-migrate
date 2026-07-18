/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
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

    // Real Jira XML view wraps comments/attachments/labels in a plural parent element, one level deeper than <item>'s
    // other direct children; a prior fix for customfield-collision safety broke exactly this nesting.
    @Test
    public void testWrappedCommentsAttachmentsAndLabelsParsed() throws Exception {
        String xml = "<rss version=\"0.92\"><channel><item>"
                + "<key>GEOS-1</key><summary>s</summary>"
                + "<labels><label>bug-scrub</label><label>needs-triage</label></labels>"
                + "<comments><comment id=\"1\" author=\"acc:1\" created=\"Thu, 2 Jul 2026 11:00:00 +0000\">"
                + "&lt;p&gt;hi&lt;/p&gt;</comment></comments>"
                + "<attachments><attachment id=\"555\" name=\"shot.png\" size=\"4\" author=\"acc:1\" "
                + "created=\"Wed, 1 Jul 2026 10:05:00 +0000\"/></attachments>"
                + "</item></channel></rss>";
        Path file = tmp.newFile("bulk.xml").toPath();
        Files.writeString(file, xml, StandardCharsets.UTF_8);

        List<Ticket> tickets = new ArrayList<>();
        new BulkXmlParser("https://jira.example", new HashMap<>()).parse(file, tickets::add);

        Ticket t = tickets.get(0);
        assertEquals(List.of("bug-scrub", "needs-triage"), t.labels);
        assertEquals(1, t.comments.size());
        assertEquals("acc:1", t.comments.get(0).author);
        assertEquals(1, t.attachments.size());
        assertEquals("555", t.attachments.get(0).id);
        assertEquals("shot.png", t.attachments.get(0).filename);
    }

    // A filename with a space is a real Jira XML case (GEOS-34090); the source URL must percent-encode it, or
    // java.net.URI.create later rejects the raw space as an illegal path character.
    @Test
    public void testAttachmentFilenameWithSpaceIsEncodedInSourceUrl() throws Exception {
        String xml = "<rss version=\"0.92\"><channel><item>"
                + "<key>GEOS-1</key><summary>s</summary>"
                + "<attachments><attachment id=\"34090\" name=\"filter chains2.jpg\" size=\"4\" author=\"acc:1\" "
                + "created=\"Wed, 1 Jul 2026 10:05:00 +0000\"/></attachments>"
                + "</item></channel></rss>";
        Path file = tmp.newFile("bulk.xml").toPath();
        Files.writeString(file, xml, StandardCharsets.UTF_8);

        List<Ticket> tickets = new ArrayList<>();
        new BulkXmlParser("https://jira.example", new HashMap<>()).parse(file, tickets::add);

        assertEquals(
                "https://jira.example/secure/attachment/34090/filter%20chains2.jpg",
                tickets.get(0).attachments.get(0).sourceUrl);
    }

    // A customfield can nest a child element that happens to share a tracked name (e.g. a <label> under
    // <customfieldvalues>); it must not be mistaken for a real top-level label.
    @Test
    public void testCustomFieldChildNotMistakenForTrackedElement() throws Exception {
        String xml = "<rss version=\"0.92\"><channel><item>"
                + "<key>GEOS-1</key><summary>s</summary>"
                + "<customfields><customfield id=\"customfield_1\">"
                + "<customfieldname>Triage</customfieldname>"
                + "<customfieldvalues><label>geojson</label></customfieldvalues>"
                + "</customfield></customfields>"
                + "</item></channel></rss>";
        Path file = tmp.newFile("bulk.xml").toPath();
        Files.writeString(file, xml, StandardCharsets.UTF_8);

        List<Ticket> tickets = new ArrayList<>();
        new BulkXmlParser("https://jira.example", new HashMap<>()).parse(file, tickets::add);

        assertEquals(List.of(), tickets.get(0).labels);
    }
}
