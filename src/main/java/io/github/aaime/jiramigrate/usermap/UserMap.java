/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.usermap;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory;
import com.fasterxml.jackson.dataformat.yaml.YAMLGenerator;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Editable Jira-to-GitHub identity map persisted as {@code users.yml}.
 *
 * <p>{@link #displayName(String)} is the single resolver the transform uses: a confirmed login becomes {@code @login}
 * (a real GitHub mention), otherwise the Jira display name is used, so an unmapped or unconfirmed account never
 * accidentally pings a stranger.
 */
public class UserMap {

    private static final ObjectMapper YAML =
            new ObjectMapper(new YAMLFactory().disable(YAMLGenerator.Feature.WRITE_DOC_START_MARKER));

    private final Path file;
    private final Map<String, UserMapping> byAccount = new LinkedHashMap<>();

    /** Loads the map from {@code file} if it exists; starts empty otherwise. */
    public UserMap(Path file) {
        this.file = file;
        load();
    }

    private void load() {
        if (!Files.exists(file)) return;
        try {
            List<UserMapping> rows = YAML.readValue(Files.readAllBytes(file), new TypeReference<>() {});
            for (UserMapping m : rows) byAccount.put(m.accountId, m);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read " + file, e);
        }
    }

    /** Mention text for a Jira account: {@code @login} when confirmed, else the name. */
    public String displayName(String accountId) {
        if (accountId == null) return "unknown";
        UserMapping m = byAccount.get(accountId);
        if (m == null) return synthetic(accountId);
        if (m.confirmed && m.githubLogin != null && !m.githubLogin.isBlank()) {
            return "@" + m.githubLogin;
        }
        return hasName(m) ? m.displayName : synthetic(accountId);
    }

    /** Display name for a Jira account, never a {@code @mention}: used when linking is disabled. */
    public String plainName(String accountId) {
        if (accountId == null) return "unknown";
        UserMapping m = byAccount.get(accountId);
        if (m == null) return synthetic(accountId);
        return hasName(m) ? m.displayName : synthetic(accountId);
    }

    private static boolean hasName(UserMapping m) {
        return m.displayName != null && !m.displayName.isBlank();
    }

    /**
     * Stable synthetic label for an account with no name (a comment-only author absent from the bulk XML and not
     * reached by the CSV backfill), rather than exposing the opaque Jira account id.
     */
    private static String synthetic(String accountId) {
        return "Jira user " + accountId;
    }

    /** Adds any account not already present, as an unconfirmed row without a login. */
    public void seed(Map<String, String> accounts) {
        accounts.forEach((id, name) -> byAccount.computeIfAbsent(id, k -> {
            UserMapping m = new UserMapping();
            m.accountId = id;
            m.displayName = name;
            return m;
        }));
    }

    /**
     * Backfills the display name and email of existing rows (only when still missing) from an Atlassian admin user
     * export CSV. Only accounts already present (the contributors) are touched; comment-only authors get a real name
     * here instead of a synthetic one. The email is for one-off outreach; the tool never sends mail. Returns the number
     * of emails newly filled, so a rerun against an updated export reports zero once every account already has one.
     */
    public int seedFromCsv(Path csv) {
        Map<String, UsersCsv.CsvUser> users = UsersCsv.usersByAccount(csv);
        int emailsFilled = 0;
        for (UserMapping m : byAccount.values()) {
            UsersCsv.CsvUser u = users.get(m.accountId);
            if (u == null) continue;
            if (!hasName(m) && u.name() != null) m.displayName = u.name();
            if ((m.email == null || m.email.isBlank()) && u.email() != null) {
                m.email = u.email();
                emailsFilled++;
            }
        }
        return emailsFilled;
    }

    /**
     * Fills unconfirmed rows whose display name matches exactly one GitHub member (case/space-insensitive). Confirmed
     * rows are never touched; guesses stay {@code confirmed=false} for a human to review. A display name shared by two
     * or more members is ambiguous: it is left unguessed and flagged, since an arbitrary pick could {@code @mention}
     * the wrong person once confirmed.
     *
     * @param membersByName member display name -> github logins; normalized here, so callers pass raw names. A name
     *     held by more than one login is ambiguous, whether the duplicates arrive under one key or several that
     *     normalize alike
     */
    public void applyGuesses(Map<String, List<String>> membersByName) {
        Map<String, String> byNormName = new LinkedHashMap<>();
        Set<String> ambiguous = new HashSet<>();
        membersByName.forEach((name, logins) -> {
            String norm = normalize(name);
            for (String login : logins) {
                String prev = byNormName.putIfAbsent(norm, login);
                if (prev != null && !prev.equals(login)) ambiguous.add(norm);
            }
        });
        ambiguous.forEach(byNormName::remove);
        for (UserMapping m : byAccount.values()) {
            if (m.confirmed || m.githubLogin != null || m.displayName == null) continue;
            String norm = normalize(m.displayName);
            if (ambiguous.contains(norm)) {
                m.note = "ambiguous display name, map by hand";
                continue;
            }
            String login = byNormName.get(norm);
            if (login != null) {
                m.githubLogin = login;
                m.note = "guessed by name, needs confirmation";
            }
        }
    }

    static String normalize(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("\\s+", " ").trim();
    }

    /** Writes the map back to its file as {@code users.yml}, creating parent directories as needed. */
    public void save() {
        List<UserMapping> rows = new ArrayList<>(byAccount.values());
        try {
            Files.createDirectories(file.getParent());
            Files.write(file, YAML.writeValueAsBytes(rows));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write " + file, e);
        }
    }

    /** Total number of mapped accounts. */
    public int size() {
        return byAccount.size();
    }

    /** Number of accounts with a confirmed GitHub identity. */
    public long confirmedCount() {
        return byAccount.values().stream().filter(m -> m.confirmed).count();
    }
}
