/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import com.fasterxml.jackson.core.type.TypeReference;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Append-only key/value record persisted as a JSON file, the restart backbone.
 *
 * <p>A GEOS id (or attachment id) present here means its step already completed; callers check {@link #done} before
 * doing work. Writes are flushed to disk on every {@link #record} so a crash never loses more than the in-flight entry.
 */
public class Ledger {

    private final Path file;
    private final Map<String, String> entries;

    /** Loads existing entries from {@code file}, or starts empty when it does not exist yet. */
    public Ledger(Path file) {
        this.file = file;
        this.entries = load(file);
    }

    private static Map<String, String> load(Path file) {
        if (!Files.exists(file)) return new ConcurrentHashMap<>();
        try {
            return new ConcurrentHashMap<>(Json.MAPPER.readValue(Files.readAllBytes(file), new TypeReference<>() {}));
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read ledger " + file, e);
        }
    }

    /** True once {@code key} has been recorded, meaning its step already completed. */
    public boolean done(String key) {
        return entries.containsKey(key);
    }

    /** True when no entry has been recorded yet. */
    public boolean isEmpty() {
        return entries.isEmpty();
    }

    /** Value recorded for {@code key}, or null if none. */
    public String get(String key) {
        return entries.get(key);
    }

    /** Records key -> value and flushes the whole ledger to disk atomically. */
    public synchronized void record(String key, String value) {
        entries.put(key, value);
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            Files.createDirectories(file.getParent());
            Files.write(tmp, Json.MAPPER.writeValueAsBytes(entries));
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot write ledger " + file, e);
        }
    }
}
