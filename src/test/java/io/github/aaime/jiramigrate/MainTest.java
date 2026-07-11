/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available at the root
 * application directory.
 */
package io.github.aaime.jiramigrate;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.util.List;
import io.github.aaime.jiramigrate.Main.Export;
import org.junit.Test;

public class MainTest {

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
}
