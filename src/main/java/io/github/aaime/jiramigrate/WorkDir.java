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

    public Path usersFile() {
        return root.resolve("users.yml");
    }

    public Path accountsFile() {
        return root.resolve("accounts.json");
    }
}
