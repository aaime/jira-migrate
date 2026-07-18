/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import io.github.aaime.jiramigrate.Json;
import io.github.aaime.jiramigrate.WorkDir;
import io.github.aaime.jiramigrate.model.Ticket;

/**
 * On-disk ticket store: one JSON file per GEOS id under {@code tickets/}, plus an accounts directory file. The store is
 * the source of truth for every later stage and survives restarts.
 */
public class ExportStore {

    private final WorkDir work;

    /** Binds the store to the given work directory layout. */
    public ExportStore(WorkDir work) {
        this.work = work;
    }

    /** Writes one ticket file. */
    public void save(Ticket t) {
        if (t.key == null || t.key.isBlank()) {
            throw new IllegalArgumentException("Ticket without key");
        }
        Path file = work.ticketFile(t.key);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.write(tmp, Json.MAPPER.writeValueAsBytes(t));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write ticket " + t.key, e);
        }
    }

    /** accountid -> display name directory, merged with what is already on disk. */
    public void saveAccounts(Map<String, String> accounts) {
        try {
            Map<String, String> merged = loadAccounts();
            merged.putAll(accounts);
            Path file = work.accountsFile();
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.createDirectories(file.getParent());
            Files.write(tmp, Json.MAPPER.writeValueAsBytes(merged));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write accounts", e);
        }
    }

    /** Current accountid to display name directory, empty when none is on disk yet. */
    public Map<String, String> loadAccounts() {
        Path f = work.accountsFile();
        if (!Files.exists(f)) return new HashMap<>();
        try {
            return Json.MAPPER.readValue(Files.readAllBytes(f), new TypeReference<>() {});
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read accounts", e);
        }
    }

    /** Reads back the ticket stored under {@code key}. */
    public Ticket load(String key) {
        try {
            return Json.MAPPER.readValue(Files.readAllBytes(work.ticketFile(key)), Ticket.class);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read ticket " + key, e);
        }
    }

    /** All ticket keys sorted by numeric GEOS id, ascending. */
    public List<String> keys() {
        Path dir = work.ticketsDir();
        if (!Files.isDirectory(dir)) return List.of();
        try (Stream<Path> files = Files.list(dir)) {
            return files.filter(p -> p.getFileName().toString().endsWith(".json"))
                    .map(p -> p.getFileName().toString().replaceFirst("\\.json$", ""))
                    .sorted(Comparator.comparingInt(ExportStore::numericId))
                    .toList();
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list tickets", e);
        }
    }

    private static int numericId(String key) {
        int dash = key.lastIndexOf('-');
        return dash < 0 ? 0 : Integer.parseInt(key.substring(dash + 1));
    }
}
