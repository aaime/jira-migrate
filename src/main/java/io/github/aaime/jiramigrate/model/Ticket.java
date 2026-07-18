/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * On-disk representation of a single Jira ticket, one JSON file per GEOS id.
 *
 * <p>Fields are the union of what the bulk XML export and the REST delta both provide; whichever source last wrote the
 * file wins.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class Ticket {

    public String key; // GEOS-1234
    public String summary;
    public String description;
    public String status;
    public String type;
    public String priority;
    public String resolution;
    public String securityLevel; // Jira issue security level (e.g. "Vulnerability"), null when none is set
    public String reporter; // jira accountid, null when unassigned
    public String reporterName; // display name at export time
    public String assignee;
    public String assigneeName;
    public OffsetDateTime created;
    public OffsetDateTime updated;
    public OffsetDateTime resolved;

    public List<String> components = new ArrayList<>();
    public List<String> fixVersions = new ArrayList<>();
    public List<String> labels = new ArrayList<>();

    public List<Comment> comments = new ArrayList<>();
    public List<Attachment> attachments = new ArrayList<>();
    public List<WebLink> webLinks = new ArrayList<>();

    /** A single Jira comment, with raw Jira markup preserved. */
    public static class Comment {
        public String author; // jira account
        public OffsetDateTime created;
        public String body; // raw Jira markup
    }

    /** A single Jira attachment, with the source URL to download it from. */
    public static class Attachment {
        public String id; // jira attachment id
        public String filename; // original name
        public long size;
        public String author;
        public OffsetDateTime created;
        public String sourceUrl; // jira download url
    }

    /** A Jira "Web Link" (remote issue link), e.g. a link to a mailing list post or external tracker. */
    public static class WebLink {
        public String title;
        public String url;
    }
}
