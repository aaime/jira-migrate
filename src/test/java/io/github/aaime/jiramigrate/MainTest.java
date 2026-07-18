/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import io.github.aaime.jiramigrate.Main.Export;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class MainTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void testNoRangeAcceptsEverything() {
        assertNull(Export.parseRange(null));
        assertTrue(Export.inRange("GEOS-1", null));
        assertTrue(Export.inRange("GEOS-99999", null));
    }

    @Test
    public void testRangeBoundsAreInclusive() {
        int[] range = Export.parseRange("1000/1100");
        assertArrayEquals(new int[] {1000, 1100}, range);
        assertTrue(Export.inRange("GEOS-1000", range));
        assertTrue(Export.inRange("GEOS-1100", range));
        assertTrue(Export.inRange("GEOS-1050", range));
        assertFalse(Export.inRange("GEOS-999", range));
        assertFalse(Export.inRange("GEOS-1101", range));
    }

    @Test
    public void testMalformedRangeRejected() {
        assertRejected("1000");
        assertRejected("1000-1100");
        assertRejected("a/b");
    }

    private static void assertRejected(String range) {
        try {
            Export.parseRange(range);
            fail("expected " + range + " to be rejected");
        } catch (IllegalArgumentException expected) {
            // expected
        }
    }

    @Test
    public void testNoExcludedLevelsByDefault() {
        assertFalse(Export.isExcludedSecurityLevel("Vulnerability", List.of()));
        assertFalse(Export.isExcludedSecurityLevel(null, List.of()));
    }

    @Test
    public void testMatchingSecurityLevelExcluded() {
        assertTrue(Export.isExcludedSecurityLevel("Vulnerability", List.of("Vulnerability")));
        assertFalse(Export.isExcludedSecurityLevel("Internal", List.of("Vulnerability")));
        assertFalse(Export.isExcludedSecurityLevel(null, List.of("Vulnerability")));
    }

    @Test
    public void testReadableFileAccepted() throws Exception {
        Path file = tmp.newFile("bulk.xml").toPath();
        Main.checkReadableFile(file, "<bulk-xml>"); // must not throw
    }

    @Test
    public void testMissingFileRejectedWithClearMessage() {
        Path missing = Path.of(tmp.getRoot().getAbsolutePath()).resolve("nope.xml");
        try {
            Main.checkReadableFile(missing, "<bulk-xml>");
            fail("expected missing file to be rejected");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("<bulk-xml>"));
            assertTrue(e.getMessage().contains("not found"));
        }
    }

    @Test
    public void testDirectoryRejectedAsNotARegularFile() {
        Path dir = Path.of(tmp.getRoot().getAbsolutePath());
        try {
            Main.checkReadableFile(dir, "--users-csv");
            fail("expected a directory to be rejected");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("not a regular file"));
        }
    }

    @Test
    public void testCheckExportedRequiresTicketsDirectory() throws Exception {
        WorkDir empty = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()).resolve("not-exported"));
        try {
            Main.checkExported(empty);
            fail("expected missing tickets directory to be rejected");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("run 'export' first"));
        }

        WorkDir exported = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()).resolve("exported"));
        Files.createDirectories(exported.ticketsDir());
        Main.checkExported(exported); // must not throw
    }

    @Test
    public void testCheckTicketExists() throws Exception {
        WorkDir work = new WorkDir(Path.of(tmp.getRoot().getAbsolutePath()));
        Files.createDirectories(work.ticketsDir());
        Files.writeString(work.ticketFile("GEOS-1"), "{}");

        Main.checkTicketExists(work, "GEOS-1"); // must not throw
        try {
            Main.checkTicketExists(work, "GEOS-2");
            fail("expected an unexported ticket key to be rejected");
        } catch (IllegalArgumentException e) {
            assertTrue(e.getMessage().contains("GEOS-2"));
        }
    }
}
