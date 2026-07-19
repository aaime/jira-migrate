/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.transform;

import io.github.aaime.jiramigrate.Urls;
import io.github.aaime.jiramigrate.model.Ticket;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Pure mapping from an exported {@link Ticket} to an {@link ImportPayload}. No network and no disk: every external fact
 * (user identity, attachment URL, cross-issue target) arrives through the injected resolvers, which makes the whole
 * transform deterministic and unit-testable against real ticket files.
 */
public class Transformer {

    private static final Set<String> CLOSED_STATUS = Set.of("Resolved", "Closed", "Done");

    private final String jiraBrowseBase; // e.g. https://osgeo-org.atlassian.net/browse
    private final UnaryOperator<String> accountDisplay; // accountid -> "@login" or display name
    private final MarkupConverter converter;

    /** @param accountDisplay resolves a Jira account id to a {@code @mention} or display name; may return null */
    public Transformer(String jiraBaseUrl, UnaryOperator<String> accountDisplay, MarkupConverter converter) {
        this.jiraBrowseBase = Urls.stripTrailingSlash(jiraBaseUrl) + "/browse";
        this.accountDisplay = accountDisplay;
        this.converter = converter;
    }

    /** Maps a ticket to the import payload: title, closed state, labels, body, and comments. */
    public ImportPayload transform(Ticket t) {
        ImportPayload p = new ImportPayload();
        p.issue.title = t.key + ": " + safe(t.summary);
        p.issue.createdAt = iso(t.created);
        boolean closed = t.resolved != null || (t.status != null && CLOSED_STATUS.contains(t.status));
        if (closed) {
            p.issue.closed = true;
            p.issue.closedAt = iso(t.resolved != null ? t.resolved : t.updated);
        }
        p.issue.labels = labels(t);
        p.issue.body = body(t);
        for (Ticket.Comment c : t.comments) {
            ImportPayload.Comment ic = new ImportPayload.Comment();
            ic.createdAt = iso(c.created);
            ic.body = commentBody(c);
            p.comments.add(ic);
        }
        return p;
    }

    private String body(Ticket t) {
        StringBuilder b = new StringBuilder();
        b.append(converter.toMarkdown(t.description));
        if (!t.webLinks.isEmpty()) {
            b.append("\n\n**Links**\n");
            for (Ticket.WebLink link : t.webLinks) {
                b.append("- [")
                        .append(safe(link.title))
                        .append("](")
                        .append(link.url)
                        .append(")\n");
            }
        }
        b.append("\n\n---\n");
        b.append("*Migrated from [")
                .append(t.key)
                .append("](")
                .append(jiraBrowseBase)
                .append('/')
                .append(t.key)
                .append(") ");
        b.append("| reported by ").append(display(t.reporter, t.reporterName));
        if (t.created != null) b.append(" on ").append(t.created.toLocalDate());
        if (t.assignee != null) b.append(" | assignee ").append(display(t.assignee, t.assigneeName));
        if (t.resolution != null && !t.resolution.isBlank() && !"Unresolved".equals(t.resolution)) {
            b.append(" | resolution ").append(t.resolution);
        }
        b.append("*");
        return b.toString();
    }

    private String commentBody(Ticket.Comment c) {
        String md = converter.toMarkdown(c.body);
        StringBuilder b = new StringBuilder(md);
        b.append("\n\n> *").append(display(c.author, null));
        if (c.created != null) b.append(" commented on ").append(c.created.toLocalDate());
        b.append("*");
        return b.toString();
    }

    /**
     * Every label for a ticket: type, priority, components, and one per fixVersion, plus its own labels. Every
     * fixVersion becomes a label, not just the first, because GitHub issues support only one milestone but a GEOS fix
     * routinely backports to several maintained branches at once, so a single "primary" version would misrepresent
     * which releases actually carry the fix.
     */
    public static List<String> labels(Ticket t) {
        List<String> labels = new ArrayList<>();
        if (t.type != null) labels.add("type: " + clean(t.type));
        if (t.priority != null) labels.add("priority: " + clean(t.priority));
        for (String c : t.components) labels.add("component: " + clean(c));
        for (String v : t.fixVersions) labels.add("fixVersion: " + clean(v));
        for (String l : t.labels) labels.add(clean(l));
        labels.removeIf(String::isEmpty);
        return labels;
    }

    /**
     * Strips leading and trailing whitespace GitHub rejects in label names. Unlike {@link String#trim()}, this also
     * removes non-ASCII spaces JIRA values carry (NBSP U+00A0, zero-width chars, BOM), which trim leaves in place
     * because they sit above U+0020: {@code \p{Z}} covers Unicode separators, {@code \p{C}} control/format chars.
     */
    private static String clean(String value) {
        return value.replaceAll("^[\\p{Z}\\p{C}]+|[\\p{Z}\\p{C}]+$", "");
    }

    /** Prefers the mapped GitHub identity, falling back to the display name, then the raw account. */
    private String display(String accountId, String fallbackName) {
        if (accountId == null) return "unknown";
        String mapped = accountDisplay.apply(accountId);
        if (mapped != null) return mapped;
        return fallbackName != null ? fallbackName : accountId;
    }

    /**
     * ISO offset date-time, always with seconds (null in, null out). {@code OffsetDateTime.toString()} drops the
     * seconds field when it is zero (e.g. "2023-08-23T12:26Z"), which the GitHub Import API rejects.
     */
    private static String iso(OffsetDateTime d) {
        return d == null ? null : d.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
    }

    private static String safe(String s) {
        return s == null ? "" : s;
    }
}
