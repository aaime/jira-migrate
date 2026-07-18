/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.usermap;

import static org.hamcrest.CoreMatchers.containsString;
import static org.hamcrest.CoreMatchers.not;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.junit.Assert.assertEquals;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UserMapTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private UserMap freshMap() {
        return new UserMap(Path.of(tmp.getRoot().getAbsolutePath(), "users.yml"));
    }

    @Test
    public void testUnknownAccountReturnsSyntheticName() {
        assertEquals("Jira user acc:x", freshMap().displayName("acc:x"));
    }

    @Test
    public void testSeededUnconfirmedUsesName() {
        UserMap m = freshMap();
        m.seed(Map.of("acc:1", "Jane Doe"));
        assertEquals("Jane Doe", m.displayName("acc:1"));
    }

    @Test
    public void testGuessDoesNotMentionUntilConfirmed() {
        UserMap m = freshMap();
        m.seed(Map.of("acc:1", "Jane Doe"));
        m.applyGuesses(Map.of("jane doe", List.of("janedoe")));
        // guessed but unconfirmed: still the plain name, no @mention
        assertEquals("Jane Doe", m.displayName("acc:1"));
    }

    @Test
    public void testAmbiguousDisplayNameStaysUnguessed() throws Exception {
        Path file = Path.of(tmp.getRoot().getAbsolutePath(), "users.yml");
        UserMap m = new UserMap(file);
        m.seed(Map.of("acc:1", "John Smith"));
        // two org members share the exact same display name: neither may be guessed
        m.applyGuesses(Map.of("John Smith", List.of("jsmith", "smithj")));
        m.save();
        String yaml = Files.readString(file);
        assertThat(yaml, containsString("ambiguous display name"));
        assertThat(yaml, not(containsString("githubLogin")));
        assertEquals("John Smith", new UserMap(file).displayName("acc:1")); // plain name, no @mention
    }

    @Test
    public void testSeedFromCsvFillsExistingRowsOnly() throws Exception {
        Path csv = Path.of(tmp.getRoot().getAbsolutePath(), "users.csv");
        Files.writeString(
                csv,
                "User id,User name,email,User status\n"
                        + "acc:1,Jane Doe,jane@example.org,Active\n"
                        + "acc:2,Bob Smith,bob@example.org,Active\n");
        Path file = Path.of(tmp.getRoot().getAbsolutePath(), "users.yml");
        UserMap m = new UserMap(file);
        m.seed(Map.of("acc:1", "Jane Doe")); // acc:2 is in the CSV but not a contributor, must be ignored
        assertEquals(1, m.seedFromCsv(csv));
        m.save();
        String yaml = Files.readString(file);
        assertThat(yaml, containsString("jane@example.org"));
        assertThat(yaml, not(containsString("bob@example.org")));
    }

    // Comment-only authors reach the map with no name; the CSV backfills a real one, and until it does they render as a
    // synthetic label rather than the raw account id.
    @Test
    public void testSeedFromCsvBackfillsNameForNamelessRow() throws Exception {
        Path csv = Path.of(tmp.getRoot().getAbsolutePath(), "users.csv");
        Files.writeString(csv, "User id,User name,email\n" + "acc:9,Carol Roe,carol@example.org\n");
        UserMap m = freshMap();
        m.seed(Map.of("acc:9", "")); // seen as a comment author, name unknown
        assertEquals("Jira user acc:9", m.displayName("acc:9"));
        m.seedFromCsv(csv);
        assertEquals("Carol Roe", m.displayName("acc:9"));
    }

    @Test
    public void testPlainNameNeverMentions() throws Exception {
        Path file = Path.of(tmp.getRoot().getAbsolutePath(), "users.yml");
        Files.writeString(
                file,
                "- accountId: \"acc:1\"\n"
                        + "  displayName: \"Jane Doe\"\n"
                        + "  githubLogin: janedoe\n"
                        + "  confirmed: true\n");
        UserMap m = new UserMap(file);
        assertEquals("@janedoe", m.displayName("acc:1")); // linking on
        assertEquals("Jane Doe", m.plainName("acc:1")); // linking off, even when confirmed
    }

    @Test
    public void testConfirmedRowMentionsLogin() throws Exception {
        Path file = Path.of(tmp.getRoot().getAbsolutePath(), "users.yml");
        Files.writeString(
                file,
                "- accountId: \"acc:1\"\n"
                        + "  displayName: \"Jane Doe\"\n"
                        + "  githubLogin: janedoe\n"
                        + "  confirmed: true\n");
        assertEquals("@janedoe", new UserMap(file).displayName("acc:1"));
    }

    @Test
    public void testGuessSkipsAlreadyMapped() throws Exception {
        Path file = Path.of(tmp.getRoot().getAbsolutePath(), "users.yml");
        UserMap m = new UserMap(file);
        m.seed(Map.of("acc:1", "Jane Doe"));
        m.applyGuesses(Map.of("jane doe", List.of("first")));
        // a second pass must not overwrite the login already guessed on the first
        m.applyGuesses(Map.of("jane doe", List.of("second")));
        m.save();
        String yaml = Files.readString(file);
        assertThat(yaml, containsString("first"));
        assertThat(yaml, not(containsString("second")));
    }
}
