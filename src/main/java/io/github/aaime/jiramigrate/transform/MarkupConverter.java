/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.transform;

import com.vladsch.flexmark.html2md.converter.FlexmarkHtmlConverter;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.TextNode;

/**
 * Converts the escaped HTML that Jira stores in descriptions and comments into GitHub-flavoured Markdown, applying
 * three context rewrites the generic converter cannot: user mentions, inline attachment images, and cross-issue links.
 *
 * <p>Resolvers return {@code null} to mean "leave as-is": an unmapped user keeps its display name, an unresolved
 * attachment keeps the original Jira URL, and a not-yet-migrated GEOS reference keeps its browse link (still valid).
 */
public class MarkupConverter {

    // Inline attachment images point at /rest/api/<v>/attachment/content/<id>.
    private static final Pattern ATTACHMENT_CONTENT = Pattern.compile("/attachment/content/(\\d+)");
    // Cross-issue links are /browse/GEOS-1234 (also GEOT-, ignored by callers).
    private static final Pattern BROWSE_KEY = Pattern.compile("/browse/([A-Z]+-\\d+)");
    // Chrome Jira inlines next to real content: user avatars, issue-type/priority icons, emoticons.
    private static final Pattern CHROME_IMAGE = Pattern.compile("avatar|/icons/|/emoticons/");
    private static final Pattern TT_SPAN = Pattern.compile("<tt>(.*?)</tt>", Pattern.DOTALL);
    private static final Pattern JOINED_SPANS = Pattern.compile("\\}\\}.*\\{\\{", Pattern.DOTALL);
    private static final Pattern CLOSE_BRACES = Pattern.compile("(\\s*)\\}\\}");
    private static final Pattern OPEN_BRACES = Pattern.compile("\\{\\{(\\s*)");

    // Reusable and thread-safe once built; building it is the expensive part, so share one instance.
    private static final FlexmarkHtmlConverter CONVERTER =
            FlexmarkHtmlConverter.builder().build();

    private final UnaryOperator<String> mentionResolver;
    private final UnaryOperator<String> attachmentResolver;
    private final UnaryOperator<String> issueRefResolver;

    /**
     * @param mentionResolver accountid -> mention text (e.g. {@code @login}); null keeps the name
     * @param attachmentResolver attachment id -> hosted asset URL; null keeps the Jira URL
     * @param issueRefResolver issue key (GEOS-1234) -> target URL; null keeps the browse link
     */
    public MarkupConverter(
            UnaryOperator<String> mentionResolver,
            UnaryOperator<String> attachmentResolver,
            UnaryOperator<String> issueRefResolver) {
        this.mentionResolver = mentionResolver;
        this.attachmentResolver = attachmentResolver;
        this.issueRefResolver = issueRefResolver;
    }

    /** Converts Jira HTML to GitHub-flavoured Markdown; empty string for null or blank input. */
    public String toMarkdown(String html) {
        if (html == null || html.isBlank()) return "";
        Document doc = Jsoup.parseBodyFragment(splitBrokenCodeSpans(html));
        doc.select("tt").forEach(e -> e.tagName("code")); // Jira uses <tt> for inline code
        rewriteMentions(doc);
        rewriteImages(doc);
        rewriteIssueLinks(doc);
        String rewritten = doc.body().html();
        return CONVERTER.convert(rewritten).trim();
    }

    /**
     * Repairs the code spans Jira's old renderer joins. It sometimes ignores a closing "}}", for example one after a
     * space, so "{{a }}b {{c}}" becomes one {@code <tt>} holding "a }}b {{c". A span holding "}}" and then "{{" is
     * split at those braces, with the spaces next to them moved out of the code. Other spans keep their braces.
     */
    private static String splitBrokenCodeSpans(String html) {
        return TT_SPAN.matcher(html).replaceAll(m -> Matcher.quoteReplacement(splitCodeSpan(m.group(1))));
    }

    private static String splitCodeSpan(String code) {
        if (!JOINED_SPANS.matcher(code).find()) return "<tt>" + code + "</tt>";
        String opened = OPEN_BRACES.matcher(code).replaceAll("$1<tt>");
        return "<tt>" + CLOSE_BRACES.matcher(opened).replaceAll("</tt>$1") + "</tt>";
    }

    // Markdown special characters (Flexmark's escaping only covers text nodes it converts from HTML itself, not
    // text substituted here) that would otherwise corrupt the surrounding markup, e.g. a raw display name "A*B".
    private static final Pattern MARKDOWN_SPECIAL = Pattern.compile("([\\\\`*_{}\\[\\]()#+.!|<>~-])");

    private void rewriteMentions(Document doc) {
        for (Element a : doc.select("a[data-account-id]")) {
            String accountId = a.attr("data-account-id");
            String mention = mentionResolver.apply(accountId);
            String replacement = mention != null ? mention : escapeMarkdown(a.text());
            a.replaceWith(new TextNode(replacement));
        }
    }

    private static String escapeMarkdown(String text) {
        return MARKDOWN_SPECIAL.matcher(text).replaceAll("\\\\$1");
    }

    private void rewriteImages(Document doc) {
        for (Element img : doc.select("img[src]")) {
            String src = img.attr("src");
            Matcher m = ATTACHMENT_CONTENT.matcher(src);
            if (!m.find()) {
                if (CHROME_IMAGE.matcher(src).find()) img.remove();
                // else: not recognized chrome, leave the image as-is rather than dropping real content
                continue;
            }
            String url = attachmentResolver.apply(m.group(1));
            if (url != null) img.attr("src", url);
        }
    }

    private void rewriteIssueLinks(Document doc) {
        for (Element a : doc.select("a[href]")) {
            Matcher m = BROWSE_KEY.matcher(a.attr("href"));
            if (!m.find()) continue;
            String url = issueRefResolver.apply(m.group(1));
            if (url != null) a.attr("href", url);
        }
    }

    /** Every issue key (e.g. {@code GEOS-1234}) linked from {@code html}, so a caller can detect forward references. */
    public static Set<String> referencedKeys(String html) {
        Set<String> keys = new LinkedHashSet<>();
        if (html == null || html.isBlank()) return keys;
        for (Element a : Jsoup.parseBodyFragment(html).select("a[href]")) {
            Matcher m = BROWSE_KEY.matcher(a.attr("href"));
            if (m.find()) keys.add(m.group(1));
        }
        return keys;
    }
}
