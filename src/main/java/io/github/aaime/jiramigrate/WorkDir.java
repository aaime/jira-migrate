/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import java.nio.file.Path;

/** Fixed on-disk layout for the migration work directory. */
public class WorkDir {

    private final Path root;

    /** Anchors the layout at {@code root}, the migration work directory. */
    public WorkDir(Path root) {
        this.root = root;
    }

    /** JSON file holding the single ticket identified by {@code key}. */
    public Path ticketFile(String key) {
        return root.resolve("tickets").resolve(key + ".json");
    }

    /** Directory holding one JSON file per ticket. */
    public Path ticketsDir() {
        return root.resolve("tickets");
    }

    /** Local copy of a ticket attachment, named by ticket key and original filename. */
    public Path attachment(String ticketKey, String filename) {
        return root.resolve("attachments").resolve(ticketKey + "-" + filename);
    }

    /** Directory holding downloaded attachment files. */
    public Path attachmentsDir() {
        return root.resolve("attachments");
    }

    /** Ledger mapping each uploaded attachment to its GitHub asset. */
    public Path attachmentsLedger() {
        return root.resolve("ledger").resolve("attachments-map.json");
    }

    /** Ledger mapping each migrated GEOS id to its GitHub issue. */
    public Path migrationLedger() {
        return root.resolve("ledger").resolve("migration-ledger.json");
    }

    /** Ledger of tickets transformed but not yet imported into GitHub. */
    public Path pendingImportLedger() {
        return root.resolve("ledger").resolve("pending-import.json");
    }

    /** Tickets whose body or a comment referenced a not-yet-migrated issue at transform time. */
    public Path relinkLedger() {
        return root.resolve("ledger").resolve("relink-pending.json");
    }

    /** Tickets already patched by the forward-reference relink pass, so a restart does not repeat the PATCH calls. */
    public Path relinkDoneLedger() {
        return root.resolve("ledger").resolve("relink-done.json");
    }

    /** Tickets whose original Jira issue already got the "migrated to GitHub" breadcrumb comment. */
    public Path breadcrumbLedger() {
        return root.resolve("ledger").resolve("breadcrumb-done.json");
    }

    /** JQL query -> paging cursor (last key id, or next offset), so a direct-from-Jira export resumes cleanly. */
    public Path exportProgress() {
        return root.resolve("ledger").resolve("export-progress.json");
    }

    /** YAML file mapping Jira accounts to GitHub usernames. */
    public Path usersFile() {
        return root.resolve("users.yml");
    }

    /** JSON file holding the accountid to display name directory. */
    public Path accountsFile() {
        return root.resolve("accounts.json");
    }
}
