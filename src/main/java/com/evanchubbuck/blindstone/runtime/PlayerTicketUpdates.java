package com.evanchubbuck.blindstone.runtime;

import java.util.ArrayList;
import java.util.concurrent.Executor;

/** Group pending changes from one vanilla player-ticket tracker before the
 * distance graph is recomputed. Never delay dispatch to wait for more work. */
public final class PlayerTicketUpdates {
    private ArrayList<Runnable> tail;

    public synchronized void submit(Executor server, Runnable change) {
        if (tail != null && tail.size() < 256) {
            tail.add(change);
            return;
        }
        var batch = new ArrayList<Runnable>();
        batch.add(change);
        tail = batch;
        try {
            server.execute(() -> apply(batch));
        } catch (RuntimeException | Error error) {
            if (tail == batch) tail = null;
            throw error;
        }
    }

    private void apply(ArrayList<Runnable> batch) {
        synchronized (this) {
            if (tail == batch) tail = null;
        }
        // The dispatcher already granted each change. Apply every callback
        // once, in order, retaining the original eligibility and release logic.
        RuntimeException failure = null;
        for (var change : batch) {
            try {
                change.run();
            } catch (RuntimeException error) {
                if (failure == null) failure = error;
                else if (failure != error) failure.addSuppressed(error);
            }
        }
        if (failure != null) throw failure;
    }
}
