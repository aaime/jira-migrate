/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.transform;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import java.util.Set;
import java.util.function.UnaryOperator;
import org.junit.Test;

public class MarkupConverterTest {

    private final UnaryOperator<String> noop = MarkupConverterTest::none;

    private static String none(String s) {
        return null;
    }

    @Test
    public void testBasicFormatting() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        String md = c.toMarkdown("<p>hello <b>world</b> and <tt>code</tt></p>");
        assertEquals("hello **world** and `code`", md);
    }

    /** Jira joins "{{clip }}parameter ... {{bbox}}" into one code span, as in GEOS-12260. */
    @Test
    public void testBrokenCodeSpan() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        String md = c.toMarkdown("<p>a <tt>clip }}parameter, if the {{bbox</tt> is empty</p>");
        assertEquals("a `clip` parameter, if the `bbox` is empty", md);
    }

    /** The text between the joined spans can hold markup, as in GEOS-11562. */
    @Test
    public void testBrokenCodeSpanWithMarkup() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        String md = c.toMarkdown("<p><tt>Content-Type: }}<b>application/json</b>{{;charset=UTF-8</tt></p>");
        assertEquals("`Content-Type:` **application/json** `;charset=UTF-8`", md);
    }

    /** Braces in code that was not joined by Jira stay as they are. */
    @Test
    public void testCodeSpanKeepsBraces() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        String md = c.toMarkdown("<p><tt>{{name}}</tt> and <tt>{\"a\":{\"b\":1}}</tt></p>");
        assertEquals("`{{name}}` and `{\"a\":{\"b\":1}}`", md);
    }

    @Test
    public void testMentionResolvedToLogin() {
        UnaryOperator<String> mentions = Map.of("acc:1", "@octocat")::get;
        MarkupConverter c = new MarkupConverter(mentions, noop, noop);
        String md = c.toMarkdown("<p>ping <a class=\"user-hover\" data-account-id=\"acc:1\">Jane Doe</a></p>");
        assertThat(md, containsString("@octocat"));
        assertThat(md, not(containsString("Jane Doe")));
    }

    @Test
    public void testUnmappedMentionKeepsName() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        String md = c.toMarkdown("<p><a class=\"user-hover\" data-account-id=\"acc:9\">Jane Doe</a></p>");
        assertThat(md, containsString("Jane Doe"));
        assertThat(md, not(containsString("acc:9")));
    }

    @Test
    public void testAttachmentImageRewritten() {
        UnaryOperator<String> att = Map.of("34094", "https://assets/GEOS-1-x.png")::get;
        MarkupConverter c = new MarkupConverter(noop, att, noop);
        String md = c.toMarkdown("<p><img src=\"https://jira/rest/api/3/attachment/content/34094\" alt=\"x\"/></p>");
        assertThat(md, containsString("https://assets/GEOS-1-x.png"));
    }

    @Test
    public void testAvatarIconDropped() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        String md = c.toMarkdown("<p>text<img class=\"icon\" src=\"https://jira/universal_avatar/1\"/></p>");
        assertThat(md, not(containsString("universal_avatar")));
        assertThat(md, containsString("text"));
    }

    @Test
    public void testIssueLinkRewritten() {
        UnaryOperator<String> refs = Map.of("GEOS-100", "https://github.com/x/y/issues/42")::get;
        MarkupConverter c = new MarkupConverter(noop, noop, refs);
        String md = c.toMarkdown("<p>see <a href=\"https://jira/browse/GEOS-100\">GEOS-100</a></p>");
        assertThat(md, containsString("https://github.com/x/y/issues/42"));
    }

    @Test
    public void testUnknownIssueLinkKeptAsBrowseUrl() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        String md = c.toMarkdown("<p>see <a href=\"https://jira/browse/GEOS-100\">GEOS-100</a></p>");
        assertThat(md, containsString("https://jira/browse/GEOS-100"));
    }

    @Test
    public void testBlankIsEmpty() {
        MarkupConverter c = new MarkupConverter(noop, noop, noop);
        assertEquals("", c.toMarkdown(null));
        assertEquals("", c.toMarkdown("   "));
    }

    @Test
    public void testReferencedKeysExtractsBrowseLinksOnly() {
        String html = "<p>see <a href=\"https://jira/browse/GEOS-100\">a</a> and "
                + "<a href=\"https://jira/browse/GEOT-5\">b</a> and <a href=\"https://other\">c</a></p>";
        assertEquals(Set.of("GEOS-100", "GEOT-5"), MarkupConverter.referencedKeys(html));
    }

    @Test
    public void testReferencedKeysOnBlankIsEmpty() {
        assertTrue(MarkupConverter.referencedKeys(null).isEmpty());
        assertTrue(MarkupConverter.referencedKeys("  ").isEmpty());
    }
}
