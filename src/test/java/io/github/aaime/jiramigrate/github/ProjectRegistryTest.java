/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.github;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Map;
import org.junit.Test;

public class ProjectRegistryTest {

    @Test
    public void testPrefixOf() {
        assertEquals("GEOT", ProjectRegistry.prefixOf("GEOT-1234"));
        assertEquals("GEOT", ProjectRegistry.prefixOf("GEOT-1"));
        assertEquals("NODASH", ProjectRegistry.prefixOf("NODASH"));
    }

    @Test
    public void testKnowsAndClientFor() {
        GitHubClient client = new GitHubClient("tok", "o", "geotools");
        ProjectRegistry registry = new ProjectRegistry(Map.of("GEOT", client));

        assertTrue(registry.knows("GEOT-99"));
        assertFalse(registry.knows("GEOS-1"));
        assertEquals(client, registry.clientFor("GEOT-99"));
        assertNull(registry.clientFor("GEOS-1"));
    }

    @Test
    public void testEmptyRegistryKnowsNothing() {
        assertFalse(ProjectRegistry.EMPTY.knows("GEOT-1"));
        assertNull(ProjectRegistry.EMPTY.clientFor("GEOT-1"));
    }
}
