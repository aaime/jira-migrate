/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.usermap;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One row of {@code users.yml}: a Jira account and its (possibly guessed) GitHub identity. {@link #confirmed} gates
 * linking - only confirmed logins become {@code @mentions}; everything else renders as the plain display name.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class UserMapping {

    public String accountId;
    public String displayName;
    public String email; // from the Atlassian admin user export, for one-off outreach; never sent by the tool
    public String githubLogin;
    public boolean confirmed;
    public String note; // e.g. "guessed by name", left for the human reviewer
}
