package com.evanchubbuck.blindstone.runtime;

import java.util.concurrent.Executor;

/**
 * Reuse a worker pool turn for short chains of self-resubmissions. Minecraft's
 * consecutive executor still claims, polls, prioritizes and releases each task.
 * Each serial queue has its own wrapper. Initial dispatch always uses the pool.
 */
public final class RegionIoExecutor implements Executor {
    private final Executor pool;
    private final ThreadLocal<Turn> active = new ThreadLocal<>();

    public RegionIoExecutor(Executor pool) {
        this.pool = pool;
    }

    @Override
    public void execute(Runnable queue) {
        var turn = active.get();
        if (turn != null && turn.queue == queue && !turn.again && turn.remaining > 0
                && System.nanoTime() - turn.start < 500_000L) {
            turn.again = true;
            return;
        }
        pool.execute(() -> runTurn(queue));
    }

    private void runTurn(Runnable queue) {
        var turn = new Turn(queue);
        active.set(turn);
        try {
            do {
                turn.again = false;
                turn.remaining--;
                queue.run();
            } while (turn.again);
        } finally {
            active.remove();
            // Vanilla reschedules even when one of its tasks throws.
            if (turn.again) execute(queue);
        }
    }

    private static final class Turn {
        final Runnable queue;
        final long start = System.nanoTime();
        int remaining = 32;
        boolean again;
        Turn(Runnable queue) { this.queue = queue; }
    }
}
