/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.usermap;

import com.fasterxml.jackson.databind.MappingIterator;
import com.fasterxml.jackson.dataformat.csv.CsvMapper;
import com.fasterxml.jackson.dataformat.csv.CsvSchema;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Reads the Atlassian admin user export CSV (columns include {@code User id}, {@code User name} and {@code email}) into
 * an accountid -> {@link CsvUser} directory. Header-driven, so extra columns and their order do not matter.
 */
final class UsersCsv {

    private UsersCsv() {}

    /** Name and email are each null when the CSV leaves the column blank. */
    record CsvUser(String name, String email) {}

    static Map<String, CsvUser> usersByAccount(Path csv) {
        CsvMapper mapper = new CsvMapper();
        CsvSchema schema = CsvSchema.emptySchema().withHeader();
        Map<String, CsvUser> result = new LinkedHashMap<>();
        try (InputStream in = Files.newInputStream(csv);
                MappingIterator<Map<String, String>> rows =
                        mapper.readerForMapOf(String.class).with(schema).readValues(in)) {
            while (rows.hasNext()) {
                Map<String, String> row = rows.next();
                String id = trimToNull(row.get("User id"));
                if (id == null) continue;
                result.put(id, new CsvUser(trimToNull(row.get("User name")), trimToNull(row.get("email"))));
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot read users CSV " + csv, e);
        }
        return result;
    }

    private static String trimToNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
