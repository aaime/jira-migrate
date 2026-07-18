/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.transform;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class LabelColorsTest {

    @Test
    public void testKnownTypeAndPriorityValuesGetHandPickedColors() {
        assertEquals("d73a4a", LabelColors.colorFor("type: Bug"));
        assertEquals("0e8a16", LabelColors.colorFor("priority: Low"));
    }

    @Test
    public void testSameInputIsDeterministic() {
        assertEquals(LabelColors.colorFor("component: wms"), LabelColors.colorFor("component: wms"));
        assertEquals(LabelColors.colorFor("bug-scrub"), LabelColors.colorFor("bug-scrub"));
    }

    @Test
    public void testDifferentValuesInSameCategoryAreDistinguishable() {
        assertNotEquals(LabelColors.colorFor("component: wms"), LabelColors.colorFor("component: wfs"));
    }

    @Test
    public void testColorIsSixHexDigits() {
        assertTrue(LabelColors.colorFor("fixVersion: 2.28.0").matches("[0-9a-f]{6}"));
        assertTrue(LabelColors.colorFor("plain-label").matches("[0-9a-f]{6}"));
    }
}
