/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate.export;

import static org.junit.Assert.assertEquals;

import java.nio.file.Path;
import java.util.Map;
import io.github.aaime.jiramigrate.WorkDir;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ExportStoreTest {

    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    // A run where every ticket is filtered out (e.g. an id range or security-level exclusion matching nothing)
    // never calls save(Ticket), so the work directory may not exist yet when accounts are saved.
    @Test
    public void testSaveAccountsCreatesWorkDirWhenNoTicketWasSaved() {
        Path root = Path.of(tmp.getRoot().getAbsolutePath()).resolve("not-yet-created");
        ExportStore store = new ExportStore(new WorkDir(root));

        store.saveAccounts(Map.of("acc:1", "Jane Doe"));

        assertEquals(Map.of("acc:1", "Jane Doe"), store.loadAccounts());
    }
}
