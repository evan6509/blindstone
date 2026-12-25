package com.evanchubbuck.blindstone;

import com.evanchubbuck.blindstone.network.LightScheduler;
import java.util.concurrent.locks.LockSupport;

/** Test loops run ticks back to back. A real server leaves up to 50 ms between them. */
final class LightWorkers {
    private LightWorkers() { }

    /** Returns once light work drains, or after one ordinary tick interval. Keep it outside frame timing. */
    static void betweenTicks() {
        long deadline = System.nanoTime() + 50_000_000L;
        while (!LightScheduler.workersIdle() && System.nanoTime() < deadline) LockSupport.parkNanos(50_000);
    }
}
