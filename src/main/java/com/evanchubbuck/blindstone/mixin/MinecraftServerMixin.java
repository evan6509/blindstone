package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.HookReadiness;
import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import net.minecraft.server.MinecraftServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MinecraftServer.class)
public abstract class MinecraftServerMixin implements HookReadiness.RequiredHook {
    @Inject(method = "tickChildren", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/MinecraftServer;tickConnection()V", shift = At.Shift.AFTER))
    private void blindstone$scheduleArrivals(java.util.function.BooleanSupplier timeLeft, CallbackInfo callback) {
        var runtime = BlindstoneRuntime.get((MinecraftServer) (Object) this);
        if (runtime != null) runtime.scheduleArrivals();
    }

    @Inject(method = "processPacketsAndTick", at = @At(value = "INVOKE", shift = At.Shift.AFTER,
            target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V"))
    private void blindstone$afterInput(boolean sprinting, CallbackInfo callback) {
        var runtime = BlindstoneRuntime.get((MinecraftServer) (Object) this);
        if (runtime != null) runtime.sendReadyArrivals();
    }

    // START_SERVER_TICK is too late in 26.3. Inbound breaks and world refreshes
    // must spend the same tick's ray and time budgets, with just one reset.
    @Inject(method = "processPacketsAndTick", at = @At("HEAD"))
    private void blindstone$beginBeforePackets(boolean sprinting, CallbackInfo callback) {
        var runtime = BlindstoneRuntime.get((MinecraftServer) (Object) this);
        if (runtime != null) runtime.beginTick();
    }
}
