/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate;

import java.nio.file.Path;

/** Fixed on-disk layout for the migration work directory. */
public class WorkDir {

    private final Path root;

    public WorkDir(Path root) {
        this.root = root;
    }

    public Path ticketFile(String key) {
        return root.resolve("tickets").resolve(key + ".json");
    }

    public Path ticketsDir() {
        return root.resolve("tickets");
    }

    public Path attachment(String ticketKey, String filename) {
        return root.resolve("attachments").resolve(ticketKey + "-" + filename);
    }

    public Path attachmentsDir() {
        return root.resolve("attachments");
    }

    public Path attachmentsLedger() {
        return root.resolve("ledger").resolve("attachments-map.json");
    }

    public Path migrationLedger() {
        return root.resolve("ledger").resolve("migration-ledger.json");
    }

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

    public Path usersFile() {
        return root.resolve("users.yml");
    }

    public Path accountsFile() {
        return root.resolve("accounts.json");
    }
}
