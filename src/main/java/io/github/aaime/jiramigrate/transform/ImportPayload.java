/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.transform;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.ArrayList;
import java.util.List;

/**
 * Request body for the GitHub Issue Import API ({@code POST /repos/{owner}/{repo}/import/issues}).
 *
 * @see <a href="https://gist.github.com/jonmagic/5282384165e0f86ef105">Issue Import API</a>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ImportPayload {

    public Issue issue = new Issue();
    public List<Comment> comments = new ArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Issue {
        public String title;
        public String body;

        @JsonProperty("created_at")
        public String createdAt;

        @JsonProperty("closed_at")
        public String closedAt;

        public Boolean closed;
        public List<String> labels = new ArrayList<>();
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class Comment {
        @JsonProperty("created_at")
        public String createdAt;

        public String body;
    }
}
