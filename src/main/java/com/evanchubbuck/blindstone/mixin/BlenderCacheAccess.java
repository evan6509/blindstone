package com.evanchubbuck.blindstone.mixin;

import java.util.BitSet;
import java.util.concurrent.CompletableFuture;
import net.minecraft.world.level.chunk.storage.IOWorker;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(IOWorker.class)
public interface BlenderCacheAccess {
    @Invoker("getOrCreateOldDataForRegion")
    CompletableFuture<BitSet> blindstone$oldData(int regionX, int regionZ);
}
