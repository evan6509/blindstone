package com.evanchubbuck.blindstone.runtime;

import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;

/** Shorten only the discretionary part of a normal chunk unload pass. */
public record UnloadBudget(BooleanSupplier vanilla, LongSupplier clock, long started) implements BooleanSupplier {
    private static final long SLICE_NANOS = 4_000_000L;

    public static UnloadBudget start(BooleanSupplier vanilla) {
        return new UnloadBudget(vanilla, System::nanoTime, System.nanoTime());
    }

    @Override
    public boolean getAsBoolean() {
        return vanilla.getAsBoolean() && clock.getAsLong() - started < SLICE_NANOS;
    }

    public static BooleanSupplier forSaving(BooleanSupplier budget) {
        return budget instanceof UnloadBudget slice ? slice.vanilla : budget;
    }
}
