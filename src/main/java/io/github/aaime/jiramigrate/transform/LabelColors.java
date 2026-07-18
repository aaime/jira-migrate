/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.transform;

import java.awt.Color;
import java.util.Locale;

/**
 * Picks a label color from its {@code category: value} prefix (as produced by {@link Transformer#labels}), so labels
 * read as a color-coded system rather than the uniform GitHub default gray: same category shares a hue, common
 * {@code type}/{@code priority} values get hand-picked colors close to their usual severity connotation (red for Bug or
 * Blocker, green for low priority, etc.), and any other value is shaded deterministically within its category's hue so
 * repeated runs always assign the same color.
 *
 * @see <a href="https://medium.com/@dave_lunny/sane-github-labels-c5d2e6004b63">Sane GitHub labels</a>
 */
public final class LabelColors {

    private LabelColors() {}

    /** Six-digit hex color (no leading #) for a label, keyed off its {@code category: value} prefix. */
    public static String colorFor(String label) {
        int colon = label.indexOf(':');
        if (colon < 0) return hashColor(label, 210f, 0.12f);
        String category = label.substring(0, colon).trim();
        String value = label.substring(colon + 1).trim();
        return switch (category) {
            case "type" -> typeColor(value);
            case "priority" -> priorityColor(value);
            case "component" -> hashColor(value, 200f, 0.55f);
            case "fixVersion" -> hashColor(value, 270f, 0.45f);
            default -> hashColor(label, 210f, 0.12f);
        };
    }

    private static String typeColor(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "bug" -> "d73a4a";
            case "new feature" -> "2ea44f";
            case "improvement" -> "1f6feb";
            case "task" -> "fbca04";
            case "wish" -> "8250df";
            default -> hashColor(value, 30f, 0.55f);
        };
    }

    private static String priorityColor(String value) {
        return switch (value.toLowerCase(Locale.ROOT)) {
            case "blocker" -> "67060c";
            case "critical" -> "b60205";
            case "major", "high" -> "d93f0b";
            case "medium" -> "fbca04";
            case "minor", "low" -> "0e8a16";
            case "trivial" -> "c2e0c6";
            default -> hashColor(value, 30f, 0.55f);
        };
    }

    /**
     * Fixed hue and saturation (so a category reads as a family), with brightness nudged deterministically by the
     * value's hash so distinct values stay visually distinguishable.
     */
    private static String hashColor(String value, float hue, float saturation) {
        float brightness = 0.65f + (Math.floorMod(value.hashCode(), 20) / 100f); // 0.65..0.84
        int rgb = Color.HSBtoRGB(hue / 360f, saturation, brightness) & 0xFFFFFF;
        return String.format("%06x", rgb);
    }
}
