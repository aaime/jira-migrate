/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate.transform;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;

/**
 * Request body for the GitHub Issue Import API ({@code POST /repos/{owner}/{repo}/import/issues}). Serialized as-is
 * except for {@link #milestoneName}, which the importer resolves to a milestone number on {@link Issue#milestone}
 * before the call.
 *
 * @see <a href="https://gist.github.com/jonmagic/5282384165e0f86ef105">Issue Import API</a>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ImportPayload {

    public Issue issue = new Issue();
    public List<Comment> comments = new ArrayList<>();

    @JsonIgnore
    public String milestoneName; // fixVersion, resolved to a number at import time

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Issue {
        public String title;
        public String body;

        @JsonProperty("created_at")
        public String createdAt;

        @JsonProperty("closed_at")
        public String closedAt;

        public Boolean closed;
        public Integer milestone;
        public List<String> labels = new ArrayList<>();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Comment {
        @JsonProperty("created_at")
        public String createdAt;

        public String body;
    }
}
