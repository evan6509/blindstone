package com.evanchubbuck.blindstone.mixin;

import com.evanchubbuck.blindstone.runtime.BlindstoneRuntime;
import java.util.concurrent.atomic.AtomicBoolean;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.dedicated.DedicatedServer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(DedicatedServer.class)
public abstract class DedicatedServerMixin {
    @Unique private final AtomicBoolean blindstone$consoleQueued = new AtomicBoolean();

    // Dispatch after the queue drains. Making the target holder visible
    // halfway through a group can block the next teleport's support check.
    @Inject(method = "handleConsoleInputs", at = @At("RETURN"))
    private void blindstone$dispatchArrivals(CallbackInfo ci) {
        var runtime = BlindstoneRuntime.get((DedicatedServer) (Object) this);
        if (runtime != null) runtime.dispatchPendingArrivals();
    }

    // Vanilla already enqueued the command. Wake an idle server using its own
    // event loop, and leave the normal tick drain in place as the fallback.
    @Inject(method = "handleConsoleInput", at = @At("RETURN"))
    private void blindstone$wakeServer(String command, CommandSourceStack source, CallbackInfo ci) {
        var server = (DedicatedServer) (Object) this;
        if (server.isSameThread() || !server.isReady() || !server.isRunning()
                || !blindstone$consoleQueued.compareAndSet(false, true)) return;
        server.execute(() -> {
            blindstone$consoleQueued.set(false);
            if (!((ServerWaitAccess) server).blindstone$betweenTicks()
                    || !server.isRunning() || server.isPaused()) return;
            var runtime = BlindstoneRuntime.get(server);
            if (runtime != null && runtime.enabled()) server.handleConsoleInputs();
        });
    }
}
