package com.evanchubbuck.blindstone.mixin;

import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(MinecraftServer.class)
public interface ServerWaitAccess {
    @Accessor("waitingForNextTick")
    boolean blindstone$betweenTicks();
}
