/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.transform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.aaime.jiramigrate.model.Ticket;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.Test;

public class TransformerTest {

    private final Transformer transformer =
            new Transformer("https://jira.example", accountId -> null, new MarkupConverter(null, null, null));

    @Test
    public void testWebLinksAddedToBody() {
        Ticket t = new Ticket();
        t.key = "GEOS-1";
        t.summary = "s";
        Ticket.WebLink link = new Ticket.WebLink();
        link.title = "Mailing list thread";
        link.url = "https://example.org/thread";
        t.webLinks.add(link);

        String body = transformer.transform(t).issue.body;

        assertTrue(body.contains("[Mailing list thread](https://example.org/thread)"));
    }

    @Test
    public void testNoLinksSectionWhenEmpty() {
        Ticket t = new Ticket();
        t.key = "GEOS-1";
        t.summary = "s";

        String body = transformer.transform(t).issue.body;

        assertFalse(body.contains("**Links**"));
    }

    // GitHub's Issue Import API rejects a date-time missing seconds (e.g. "2023-08-23T12:26Z"), which is exactly
    // what OffsetDateTime.toString() produces when the seconds field is zero.
    @Test
    public void testCreatedAtAlwaysIncludesSeconds() {
        Ticket t = new Ticket();
        t.key = "GEOS-1";
        t.summary = "s";
        t.created = OffsetDateTime.parse("2023-08-23T12:26:00Z");

        String createdAt = transformer.transform(t).issue.createdAt;

        assertEquals("2023-08-23T12:26:00Z", createdAt);
    }

    // GitHub rejects label names with leading/trailing whitespace; JIRA fixVersion/component values often carry it.
    @Test
    public void testLabelsTrimmedAndBlanksDropped() {
        Ticket t = new Ticket();
        t.fixVersions.add("1.7.0 ");
        t.components.add(" wms ");
        t.labels.add("  ");

        assertEquals(List.of("component: wms", "fixVersion: 1.7.0"), Transformer.labels(t));
    }

    // JIRA values carry non-ASCII spaces (NBSP, zero-width, BOM) that String.trim leaves in, so GitHub rejects them.
    @Test
    public void testLabelsStripNonAsciiWhitespace() {
        Ticket t = new Ticket();
        t.fixVersions.add("1.7.0\u00A0"); // trailing NBSP
        t.components.add("\uFEFFwms\u200B"); // leading BOM, trailing zero-width space

        assertEquals(List.of("component: wms", "fixVersion: 1.7.0"), Transformer.labels(t));
    }
}
