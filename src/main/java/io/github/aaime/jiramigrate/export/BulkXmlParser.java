/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import io.github.aaime.jiramigrate.Urls;
import io.github.aaime.jiramigrate.model.Ticket;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/**
 * Streaming parser for the Jira "XML view" bulk export (an RSS document whose {@code <item>} elements are issues). One
 * {@link Ticket} is emitted per item and then discarded, so a multi-gigabyte export never fully materializes.
 *
 * <p>The XML view is RSS-flavoured: dates use RFC 1123 ({@code EEE, dd MMM yyyy HH:mm:ss Z}), attachment download URLs
 * are derived as {@code <base>/secure/attachment/<id>/<name>}, and comment/description bodies carry rendered Jira wiki
 * markup that the transform stage converts later.
 */
public class BulkXmlParser {

    // Jira XML view dates have a non-padded day of month, e.g. "Sat, 4 Jul 2026 16:17:11 +0200".
    private static final DateTimeFormatter RFC_1123 =
            DateTimeFormatter.ofPattern("EEE, d MMM yyyy HH:mm:ss Z", Locale.ENGLISH);

    private final String jiraBaseUrl;
    private final Map<String, String> accountNames;

    /**
     * @param accountNames accumulates accountid -> display name across all issues; comment authors carry only an
     *     accountid, so this directory resolves them from the reporter/assignee elements that do carry the name.
     */
    public BulkXmlParser(String jiraBaseUrl, Map<String, String> accountNames) {
        this.jiraBaseUrl = Urls.stripTrailingSlash(jiraBaseUrl);
        this.accountNames = accountNames;
    }

    /** Parses the export at {@code xml}, invoking {@code sink} once per issue. */
    public void parse(Path xml, Consumer<Ticket> sink) throws IOException, XMLStreamException {
        XMLInputFactory factory = XMLInputFactory.newFactory();
        factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
        factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
        try (InputStream in = Files.newInputStream(xml)) {
            XMLStreamReader r = factory.createXMLStreamReader(in);
            try {
                while (r.hasNext()) {
                    if (r.next() == XMLStreamConstants.START_ELEMENT && "item".equals(r.getLocalName())) {
                        sink.accept(readItem(r));
                    }
                }
            } finally {
                r.close();
            }
        }
    }

    // Direct children of <item> are meaningful, plus the known plural wrappers (<comments>, <attachments>,
    // <labels>) one level deeper; a custom field can nest a child element sharing a tracked name (e.g. a <label>
    // inside a <customfieldvalues>), so depth is tracked to avoid matching those by accident.
    private Ticket readItem(XMLStreamReader r) throws XMLStreamException {
        Ticket t = new Ticket();
        int depth = 0;
        String section = null; // the depth-1 wrapper currently open: "comments", "attachments" or "labels"
        while (r.hasNext()) {
            int event = r.next();
            if (event == XMLStreamConstants.END_ELEMENT) {
                if ("item".equals(r.getLocalName())) return t;
                depth--;
                if (depth == 0) section = null;
                continue;
            }
            if (event != XMLStreamConstants.START_ELEMENT) continue;
            depth++;
            String name = r.getLocalName();
            if (depth == 2 && section != null) {
                if (readWrappedChild(r, section, name, t)) depth--;
                continue;
            }
            if (depth != 1) continue;
            boolean consumed = true;
            switch (name) {
                case "key" -> t.key = r.getElementText().trim();
                case "summary" -> t.summary = r.getElementText();
                case "description" -> t.description = r.getElementText();
                case "status" -> t.status = r.getElementText();
                case "type" -> t.type = r.getElementText();
                case "priority" -> t.priority = r.getElementText();
                case "resolution" -> t.resolution = r.getElementText();
                case "security" -> t.securityLevel = r.getElementText();
                case "reporter" -> readUser(r, id -> t.reporter = id, name2 -> t.reporterName = name2);
                case "assignee" -> readUser(r, id -> t.assignee = id, name2 -> t.assigneeName = name2);
                case "created" -> t.created = date(r.getElementText());
                case "updated" -> t.updated = date(r.getElementText());
                case "resolved" -> t.resolved = date(r.getElementText());
                case "component" -> t.components.add(r.getElementText());
                case "fixVersion" -> t.fixVersions.add(r.getElementText());
                case "comments", "attachments", "labels" -> {
                    section = name;
                    consumed = false;
                }
                default -> consumed = false; // custom field or chrome: leave open, its children stay at depth > 1
            }
            if (consumed) depth--;
        }
        return t;
    }

    // True if the child was fully consumed here (self-closing via getElementText), so the caller can pop depth back.
    private boolean readWrappedChild(XMLStreamReader r, String section, String childName, Ticket t)
            throws XMLStreamException {
        switch (section) {
            case "comments":
                if ("comment".equals(childName)) {
                    t.comments.add(readComment(r));
                    return true;
                }
                return false;
            case "attachments":
                if ("attachment".equals(childName)) {
                    t.attachments.add(readAttachment(r));
                    return true;
                }
                return false;
            case "labels":
                if ("label".equals(childName)) {
                    t.labels.add(r.getElementText());
                    return true;
                }
                return false;
            default:
                return false;
        }
    }

    private Ticket.Comment readComment(XMLStreamReader r) throws XMLStreamException {
        Ticket.Comment c = new Ticket.Comment();
        c.author = attr(r, "author");
        seen(c.author);
        String created = attr(r, "created");
        if (created != null) c.created = date(created);
        c.body = r.getElementText();
        return c;
    }

    private Ticket.Attachment readAttachment(XMLStreamReader r) throws XMLStreamException {
        Ticket.Attachment a = new Ticket.Attachment();
        a.id = attr(r, "id");
        a.filename = attr(r, "name");
        String size = attr(r, "size");
        if (size != null) a.size = Long.parseLong(size);
        a.author = attr(r, "author");
        seen(a.author);
        String created = attr(r, "created");
        if (created != null) a.created = date(created);
        if (a.id != null && a.filename != null) {
            a.sourceUrl = jiraBaseUrl + "/secure/attachment/" + a.id + "/" + Urls.encodePathSegment(a.filename);
        }
        // attachment is an empty element; consume its END_ELEMENT
        r.getElementText();
        return a;
    }

    private static String attr(XMLStreamReader r, String name) {
        return r.getAttributeValue(null, name);
    }

    // reporter/assignee carry the display name as text and the account in @accountid;
    // an unassigned field uses accountid="-1", which maps to no user.
    private void readUser(XMLStreamReader r, Consumer<String> setId, Consumer<String> setName)
            throws XMLStreamException {
        String accountId = attr(r, "accountid");
        String name = r.getElementText();
        if (accountId == null || accountId.equals("-1")) return;
        setId.accept(accountId);
        setName.accept(name);
        // reporter/assignee carry the name, so overwrite any placeholder a comment/attachment left first
        if (name != null && !name.isBlank()) accountNames.put(accountId, name);
        else seen(accountId);
    }

    // Comment and attachment authors carry only an accountid; register it so it becomes a contributor row the CSV
    // backfill (and, failing that, a synthetic name) can later resolve. A real name from reporter/assignee wins.
    private void seen(String accountId) {
        if (accountId != null && !accountId.equals("-1")) accountNames.putIfAbsent(accountId, "");
    }

    private static OffsetDateTime date(String value) {
        if (value == null || value.isBlank()) return null;
        return OffsetDateTime.parse(value.trim(), RFC_1123);
    }
}
