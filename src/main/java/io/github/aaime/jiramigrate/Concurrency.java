/* (c) 2026 Andrea Aime - all rights reserved
 * This code is licensed under the GPLv3 license, available in the LICENSE
 * file at the root of this repository.
 */
package io.github.aaime.jiramigrate;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;

/** Helpers shared by the bounded-thread-pool stages ({@code upload-attachments}, {@code import}). */
public final class Concurrency {

    private Concurrency() {}

    /**
     * Waits for every future, surfacing the first real failure with its original type and cancelling the rest, so one
     * broken item does not let the whole pool run to completion silently swallowing sibling errors.
     */
    public static void awaitAll(List<Future<Void>> futures) throws IOException, InterruptedException {
        try {
            for (Future<Void> f : futures) f.get();
        } catch (ExecutionException e) {
            futures.forEach(f -> f.cancel(true));
            Throwable cause = e.getCause();
            if (cause instanceof IOException io) throw io;
            if (cause instanceof InterruptedException ie) throw ie;
            if (cause instanceof RuntimeException re) throw re;
            throw new IOException("Parallel task failed", cause);
        }
    }
}
