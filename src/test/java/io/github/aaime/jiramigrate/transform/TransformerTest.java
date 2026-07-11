/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.transform;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import io.github.aaime.jiramigrate.model.Ticket;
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
}
